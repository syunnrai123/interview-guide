package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

@DisplayName("OpenAI 兼容 TTS 服务")
class OpenAiTtsServiceTest {

  private OpenAiTtsService ttsService;

  @BeforeEach
  void setUp() {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    VoiceInterviewProperties.OpenAiTtsConfig tts = properties.getTts();
    tts.setBaseUrl("https://tts.invalid");
    tts.setModel("gpt-4o-mini-tts");
    tts.setApiKey("test-api-key");
    tts.setVoice("alloy");
    tts.setSpeed(1.0f);
    ttsService = new OpenAiTtsService(properties);
  }

  @Test
  @DisplayName("Should initialize service successfully")
  void initSuccessfulWhenConfigured() {
    assertDoesNotThrow(() -> ttsService.init());
  }

  @Test
  @DisplayName("Should return empty array for empty text")
  void synthesizeEmptyText() {
    assertThat(ttsService.synthesize("")).isEmpty();
  }

  @Test
  @DisplayName("Should return empty array for null text")
  void synthesizeNullText() {
    assertThat(ttsService.synthesize(null)).isEmpty();
  }

  @Test
  @DisplayName("Should return empty array for whitespace text")
  void synthesizeWhitespaceText() {
    assertThat(ttsService.synthesize("   ")).isEmpty();
  }

  @Test
  @DisplayName("缺少 API Key 时返回空数组并告警")
  void synthesizeWithoutApiKeyReturnsEmpty() {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    properties.getTts().setApiKey("");
    OpenAiTtsService unconfigured = new OpenAiTtsService(properties);
    assertThat(unconfigured.synthesize("你好")).isEmpty();
  }

  @Test
  @DisplayName("Should cleanup resources on destroy")
  void destroyDoesNotThrow() {
    assertDoesNotThrow(() -> ttsService.destroy());
  }

  @Test
  @DisplayName("reload 后继续按新配置构建客户端")
  void reloadAppliesNewConfig() {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    properties.getTts().setVoice("nova");
    assertDoesNotThrow(() -> ttsService.reload(properties));
    assertDoesNotThrow(() -> ttsService.init());
  }

  @Test
  @DisplayName("缺少 API Key 时连接测试直接失败")
  void testConnectionWithoutApiKey() {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    properties.getTts().setApiKey("");
    OpenAiTtsService unconfigured = new OpenAiTtsService(properties);

    ProviderTestResult result = unconfigured.testConnection();

    assertThat(result.success()).isFalse();
    assertThat(result.message()).contains("API Key");
  }

  @Test
  @DisplayName("连接测试真实调用合成端点，成功时返回模型与音色")
  void testConnectionCallsSpeechEndpoint() throws Exception {
    MockWebServer server = new MockWebServer();
    server.start();
    try {
      server.enqueue(new MockResponse().setBody("pcm-bytes").setHeader("Content-Type", "audio/pcm"));
      VoiceInterviewProperties properties = new VoiceInterviewProperties();
      properties.getTts().setBaseUrl(server.url("/v1").toString());
      properties.getTts().setApiKey("test-api-key");

      ProviderTestResult result = new OpenAiTtsService(properties).testConnection();

      assertThat(result.success()).as(result.message()).isTrue();
      assertThat(result.message()).contains("gpt-4o-mini-tts").contains("alloy");
      RecordedRequest request = server.takeRequest();
      assertThat(request).isNotNull();
      assertThat(request.getHeader("Authorization")).isEqualTo("Bearer test-api-key");
      assertThat(request.getPath()).endsWith("/audio/speech");
    } finally {
      server.shutdown();
    }
  }

  @Test
  @DisplayName("上游拒绝时连接测试失败并带上状态码")
  void testConnectionReportsUpstreamFailure() throws IOException {
    MockWebServer server = new MockWebServer();
    server.start();
    try {
      server.enqueue(new MockResponse().setResponseCode(401).setBody("{\"error\":{\"message\":\"bad key\"}}"));
      VoiceInterviewProperties properties = new VoiceInterviewProperties();
      properties.getTts().setBaseUrl(server.url("/v1").toString());
      properties.getTts().setApiKey("bad-key");

      ProviderTestResult result = new OpenAiTtsService(properties).testConnection();

      assertThat(result.success()).isFalse();
      assertThat(result.message()).contains("TTS 合成失败").contains("401");
    } finally {
      server.shutdown();
    }
  }

  @Nested
  @DisplayName("流式合成")
  class Streaming {

    private VoiceInterviewProperties properties;

    @BeforeEach
    void setUp() {
      properties = new VoiceInterviewProperties();
      properties.getTts().setBaseUrl("https://tts.invalid");
      properties.getTts().setApiKey("test-api-key");
    }

    private OpenAiTtsService serviceFor(MockWebServer server) {
      properties.getTts().setBaseUrl(server.url("/v1").toString());
      return new OpenAiTtsService(properties);
    }

