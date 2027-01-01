package interview.guide.modules.voiceinterview.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("OpenAI Realtime 兼容流式识别服务")
class RealtimeAsrServiceTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Mock
  private OkHttpClient httpClient;

  private RealtimeAsrService asrService;
  private final AtomicReference<WebSocketListener> listenerRef = new AtomicReference<>();
  private final AtomicReference<WebSocket> currentWebSocket = new AtomicReference<>();
  private final List<String> sentPayloads = new ArrayList<>();

  @BeforeEach
  void setUp() {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    VoiceInterviewProperties.AsrConfig asr = properties.getAsr();
    asr.setUrl("wss://asr.invalid/realtime");
    asr.setModel("gpt-4o-transcribe");
    asr.setApiKey("test-api-key");
    asr.setLanguage("zh");
    asr.setFormat("pcm16");
    asr.setSampleRate(16000);
    asr.setEnableTurnDetection(true);
    asr.setTurnDetectionType("server_vad");
    asr.setTurnDetectionThreshold(0.5f);
    asr.setTurnDetectionSilenceDurationMs(400);

    asrService = new RealtimeAsrService(properties, httpClient);
    sentPayloads.clear();
    // 每个会话使用独立的 mock WebSocket，便于分别验证关闭行为
    when(httpClient.newWebSocket(any(Request.class), any(WebSocketListener.class))).thenAnswer(call -> {
      listenerRef.set(call.getArgument(1));
      WebSocket socket = mock(WebSocket.class);
      when(socket.send(anyString())).thenAnswer(invocation -> {
        sentPayloads.add(invocation.getArgument(0));
        return true;
      });
      sentPayloads.clear();
      currentWebSocket.set(socket);
      return socket;
    });
  }

  @AfterEach
  void cleanUp() {
    asrService.destroy();
  }

  private void connectSession(String sessionId) {
    asrService.startTranscription(sessionId, text -> {}, null, () -> {}, error -> {});
    listenerRef.get().onOpen(currentWebSocket.get(), mock(Response.class));
    listenerRef.get().onMessage(currentWebSocket.get(), "{\"type\":\"session.updated\"}");
  }

  private void connectSession(String sessionId,
                              Consumer<String> onFinal,
                              Consumer<String> onPartial,
                              Consumer<Throwable> onError) {
    asrService.startTranscription(sessionId, onFinal, onPartial, null, onError);
    listenerRef.get().onOpen(currentWebSocket.get(), mock(Response.class));
    listenerRef.get().onMessage(currentWebSocket.get(), "{\"type\":\"session.updated\"}");
  }

  private String lastSentPayload() {
    assertThat(sentPayloads).isNotEmpty();
    return sentPayloads.getLast();
  }

  @Test
  @DisplayName("缺少凭据时启动识别会通过错误回调提示，不建立会话")
  void reportsMissingKeyOnTranscription() {
    asrService.setApiKey("");
    assertDoesNotThrow(asrService::init);
    var errors = new ArrayList<Throwable>();
    asrService.startTranscription("text-only", text -> {}, errors::add);
    assertThat(errors).hasSize(1);
    assertInstanceOf(InterviewSpeechRecognizer.MissingApiKeyException.class, errors.getFirst());
    assertThat(errors.getFirst().getMessage()).contains("ASR API Key");
    assertThat(asrService.hasActiveSession("text-only")).isFalse();
    verify(httpClient, never()).newWebSocket(any(), any());
  }

  @Test
  @DisplayName("配置有效时服务初始化成功")
  void testInit() {
    assertDoesNotThrow(() -> asrService.init());
  }

  @Nested
  @DisplayName("实时识别会话生命周期")
  class SessionLifecycle {

    @Test
    @DisplayName("连接配置成功后标记就绪，session.update 携带 VAD 与音频格式")
    void marksReadyAfterSessionUpdated() throws Exception {
      var readySignals = new ArrayList<Object>();
      var errors = new ArrayList<Throwable>();
      asrService.startTranscription("s1", text -> {}, null, () -> readySignals.add(Boolean.TRUE), errors::add);

      WebSocket socket = currentWebSocket.get();
      listenerRef.get().onOpen(socket, mock(Response.class));
      assertThat(readySignals).isEmpty();
      assertThat(asrService.isReady("s1")).isFalse();

      // onOpen 时应发送 session.update，配置服务端 VAD
      ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
      verify(socket).send(payload.capture());
      JsonNode update = JSON.readTree(payload.getValue());
      assertThat(update.path("type").asText()).isEqualTo("session.update");
      assertThat(update.path("session").path("input_audio_format").asText()).isEqualTo("pcm16");
      assertThat(update.path("session").path("input_audio_transcription").path("model").asText())
          .isEqualTo("gpt-4o-transcribe");
      assertThat(update.path("session").path("turn_detection").path("type").asText()).isEqualTo("server_vad");
      assertThat(update.path("session").path("turn_detection").path("silence_duration_ms").asInt()).isEqualTo(400);

      listenerRef.get().onMessage(socket, "{\"type\":\"session.updated\"}");
      assertThat(asrService.isReady("s1")).isTrue();
      assertThat(asrService.hasActiveSession("s1")).isTrue();
      assertThat(errors).isEmpty();
    }

    @Test
    @DisplayName("就绪后可发送 Base64 编码的音频")
    void sendsBase64AudioAfterReady() throws Exception {
      connectSession("s1");
      byte[] audio = new byte[] {1, 2, 3, 4};
      asrService.sendAudio("s1", audio);

      JsonNode append = JSON.readTree(lastSentPayload());
      assertThat(append.path("type").asText()).isEqualTo("input_audio_buffer.append");
      assertThat(append.path("audio").asText())
          .isEqualTo(Base64.getEncoder().encodeToString(audio));
    }

    @Test
    @DisplayName("定稿事件回调最终文本，部分事件转发实时字幕")
    void dispatchesFinalAndPartialTranscripts() {
      var finals = new ArrayList<String>();
      var partials = new ArrayList<String>();
      connectSession("s1", finals::add, partials::add, error -> {});

      WebSocket socket = currentWebSocket.get();
      listenerRef.get().onMessage(socket,
          "{\"type\":\"conversation.item.input_audio_transcription.completed\",\"transcript\":\"你好面试官\"}");
      listenerRef.get().onMessage(socket,
          "{\"type\":\"conversation.item.input_audio_transcription.text\",\"text\":\"北京的\",\"stash\":\"天气\"}");

      assertThat(finals).containsExactly("你好面试官");
      assertThat(partials).containsExactly("北京的天气");
    }

    @Test
    @DisplayName("停止识别时关闭连接并移除会话")
    void stopClosesConnectionAndRemovesSession() {
      connectSession("s1");
      WebSocket socket = currentWebSocket.get();
      asrService.stopTranscription("s1");
      verify(socket).close(1000, "session ended");
      assertThat(asrService.hasActiveSession("s1")).isFalse();
    }

    @Test
    @DisplayName("并发建立两个会话时，停止其中一个不影响另一个")
    void concurrentSessionsAreIndependent() {
      connectSession("a");
      connectSession("b");
      assertThat(asrService.hasActiveSession("a")).isTrue();
      assertThat(asrService.hasActiveSession("b")).isTrue();

      asrService.stopTranscription("a");
      assertThat(asrService.hasActiveSession("a")).isFalse();
      assertThat(asrService.hasActiveSession("b")).isTrue();
    }

    @Test
    @DisplayName("销毁服务时关闭全部活跃会话")
    void destroyClosesAllSessions() {
      connectSession("a");
      WebSocket socketA = currentWebSocket.get();
      connectSession("b");
      WebSocket socketB = currentWebSocket.get();
      asrService.destroy();
      assertThat(asrService.hasActiveSession("a")).isFalse();
      assertThat(asrService.hasActiveSession("b")).isFalse();
      verify(socketA).close(1000, "session ended");
      verify(socketB).close(1000, "session ended");
    }

    @Test
    @DisplayName("服务端 error 事件转发到错误回调")
    void forwardsServerError() {
      var errors = new ArrayList<Throwable>();
      connectSession("s1", text -> {}, null, errors::add);
      listenerRef.get().onMessage(currentWebSocket.get(),
          "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request\",\"code\":\"bad\",\"message\":\"boom\"}}");

      assertThat(errors).hasSize(1);
      assertThat(errors.getFirst().getMessage()).contains("invalid_request").contains("bad");
    }
  }

  @Test
  @DisplayName("向不存在的会话发送音频时抛出异常")
  void sendAudioToMissingSessionThrows() {
    assertThatThrownBy(() -> asrService.sendAudio("ghost", new byte[] {1}))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("No active session");
  }

  @Test
  @DisplayName("已确认文本为空时使用临时识别结果")
  void extractTranscriptPayload_textAndStash() {
    var o = JSON.createObjectNode();
    o.put("text", "北京的");
    o.put("stash", "");
    assertThat(RealtimeAsrService.extractTranscriptPayload(o)).isEqualTo("北京的");
  }

  @Test
  @DisplayName("合并已确认文本和临时识别结果")
  void extractTranscriptPayload_mixedPrefixSuffix() {
    var o = JSON.createObjectNode();
    o.put("text", "北京的");
    o.put("stash", "天气");
    assertThat(RealtimeAsrService.extractTranscriptPayload(o)).isEqualTo("北京的天气");
  }

  @Test
  @DisplayName("优先取定稿 transcript 字段")
  void extractTranscriptPayload_prefersTranscript() {
    var o = JSON.createObjectNode();
    o.put("transcript", "定稿");
    o.put("text", "临时");
    assertThat(RealtimeAsrService.extractTranscriptPayload(o)).isEqualTo("定稿");
  }

  @Test
  @DisplayName("delta 为对象时提取其中文本")
  void extractTranscriptPayload_nestedDelta() {
    var o = JSON.createObjectNode();
    o.putObject("delta").put("text", "增量");
    assertThat(RealtimeAsrService.extractTranscriptPayload(o)).isEqualTo("增量");
  }

  @Test
  @DisplayName("无可提取文本时返回 null")
  void extractTranscriptPayload_returnsNullWhenEmpty() {
    var o = JSON.createObjectNode();
    o.put("type", "unknown");
    assertThat(RealtimeAsrService.extractTranscriptPayload(o)).isNull();
  }
}
