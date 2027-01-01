package interview.guide.modules.llmprovider.service;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.modules.llmprovider.dto.EdgeVoiceDTO;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.TtsConfigDTO;
import interview.guide.modules.llmprovider.dto.TtsConfigRequest;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.TtsProtocol;
import interview.guide.modules.voiceinterview.service.AsrProtocolRouter;
import interview.guide.modules.voiceinterview.service.TtsProtocolRouter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("TTS 配置管理")
class TtsConfigServiceTest {

  private static final String SHARED_KEY = "sk-shared";

  @Mock
  private LlmProviderProperties properties;
  @Mock
  private LlmProviderRegistry registry;
  @Mock
  private AsrProtocolRouter asrService;
  @Mock
  private TtsProtocolRouter ttsService;

  private VoiceInterviewProperties voiceProperties;
  private LlmProviderConfigService service;
  private Path tempYaml;

  @BeforeEach
  void setUp(@TempDir Path tempDir) throws IOException {
    Path tempEnv = tempDir.resolve(".env");
    tempYaml = tempDir.resolve("application.yml");
    Files.writeString(tempYaml, """
        app:
          voice-interview:
            asr:
              model: old-asr
            tts:
              model: old-tts
        """);
    Files.writeString(tempEnv, "PROVIDER_OPENAI_AUDIO_API_KEY=" + SHARED_KEY + "\n");

    when(properties.getConfigYamlPath()).thenReturn(tempYaml.toString());
    when(properties.getConfigEnvPath()).thenReturn(tempEnv.toString());

    voiceProperties = new VoiceInterviewProperties();
    voiceProperties.getTts().setApiKey(SHARED_KEY);
    voiceProperties.getAsr().setApiKey(SHARED_KEY);
    voiceProperties.getRealtime().setApiKey(SHARED_KEY);
    service = new LlmProviderConfigService(properties, registry, voiceProperties, asrService, ttsService);
  }

  /** 只填写协议、模型、音色与语速，密钥留空表示不改动 */
  private static TtsConfigRequest request(TtsProtocol protocol, String model, String voice, Float speed) {
    return new TtsConfigRequest(protocol, model, null, voice, speed);
  }

  @Test
  @DisplayName("读取配置时返回协议与脱敏后的 API Key")
  void exposesProtocol() {
    TtsConfigDTO dto = service.getTtsConfig();

    assertThat(dto.getProtocol()).isEqualTo(TtsProtocol.OPENAI);
    assertThat(dto.getVoice()).isEqualTo("alloy");
    assertThat(dto.getMaskedApiKey()).isEqualTo("sk-***red");
  }

  @Nested
  @DisplayName("OpenAI 兼容协议")
  class OpenAi {

    @Test
    @DisplayName("保存模型、音色与语速并写回 YAML")
    void savesModelVoiceAndSpeed() throws IOException {
      service.updateTtsConfig(request(null, "tts-1", "nova", 1.2f));

      assertThat(voiceProperties.getTts().getModel()).isEqualTo("tts-1");
      assertThat(voiceProperties.getTts().getVoice()).isEqualTo("nova");
      assertThat(voiceProperties.getTts().getSpeed()).isEqualTo(1.2f);
      assertThat(Files.readString(tempYaml))
          .contains("protocol: OPENAI")
          .contains("model: tts-1")
          .contains("voice: nova");
      verify(ttsService).reload(voiceProperties);
      verify(ttsService, never()).testConnection();
    }

    @Test
    @DisplayName("连接测试委托给当前协议的实现")
    void delegatesConnectionTest() {
      when(ttsService.testConnection()).thenReturn(
          ProviderTestResult.builder().success(true).message("TTS 合成成功").build());

      assertThat(service.testTtsConfig().success()).isTrue();
      verify(ttsService).testConnection();
    }
  }

  @Nested
  @DisplayName("Edge 在线协议")
  class EdgeTts {

    @Test
    @DisplayName("切换协议与音色无需密钥，不改动共享密钥与环境变量")
    void switchesProtocolWithoutApiKey() throws IOException {
      service.updateTtsConfig(request(TtsProtocol.EDGE_TTS, null, "zh-CN-XiaoxiaoNeural", 1.1f));

      assertThat(voiceProperties.getTts().getProtocol()).isEqualTo(TtsProtocol.EDGE_TTS);
      assertThat(voiceProperties.getTts().getVoice()).isEqualTo("zh-CN-XiaoxiaoNeural");
      assertThat(voiceProperties.getTts().getApiKey()).isEqualTo(SHARED_KEY);
      assertThat(voiceProperties.getAsr().getApiKey()).isEqualTo(SHARED_KEY);
      assertThat(voiceProperties.getRealtime().getApiKey()).isEqualTo(SHARED_KEY);
      assertThat(Files.readString(tempYaml)).contains("protocol: EDGE_TTS");
      verify(ttsService).reload(voiceProperties);
      verify(asrService, never()).reload(voiceProperties);
    }

    @Test
    @DisplayName("切回 OpenAI 协议后保存的密钥仍同步给 Realtime 协议的 ASR 与全双工")
    void switchingBackKeepsSharedKeyBehaviour() {
      voiceProperties.getTts().setProtocol(TtsProtocol.EDGE_TTS);

      service.updateTtsConfig(new TtsConfigRequest(TtsProtocol.OPENAI, null, "sk-edge-back", null, null));

      assertThat(voiceProperties.getTts().getProtocol()).isEqualTo(TtsProtocol.OPENAI);
      assertThat(voiceProperties.getTts().getApiKey()).isEqualTo("sk-edge-back");
      assertThat(voiceProperties.getAsr().getApiKey()).isEqualTo("sk-edge-back");
      verify(asrService).reload(voiceProperties);
    }

    @Test
    @DisplayName("音色列表委托给 TTS 协议路由")
    void delegatesVoiceList() {
      List<EdgeVoiceDTO> voices = List.of(
          new EdgeVoiceDTO("zh-CN-XiaoxiaoNeural", "Xiaoxiao", "Female", "zh-CN", "GA", List.of()));
      when(ttsService.listEdgeVoices()).thenReturn(voices);

      assertThat(service.listEdgeTtsVoices()).isEqualTo(voices);
    }
  }
}
