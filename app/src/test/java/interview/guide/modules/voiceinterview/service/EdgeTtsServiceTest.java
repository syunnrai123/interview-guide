package interview.guide.modules.voiceinterview.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.modules.llmprovider.dto.EdgeVoiceDTO;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import okhttp3.OkHttpClient;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

@DisplayName("Edge 在线 TTS 服务")
class EdgeTtsServiceTest {

  private static final String SERVER_DATE = "Wed, 01 Jan 2025 00:10:00 GMT";
  private static final String VOICES_JSON = """
      [
        {"Name":"Microsoft Server Speech Text to Speech Voice (zh-CN, Xiaoxiao)",
         "ShortName":"zh-CN-XiaoxiaoNeural","Gender":"Female","Locale":"zh-CN",
         "FriendlyName":"Xiaoxiao","Status":"GA",
         "VoiceTag":{"ContentCategories":["General"],"VoicePersonalities":["Warm","Lively"]}},
        {"ShortName":"en-US-EmmaMultilingualNeural","Gender":"Female","Locale":"en-US",
         "FriendlyName":"Emma","Status":"Preview","VoiceTag":{}}
      ]
      """;

  private MockWebServer server;
  private VoiceInterviewProperties properties;
  private EdgeTtsDrm drm;
  private EdgeTtsService service;
  private final List<String> clientMessages = new ArrayList<>();

  @BeforeEach
  void setUp() throws IOException {
    server = new MockWebServer();
    server.start();
    properties = new VoiceInterviewProperties();
    properties.getTts().setVoice("zh-CN-XiaoxiaoNeural");
    properties.getTts().setSpeed(1.0f);
    properties.setTtsTimeoutSeconds(3);
    properties.setTtsConnectTimeoutSeconds(2);
    // 本机时钟比服务端的 Date 头慢 10 分钟
    drm = spy(new EdgeTtsDrm(Clock.fixed(Instant.parse("2025-01-01T00:00:00Z"), ZoneOffset.UTC)));
    service = newService(new OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build());
  }

  @AfterEach
  void tearDown() throws IOException {
    server.shutdown();
  }

  private EdgeTtsService newService(OkHttpClient client) {
    return new EdgeTtsService(properties, drm, client,
        server.url("/synth?TrustedClientToken=abc").toString(),
        server.url("/voices?trustedclienttoken=abc").toString());
  }

  private static byte[] sampleMp3() throws IOException {
    try (InputStream in = EdgeTtsServiceTest.class.getResourceAsStream("/edge-tts/zh-CN-XiaoxiaoNeural-sample.mp3")) {
      return in.readAllBytes();
    }
  }

  private static byte[] binaryFrame(String headers, byte[] payload) {
    byte[] headerBytes = headers.getBytes(StandardCharsets.UTF_8);
    byte[] frame = new byte[2 + headerBytes.length + payload.length];
    frame[0] = (byte) (headerBytes.length >>> 8);
    frame[1] = (byte) headerBytes.length;
    System.arraycopy(headerBytes, 0, frame, 2, headerBytes.length);
    System.arraycopy(payload, 0, frame, 2 + headerBytes.length, payload.length);
    return frame;
  }

  /** MockWebServer 的服务端在收到关闭握手时不会自动回应，必须显式回 close 才能让连接真正关闭。 */
  private abstract static class ServerScript extends WebSocketListener {

    @Override
    public void onClosing(WebSocket webSocket, int code, String reason) {
      webSocket.close(code, reason);
    }
  }

  private static String textFrame(String path) {
    return "X-RequestId:req\r\nContent-Type:application/json; charset=utf-8\r\nPath:" + path + "\r\n\r\n";
  }

  /** 收到 SSML 后按上游行为回放：turn.start、分片音频、终止空帧、元数据、turn.end。 */
  private MockResponse audioUpgrade(byte[] mp3, int splitAt) {
    return new MockResponse().withWebSocketUpgrade(new ServerScript() {
      @Override
      public void onMessage(WebSocket webSocket, String text) {
        clientMessages.add(text);
        if (!text.contains("Path:ssml")) {
          return;
        }
        webSocket.send(textFrame("turn.start"));
        webSocket.send(ByteString.of(binaryFrame("Path:audio\r\nContent-Type:audio/mpeg\r\n",
            Arrays.copyOfRange(mp3, 0, splitAt))));
        webSocket.send(ByteString.of(binaryFrame("Path:audio\r\nContent-Type:audio/mpeg\r\n",
            Arrays.copyOfRange(mp3, splitAt, mp3.length))));
        webSocket.send(ByteString.of(binaryFrame("Path:audio\r\n", new byte[0])));
        webSocket.send(textFrame("audio.metadata").replace("\r\n\r\n", "\r\n\r\n{\"Metadata\":[]}"));
        webSocket.send(textFrame("turn.end"));
      }
    });
  }

