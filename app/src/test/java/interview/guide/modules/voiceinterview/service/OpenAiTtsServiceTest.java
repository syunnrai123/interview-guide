package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
}
