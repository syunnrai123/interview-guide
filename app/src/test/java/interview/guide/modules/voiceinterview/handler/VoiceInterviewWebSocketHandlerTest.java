package interview.guide.modules.voiceinterview.handler;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.context.VoiceContextCompressor;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionEntity;
import interview.guide.modules.voiceinterview.service.DashscopeLlmService;
import interview.guide.modules.voiceinterview.service.InterviewSpeechRecognizer;
import interview.guide.modules.voiceinterview.service.InterviewSpeechSynthesizer;
import interview.guide.modules.voiceinterview.service.VoiceInterviewService;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VoiceInterviewWebSocketHandlerTest {

  @Mock
  private ObjectMapper objectMapper;
  @Mock
  private InterviewSpeechRecognizer sttService;
  @Mock
  private InterviewSpeechSynthesizer ttsService;
  @Mock
  private DashscopeLlmService llmService;
  @Mock
  private VoiceInterviewService interviewService;
  @Mock
  private VoiceContextCompressor voiceContextCompressor;
  @Mock
  private interview.guide.modules.voiceinterview.context.VoiceHistoryLoader voiceHistoryLoader;
  @Mock
  private ObjectProvider<MeterRegistry> meterRegistryProvider;

  private VoiceInterviewWebSocketHandler handler;

  @AfterEach
  void tearDown() {
    if (handler != null) {
      handler.destroy();
    }
  }

  @Test
  @DisplayName("默认关闭开场音频预热，应用启动时不调用云端 TTS")
  void shouldNotWarmupOpeningAudioByDefault() throws InterruptedException {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    CountDownLatch ttsCalled = new CountDownLatch(1);
    lenient().when(ttsService.synthesize(anyString())).thenAnswer(invocation -> {
      ttsCalled.countDown();
      return new byte[0];
    });
    handler = newHandler(properties);

    assertThat(properties.isOpeningAudioWarmupEnabled()).isFalse();

    handler.warmupOpeningAudioCache();

    assertThat(ttsCalled.await(300, TimeUnit.MILLISECONDS)).isFalse();
  }

  @Test
  @DisplayName("显式开启开场音频预热后才调用云端 TTS")
  void shouldWarmupOpeningAudioWhenExplicitlyEnabled() throws InterruptedException {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    properties.setOpeningAudioWarmupEnabled(true);
    properties.getOpening().setSkillQuestions(Map.of("java-backend", "你好，开始面试。"));
    properties.getOpening().setAlgorithmQuestion("");
    properties.getOpening().setBackendQuestion("");
    CountDownLatch ttsCalled = new CountDownLatch(1);
    when(ttsService.synthesize("你好，开始面试。")).thenAnswer(invocation -> {
      ttsCalled.countDown();
      return new byte[0];
    });
    handler = newHandler(properties);

    handler.warmupOpeningAudioCache();

    assertThat(ttsCalled.await(1, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  @DisplayName("上一轮提交后到达的临时字幕不会推送到当前轮")
  void shouldIgnoreLatePartialAfterPreviousTurnWasSubmitted() throws Exception {
    WebSocketSession session = mock(WebSocketSession.class);
    handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
    prepareSttState("49", session, true);

    invokeHandleSttResult("49", "这是上一轮回答", false);

    verify(session, never()).sendMessage(any(TextMessage.class));
  }

  @Test
  @DisplayName("上一轮处理完成后当前轮临时字幕可以正常推送")
  void shouldSendPartialForCurrentTurnWhenNotProcessing() throws Exception {
    WebSocketSession session = mock(WebSocketSession.class);
    when(session.isOpen()).thenReturn(true);
    handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
    prepareSttState("49", session, false);

    invokeHandleSttResult("49", "这是当前轮回答", false);

    ArgumentCaptor<TextMessage> messageCaptor = ArgumentCaptor.forClass(TextMessage.class);
    verify(session).sendMessage(messageCaptor.capture());
    assertThat(messageCaptor.getValue().getPayload())
        .contains("\"type\":\"subtitle\"")
        .contains("这是当前轮回答");
  }

  @Test
  @DisplayName("缺少 ASR 密钥时只提示一次，定时检查和音频帧均不触发重连")
  void missingKeyStopsRetries() throws Exception {
    var session = mock(WebSocketSession.class);
    when(session.isOpen()).thenReturn(true);
    handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
    prepareSttState("49", session, false);
    doAnswer(call -> {
      Consumer<Throwable> error = call.getArgument(4);
      error.accept(new InterviewSpeechRecognizer.MissingApiKeyException());
      return null;
    }).when(sttService).startTranscription(anyString(), any(), any(), any(), any());

    ReflectionTestUtils.invokeMethod(handler, "startRealtimeStt", "49", session);
    var scheduler = (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(handler, "utteranceMergeScheduler");
    assertThat(scheduler.getQueue()).isEmpty();
    ReflectionTestUtils.invokeMethod(handler, "checkAsrReadyOrRetry", "49", session, 0);
    ReflectionTestUtils.invokeMethod(handler, "handleUserAudio", "49", "AA==");

    var messages = ArgumentCaptor.forClass(TextMessage.class);
    verify(session).sendMessage(messages.capture());
    assertThat(messages.getValue().getPayload()).contains("请先配置 ASR API Key");
    verify(sttService, never()).restartTranscription(anyString(), any(), any(), any(), any());
    verify(sttService, never()).sendAudio(anyString(), any());
  }

  @Test
  @DisplayName("语音连接暂未就绪时保留定时重连")
  void transientFailureStillRetries() throws Exception {
    var session = mock(WebSocketSession.class);
    when(session.isOpen()).thenReturn(true);
    handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
    prepareSttState("49", session, false);
    ReflectionTestUtils.invokeMethod(handler, "checkAsrReadyOrRetry", "49", session, 0);
    verify(sttService).restartTranscription(anyString(), any(), any(), any(), any());
    var messages = ArgumentCaptor.forClass(TextMessage.class);
    verify(session).sendMessage(messages.capture());
    assertThat(messages.getValue().getPayload()).contains("asr_reconnecting");
  }

  private VoiceInterviewWebSocketHandler newHandler(VoiceInterviewProperties properties) {
    return newHandler(properties, objectMapper);
  }

  private VoiceInterviewWebSocketHandler newHandler(
      VoiceInterviewProperties properties,
      ObjectMapper handlerObjectMapper) {
    interview.guide.common.config.AuthProperties authProperties =
        new interview.guide.common.config.AuthProperties();
    return new VoiceInterviewWebSocketHandler(
        handlerObjectMapper,
        sttService,
        ttsService,
        llmService,
        interviewService,
        voiceContextCompressor,
        voiceHistoryLoader,
        properties,
        authProperties,
        meterRegistryProvider
    );
  }

  private void prepareSttState(
      String sessionId,
      WebSocketSession session,
      boolean processing) throws Exception {
    fieldMap("sessions").put(sessionId, session);

    Class<?> stateType = Class.forName(
        VoiceInterviewWebSocketHandler.class.getName() + "$SessionState");
    Constructor<?> constructor = stateType.getDeclaredConstructor();
    constructor.setAccessible(true);
    Object state = constructor.newInstance();
    Method isProcessing = stateType.getDeclaredMethod("isProcessing");
    isProcessing.setAccessible(true);
    ((AtomicBoolean) isProcessing.invoke(state)).set(processing);
    fieldMap("sessionStates").put(sessionId, state);
  }

  private void invokeHandleSttResult(
      String sessionId,
      String text,
      boolean finalSegment) throws Exception {
    Method method = VoiceInterviewWebSocketHandler.class.getDeclaredMethod(
        "handleSttResult", String.class, String.class, boolean.class);
    method.setAccessible(true);
    method.invoke(handler, sessionId, text, finalSegment);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> fieldMap(String fieldName) throws Exception {
    Field field = VoiceInterviewWebSocketHandler.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (Map<String, Object>) field.get(handler);
  }

  @Nested
  @DisplayName("开场白与分块发射器")
  class OpeningAudio {

    private static final String OPENING = "你好，我是本场面试官。第一个问题：请介绍项目。";
    private static final String FIRST = "你好，我是本场面试官。";
    private static final String SECOND = "第一个问题：请介绍项目。";

    private WebSocketSession prepareSession(VoiceInterviewProperties properties) throws Exception {
      WebSocketSession session = mock(WebSocketSession.class);
      when(session.isOpen()).thenReturn(true);
      VoiceInterviewSessionEntity entity = new VoiceInterviewSessionEntity();
      when(interviewService.getSession(7L)).thenReturn(entity);
      when(voiceHistoryLoader.loadHistory("7", entity.getLlmProvider())).thenReturn(List.of());
      properties.getOpening().setSkillQuestions(Map.of());
      properties.getOpening().setAlgorithmQuestion("");
      properties.getOpening().setBackendQuestion(OPENING);
      handler = newHandler(properties, new ObjectMapper());
      fieldMap("sessions").put("7", session);
      return session;
    }

    private static Answer<Boolean> emittingAfter(long delayMillis, byte[] pcm, boolean complete) {
      return invocation -> {
        Thread.sleep(delayMillis);
        Consumer<byte[]> onAudio = invocation.getArgument(1);
        onAudio.accept(pcm);
        return complete;
      };
    }

    private void invokeOpening(WebSocketSession session) {
      ReflectionTestUtils.invokeMethod(handler, "triggerOpeningQuestionIfNeeded", "7", session);
    }

    @Test
    @DisplayName("开场白按句切分，音频片段严格按句序下发，最后一片标记 isLast 并以 audio_complete 收尾")
    void streamsOpeningAudioInSentenceOrder() throws Exception {
      VoiceInterviewProperties properties = new VoiceInterviewProperties();
      WebSocketSession session = prepareSession(properties);
      // 第二句先合成完成，验证下发仍按句序
      when(ttsService.synthesizeStream(eq(FIRST), any())).thenAnswer(emittingAfter(150, new byte[16], true));
      when(ttsService.synthesizeStream(eq(SECOND), any())).thenAnswer(emittingAfter(0, new byte[16], true));

      invokeOpening(session);

      List<TextMessage> messages = sentMessages(session, 4);
      assertThat(messages.get(0).getPayload()).contains("\"type\":\"text\"").contains("\"final\":true");
      assertThat(messages.get(1).getPayload()).contains("\"type\":\"audio_chunk\"").contains("\"index\":0");
      assertThat(messages.get(2).getPayload())
          .contains("\"type\":\"audio_chunk\"").contains("\"index\":1").contains("\"isLast\":true");
      assertThat(messages.get(3).getPayload()).contains("\"action\":\"audio_complete\"");

      Map<String, Object> cache = fieldMap("openingAudioCache");
      assertThat(cache).containsOnlyKeys(FIRST, SECOND);
    }

    @Test
    @DisplayName("合成过的开场白句子进入缓存，再次开场不再调用云端 TTS")
    void cachesOpeningSentences() throws Exception {
      VoiceInterviewProperties properties = new VoiceInterviewProperties();
      WebSocketSession session = prepareSession(properties);
      when(ttsService.synthesizeStream(anyString(), any()))
          .thenAnswer(emittingAfter(0, new byte[16], true));

      invokeOpening(session);
      sentMessages(session, 4);
      invokeOpening(session);

      sentMessages(session, 8);
      verify(ttsService, times(1)).synthesizeStream(eq(FIRST), any());
      verify(ttsService, times(1)).synthesizeStream(eq(SECOND), any());
    }

    @Test
    @DisplayName("某句合成失败时跳过该句，其余句子照常下发，结束仍以 audio_complete 为准")
    void skipsFailedOpeningSentence() throws Exception {
      VoiceInterviewProperties properties = new VoiceInterviewProperties();
      WebSocketSession session = prepareSession(properties);
      when(ttsService.synthesizeStream(eq(FIRST), any())).thenAnswer(emittingAfter(0, new byte[16], true));
      when(ttsService.synthesizeStream(eq(SECOND), any())).thenReturn(false);

      invokeOpening(session);

      List<TextMessage> messages = sentMessages(session, 3);
      assertThat(messages.get(1).getPayload()).contains("\"index\":0").contains("\"isLast\":false");
      assertThat(messages.get(2).getPayload()).contains("\"action\":\"audio_complete\"");
    }

    @Test
    @DisplayName("分块未开启时开场白整段合成后以单条 audio 消息下发")
    void sendsOpeningAsSingleFrameWhenChunkingDisabled() throws Exception {
      VoiceInterviewProperties properties = new VoiceInterviewProperties();
      properties.setChunkedAudioEnabled(false);
      WebSocketSession session = prepareSession(properties);
      when(ttsService.synthesize(OPENING)).thenReturn(new byte[16]);

      invokeOpening(session);

      List<TextMessage> messages = sentMessages(session, 2);
      assertThat(messages.get(1).getPayload()).contains("\"type\":\"audio\"").contains(OPENING);
      verify(ttsService, never()).synthesizeStream(anyString(), any());
    }

    private List<TextMessage> sentMessages(WebSocketSession session, int expectedCount) throws Exception {
      ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
      verify(session, timeout(5000).times(expectedCount)).sendMessage(captor.capture());
      return captor.getAllValues();
    }
  }
  @Nested
  @DisplayName("STT 日志隐私")
  class SttLogPrivacy {

    private final Logger handlerLogger =
        (Logger) LoggerFactory.getLogger(VoiceInterviewWebSocketHandler.class);
    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
    private ch.qos.logback.classic.Level originalLevel;

    @BeforeEach
    void setUpAppender() {
      originalLevel = handlerLogger.getLevel();
      handlerLogger.setLevel(ch.qos.logback.classic.Level.DEBUG);
      logAppender.start();
      handlerLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDownAppender() {
      handlerLogger.setLevel(originalLevel);
      handlerLogger.detachAppender(logAppender);
    }

    @Test
    @DisplayName("迟到与最终转写片段日志不包含转写原文，只记录长度")
    void shouldNotLogSttText() throws Exception {
      String lateMarker = "迟到转写敏感标记MARKER-STT-LATE-2e9b";
      String finalMarker = "最终转写敏感标记MARKER-STT-FINAL-c47a";
      WebSocketSession session = mock(WebSocketSession.class);
      when(session.isOpen()).thenReturn(true);
      handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
      prepareSttState("51", session, true);

      invokeHandleSttResult("51", lateMarker, false);

      prepareSttState("52", session, false);
      invokeHandleSttResult("52", finalMarker, true);

      StringBuilder logs = new StringBuilder();
      for (ILoggingEvent event : logAppender.list) {
        logs.append(event.getFormattedMessage()).append('\n');
      }
      assertThat(logs.toString()).doesNotContain(lateMarker);
      assertThat(logs.toString()).doesNotContain(finalMarker);
      assertThat(logs.toString()).contains("textLength=" + lateMarker.length());
      assertThat(logs.toString()).contains("textLength=" + finalMarker.length());
    }
  }
}
