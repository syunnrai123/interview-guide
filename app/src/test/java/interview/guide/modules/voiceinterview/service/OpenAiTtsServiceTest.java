package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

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
}