  private MockResponse forbidden() {
    return new MockResponse().setResponseCode(403).addHeader("Date", SERVER_DATE);
  }


  @Nested
  @DisplayName("语音合成")
  class Synthesis {

    @Test
    @DisplayName("按上游协议握手并收发，MP3 分片解码为 PCM")
    void synthesizesPcmFromAudioFrames() throws Exception {
      byte[] mp3 = sampleMp3();
      server.enqueue(audioUpgrade(mp3, mp3.length / 3));

      byte[] pcm = service.synthesizeOrThrow("你好，面试官 & 候选人");

      assertThat(pcm).containsExactly(EdgeTtsProtocol.decodeMp3ToPcm16(mp3));
      RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
      assertThat(request).isNotNull();
      assertThat(request.getRequestUrl()).isNotNull();
      assertThat(request.getRequestUrl().queryParameter("Sec-MS-GEC"))
          .isEqualTo(EdgeTtsDrm.generateSecMsGecV2(1735689600.0));
      assertThat(request.getRequestUrl().queryParameter("Sec-MS-GEC-Version"))
          .isEqualTo(EdgeTtsProtocol.SEC_MS_GEC_VERSION);
      assertThat(request.getRequestUrl().queryParameter("ConnectionId")).hasSize(32);
      assertThat(request.getHeader("Origin")).isEqualTo("chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold");
      assertThat(request.getHeader("Cookie")).startsWith("muid=").endsWith(";");

      assertThat(clientMessages).hasSize(2);
      assertThat(clientMessages.get(0)).contains("Path:speech.config").contains(EdgeTtsProtocol.OUTPUT_FORMAT);
      assertThat(clientMessages.get(1))
          .contains("Path:ssml")
          .contains("<voice name='Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)'>")
          .contains("rate='+0%'")
          .contains("你好，面试官 &amp; 候选人");
    }

    @Test
    @DisplayName("空白文本不请求上游")
    void skipsBlankText() {
      assertThat(service.synthesize("  ")).isEmpty();
      assertThat(server.getRequestCount()).isZero();
    }