    @Test
    @DisplayName("音频随响应流分段回调，请求携带流式参数")
    void streamsAudioPieces() throws Exception {
      MockWebServer server = new MockWebServer();
      server.start();
      try {
        byte[] body = new byte[20_000];
        server.enqueue(new MockResponse().setBody(new okio.Buffer().write(body)));
        List<byte[]> pieces = new ArrayList<>();

        boolean complete = serviceFor(server).synthesizeStream("你好", piece -> pieces.add(piece));

        assertThat(complete).isTrue();
        ByteArrayOutputStream collected = new ByteArrayOutputStream();
        pieces.forEach(collected::writeBytes);
        assertThat(collected.toByteArray()).isEqualTo(body);
        // Spring AI 每次最多读 8192 字节，20 000 字节至少分 3 段
        assertThat(pieces.size()).isGreaterThanOrEqualTo(3);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getBody().readUtf8()).contains("\"stream_format\"");
      } finally {
        server.shutdown();
      }
    }

    @Test
    @DisplayName("端点拒绝流式参数时回退整段调用，之后不再尝试流式")
    void fallsBackWhenStreamFormatRejected() throws Exception {
      MockWebServer server = new MockWebServer();
      server.start();
      try {
        server.enqueue(new MockResponse().setResponseCode(400)
            .setBody("{\"error\":{\"message\":\"unknown parameter: stream_format\"}}"));
        server.enqueue(new MockResponse().setBody("pcm-one"));
        server.enqueue(new MockResponse().setBody("pcm-two"));
        List<byte[]> pieces = new ArrayList<>();
        OpenAiTtsService service = serviceFor(server);

        assertThat(service.synthesizeStream("第一句", pieces::add)).isTrue();
        assertThat(service.synthesizeStream("第二句", pieces::add)).isTrue();

        assertThat(pieces).extracting(String::new).containsExactly("pcm-one", "pcm-two");
        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(server.takeRequest().getBody().readUtf8()).contains("\"stream_format\"");
        assertThat(server.takeRequest().getBody().readUtf8()).doesNotContain("\"stream_format\"");
        assertThat(server.takeRequest().getBody().readUtf8()).doesNotContain("\"stream_format\"");
      } finally {
        server.shutdown();
      }
    }

    @Test
    @DisplayName("服务端错误只判定本句失败：不回退整段调用，也不关闭流式")
    void doesNotFallBackOnServerError() throws Exception {
      MockWebServer server = new MockWebServer();
      server.start();
      try {
        // 按请求体区分，第一句无论重试多少次都返回 500，第二句正常；请求体在分发器里读过一次，记录下来供断言
        List<String> requestBodies = new CopyOnWriteArrayList<>();
        server.setDispatcher(new Dispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) {
            String body = request.getBody().readUtf8();
            requestBodies.add(body);
            return body.contains("第一句")
                ? new MockResponse().setResponseCode(500).setBody("boom")
                : new MockResponse().setBody("pcm");
          }
        });
        List<byte[]> pieces = new ArrayList<>();
        OpenAiTtsService service = serviceFor(server);

        assertThat(service.synthesizeStream("第一句", pieces::add)).isFalse();
        assertThat(service.synthesizeStream("第二句", pieces::add)).isTrue();

        assertThat(pieces).extracting(String::new).containsExactly("pcm");
        assertThat(requestBodies).hasSizeGreaterThanOrEqualTo(2)
            .allSatisfy(body -> assertThat(body).contains("\"stream_format\""));
      } finally {
        server.shutdown();
      }
    }

    @Test
    @DisplayName("响应流中途断开时本句失败并保留已收到的片段，不回退整段调用")
    void keepsPartialPiecesWhenStreamCutOff() throws Exception {
      MockWebServer server = new MockWebServer();
      server.start();
      try {
        server.enqueue(new MockResponse().setBody("partial-body-bytes")
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));
        server.enqueue(new MockResponse().setBody("pcm"));
        List<byte[]> cutOffPieces = new ArrayList<>();
        List<byte[]> okPieces = new ArrayList<>();
        OpenAiTtsService service = serviceFor(server);

        assertThat(service.synthesizeStream("第一句", cutOffPieces::add)).isFalse();
        assertThat(service.synthesizeStream("第二句", okPieces::add)).isTrue();

        assertThat(cutOffPieces).allSatisfy(piece ->
            assertThat("partial-body-bytes").startsWith(new String(piece, StandardCharsets.UTF_8)));
        assertThat(okPieces).extracting(String::new).containsExactly("pcm");
        assertThat(server.getRequestCount()).isEqualTo(2);
      } finally {
        server.shutdown();
      }
    }

    @Test
    @DisplayName("上游不应答时按读空闲超时失败，且只重试一次")
    void failsOnReadTimeoutWithSingleRetry() throws Exception {
      properties.setTtsConnectTimeoutSeconds(6);
      properties.setTtsTimeoutSeconds(1);
      MockWebServer server = new MockWebServer();
      server.start();
      try {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        OpenAiTtsService service = serviceFor(server);

        long start = System.nanoTime();
        assertThat(service.synthesizeStream("你好", piece -> { })).isFalse();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        // 两次尝试各 1 秒读超时加一次退避，远小于 Spring AI 默认的 60 秒整次上限
        assertThat(elapsed).isLessThan(Duration.ofSeconds(5));
        assertThat(server.getRequestCount()).isEqualTo(2);
      } finally {
        server.shutdown();
      }
    }
  }
}