    @Test
    @DisplayName("音频帧一到就回调解码出的 PCM，不等 turn.end")
    void streamsPcmBeforeTurnEnds() throws Exception {
      byte[] mp3 = sampleMp3();
      CountDownLatch firstHalfSent = new CountDownLatch(1);
      CountDownLatch releaseTurnEnd = new CountDownLatch(1);
      server.enqueue(new MockResponse().withWebSocketUpgrade(new ServerScript() {
        @Override
        public void onMessage(WebSocket webSocket, String text) {
          if (!text.contains("Path:ssml")) {
            return;
          }
          webSocket.send(textFrame("turn.start"));
          webSocket.send(ByteString.of(binaryFrame("Path:audio\r\nContent-Type:audio/mpeg\r\n",
              Arrays.copyOfRange(mp3, 0, mp3.length / 2))));
          firstHalfSent.countDown();
          try {
            releaseTurnEnd.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          webSocket.send(ByteString.of(binaryFrame("Path:audio\r\nContent-Type:audio/mpeg\r\n",
              Arrays.copyOfRange(mp3, mp3.length / 2, mp3.length))));
          webSocket.send(textFrame("turn.end"));
        }
      }));
      List<byte[]> pieces = new CopyOnWriteArrayList<>();
      AtomicBoolean complete = new AtomicBoolean();
      Thread call = Thread.ofVirtual().start(() -> complete.set(service.synthesizeStream("你好", pieces::add)));

      assertThat(firstHalfSent.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(waitForPieces(pieces)).as("turn.end 之前就应有 PCM 回调").isTrue();
      assertThat(call.isAlive()).as("turn.end 之前合成不应结束").isTrue();

      releaseTurnEnd.countDown();
      call.join(10_000);
      assertThat(complete).isTrue();
      ByteArrayOutputStream pcm = new ByteArrayOutputStream();
      pieces.forEach(pcm::writeBytes);
      assertThat(pcm.toByteArray()).containsExactly(EdgeTtsProtocol.decodeMp3ToPcm16(mp3));
    }

    private boolean waitForPieces(List<byte[]> pieces) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (pieces.isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      return !pieces.isEmpty();
    }

    @Test
    @DisplayName("握手 403 时按服务端时间校正令牌并重试一次")
    void retriesOnceAfterForbidden() throws Exception {
      byte[] mp3 = sampleMp3();
      server.enqueue(forbidden());
      server.enqueue(audioUpgrade(mp3, mp3.length / 2));

      byte[] pcm = service.synthesize("你好");

      assertThat(pcm).isNotEmpty();
      verify(drm).handleForbidden(SERVER_DATE);
      assertThat(server.getRequestCount()).isEqualTo(2);
      assertThat(server.takeRequest(2, TimeUnit.SECONDS).getRequestUrl().queryParameter("Sec-MS-GEC"))
          .isEqualTo(EdgeTtsDrm.generateSecMsGecV2(1735689600.0));
      assertThat(server.takeRequest(2, TimeUnit.SECONDS).getRequestUrl().queryParameter("Sec-MS-GEC"))
          .isEqualTo(EdgeTtsDrm.generateSecMsGecV2(1735690200.0));
    }

    @Test
    @DisplayName("重试后仍被拒绝则放弃，synthesize 返回空数组而 synthesizeOrThrow 抛出异常")
    void givesUpAfterSecondForbidden() throws Exception {
      server.enqueue(forbidden());
      server.enqueue(forbidden());

      assertThat(service.synthesize("你好")).isEmpty();
      assertThat(server.getRequestCount()).isEqualTo(2);

      server.enqueue(forbidden());
      server.enqueue(forbidden());
      assertThatThrownBy(() -> service.synthesizeOrThrow("你好"))
          .isInstanceOf(EdgeTtsProtocol.ForbiddenException.class)
          .hasMessageContaining("403");
    }

    @Test
    @DisplayName("上游迟迟不返回时在合成超时后失败")
    void timesOutWhenServerStaysSilent() throws Exception {
      server.enqueue(new MockResponse().withWebSocketUpgrade(new ServerScript() {
        @Override
        public void onMessage(WebSocket webSocket, String text) {
          clientMessages.add(text);
        }
      }));
      properties.setTtsTimeoutSeconds(1);
      service = newService(new OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build());

      long start = System.nanoTime();
      assertThatThrownBy(() -> service.synthesizeOrThrow("你好"))
          .isInstanceOf(TimeoutException.class)
          .hasMessageContaining("超时");
      assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(5000);
    }

    @Test
    @DisplayName("连接在收到音频前被服务端关闭时失败")
    void failsWhenConnectionClosesEarly() {
      server.enqueue(new MockResponse().withWebSocketUpgrade(new ServerScript() {
        @Override
        public void onMessage(WebSocket webSocket, String text) {
          if (text.contains("Path:ssml")) {
            webSocket.close(1000, "bye");
          }
        }
      }));

      assertThatThrownBy(() -> service.synthesizeOrThrow("你好"))
          .isInstanceOf(IOException.class)
          .hasMessageContaining("合成完成前关闭");
      assertThat(service.synthesize("你好")).isEmpty();
    }

    @Test
    @DisplayName("一轮正常结束但没有音频时视为失败")
    void failsWhenTurnEndsWithoutAudio() {
      server.enqueue(new MockResponse().withWebSocketUpgrade(new ServerScript() {
        @Override
        public void onMessage(WebSocket webSocket, String text) {
          if (text.contains("Path:ssml")) {
            webSocket.send(textFrame("turn.start"));
            webSocket.send(textFrame("turn.end"));
          }
        }
      }));

      assertThatThrownBy(() -> service.synthesizeOrThrow("你好"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("未返回音频");
    }

    @Test
    @DisplayName("重载配置后使用新的音色与语速")
    void appliesReloadedConfig() throws Exception {
      byte[] mp3 = sampleMp3();
      properties.getTts().setVoice("zh-CN-YunxiNeural");
      properties.getTts().setSpeed(1.5f);
      service.reload(properties);
      server.enqueue(audioUpgrade(mp3, mp3.length / 2));

      service.synthesize("你好");

      assertThat(clientMessages.get(1))
          .contains("(zh-CN, YunxiNeural)")
          .contains("rate='+50%'");
    }
  }

  @Nested
  @DisplayName("音色回退")
  class VoiceFallback {

    @Test
    @DisplayName("短名与完整名原样使用，OpenAI 音色名与空白回退为默认中文音色")
    void resolvesConfiguredVoice() {
      String full = "Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)";

      assertThat(EdgeTtsService.resolveVoice(" zh-CN-YunxiNeural ")).isEqualTo("zh-CN-YunxiNeural");
      assertThat(EdgeTtsService.resolveVoice(full)).isEqualTo(full);
      assertThat(EdgeTtsService.resolveVoice("alloy")).isEqualTo(EdgeTtsService.DEFAULT_VOICE);
      assertThat(EdgeTtsService.resolveVoice("")).isEqualTo(EdgeTtsService.DEFAULT_VOICE);
      assertThat(EdgeTtsService.resolveVoice(null)).isEqualTo(EdgeTtsService.DEFAULT_VOICE);
    }
  }

  @Nested
  @DisplayName("连接测试")
  class Connection {

    @Test
    @DisplayName("合成成功时返回成功结果与音色名")
    void reportsSuccess() throws Exception {
      byte[] mp3 = sampleMp3();
      server.enqueue(audioUpgrade(mp3, mp3.length / 2));

      ProviderTestResult result = service.testConnection();

      assertThat(result.success()).as(result.message()).isTrue();
      assertThat(result.message()).contains("zh-CN-XiaoxiaoNeural");
      assertThat(result.model()).isEqualTo("zh-CN-XiaoxiaoNeural");
      assertThat(clientMessages.get(1)).contains("你好");
    }

    @Test
    @DisplayName("失败时返回带原因的失败结果而不抛异常")
    void reportsFailure() {
      server.enqueue(forbidden());
      server.enqueue(forbidden());

      ProviderTestResult result = service.testConnection();

      assertThat(result.success()).isFalse();
      assertThat(result.message()).contains("403");
    }
  }

  @Nested
  @DisplayName("音色列表")
  class Voices {

    @Test
    @DisplayName("解析上游字段并在一小时内复用缓存")
    void parsesAndCachesVoices() throws Exception {
      server.enqueue(new MockResponse().setBody(VOICES_JSON));

      List<EdgeVoiceDTO> voices = service.listVoices();

      assertThat(voices).hasSize(2);
      assertThat(voices.get(0))
          .extracting(EdgeVoiceDTO::shortName, EdgeVoiceDTO::friendlyName, EdgeVoiceDTO::gender,
              EdgeVoiceDTO::locale, EdgeVoiceDTO::status, EdgeVoiceDTO::personalityTags)
          .containsExactly("zh-CN-XiaoxiaoNeural", "Xiaoxiao", "Female", "zh-CN", "GA", List.of("Warm", "Lively"));
      assertThat(voices.get(1).personalityTags()).isEmpty();
      RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
      assertThat(request.getRequestUrl().queryParameter("Sec-MS-GEC-Version")).isEqualTo(EdgeTtsProtocol.SEC_MS_GEC_VERSION);
      assertThat(request.getHeader("Sec-Fetch-Mode")).isEqualTo("cors");

      assertThat(service.listVoices()).isEqualTo(voices);
      assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("403 时校正令牌后重试一次")
    void retriesOnceAfterForbidden() throws Exception {
      server.enqueue(forbidden());
      server.enqueue(new MockResponse().setBody(VOICES_JSON));

      assertThat(service.listVoices()).hasSize(2);
      verify(drm).handleForbidden(SERVER_DATE);
      assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("上游持续失败时转为业务异常且不缓存结果")
    void convertsFailureToBusinessException() throws Exception {
      server.enqueue(forbidden());
      server.enqueue(forbidden());

      assertThatThrownBy(() -> service.listVoices())
          .isInstanceOf(BusinessException.class)
          .hasMessageContaining("音色列表");
      assertThat(server.getRequestCount()).isEqualTo(2);

      server.enqueue(new MockResponse().setBody(VOICES_JSON));
      assertThat(service.listVoices()).hasSize(2);
    }
  }
}
