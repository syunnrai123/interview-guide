package interview.guide.modules.llmprovider.service;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.modules.llmprovider.dto.AsrConfigDTO;
import interview.guide.modules.llmprovider.dto.AsrConfigRequest;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.TtsConfigRequest;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.AsrProtocol;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ASR 配置管理")
class AsrConfigServiceTest {

  private static final String SHARED_KEY = "sk-shared-old";
  private static final String HTTP_KEY = "sk-siliconflow";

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
  private Path tempEnv;

  @BeforeEach
  void setUp(@TempDir Path tempDir) throws IOException {
    tempYaml = tempDir.resolve("application.yml");
    tempEnv = tempDir.resolve(".env");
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
    voiceProperties.getAsr().setApiKey(SHARED_KEY);
    voiceProperties.getTts().setApiKey(SHARED_KEY);
    voiceProperties.getRealtime().setApiKey(SHARED_KEY);
    service = new LlmProviderConfigService(properties, registry, voiceProperties, asrService, ttsService);
  }

  /** 只填写协议、URL、模型、密钥与 VAD 参数，其余保持原值 */
  private static AsrConfigRequest asrRequest(AsrProtocol protocol, String url, String model,
      String apiKey, Float vadThreshold, Integer vadMinSpeechMs, Integer vadMaxSegmentMs) {
    return new AsrConfigRequest(protocol, url, model, apiKey, null, null, null, null, null, null,
        null, vadThreshold, vadMinSpeechMs, vadMaxSegmentMs);
  }

  @Test
  @DisplayName("读取配置时返回协议、VAD 参数与脱敏后的 API Key")
  void exposesProtocolAndVadSettings() {
    AsrConfigDTO dto = service.getAsrConfig();

    assertThat(dto.getProtocol()).isEqualTo(AsrProtocol.REALTIME_WS);
    assertThat(dto.getVadEnergyThreshold()).isEqualTo(0.015f);
    assertThat(dto.getVadMinSpeechMs()).isEqualTo(250);
    assertThat(dto.getVadMaxSegmentMs()).isEqualTo(20000);
    assertThat(dto.getMaskedApiKey()).isEqualTo("sk-***old");
  }

  @Nested
  @DisplayName("Realtime WebSocket 协议")
  class RealtimeWebSocket {

    @Test
    @DisplayName("保存密钥时同步给 TTS 与全双工，并写入共享环境变量")
    void sharesApiKeyAcrossVoiceServices() throws IOException {
      service.updateAsrConfig(asrRequest(null, null, null, "sk-new", null, null, null));

      assertThat(voiceProperties.getAsr().getApiKey()).isEqualTo("sk-new");
      assertThat(voiceProperties.getTts().getApiKey()).isEqualTo("sk-new");
      assertThat(voiceProperties.getRealtime().getApiKey()).isEqualTo("sk-new");
      assertThat(Files.readString(tempEnv)).isEqualTo("PROVIDER_OPENAI_AUDIO_API_KEY=sk-new\n");
      verify(asrService).reload(voiceProperties);
      verify(ttsService).reload(voiceProperties);
    }

    @Test
    @DisplayName("YAML 中写入协议与共享密钥占位符")
    void writesProtocolToYaml() throws IOException {
      service.updateAsrConfig(asrRequest(AsrProtocol.REALTIME_WS, null, null, null, null, null, null));

      assertThat(Files.readString(tempYaml))
          .contains("protocol: REALTIME_WS")
          .contains("api-key: ${PROVIDER_OPENAI_AUDIO_API_KEY}");
    }
  }

  @Nested
  @DisplayName("HTTP 整段转写协议")
  class HttpTranscription {

    @Test
    @DisplayName("保存密钥只写独立环境变量，不扩散到 TTS 与全双工")
    void keepsApiKeyIsolated() throws IOException {
      service.updateAsrConfig(asrRequest(AsrProtocol.HTTP_TRANSCRIPTION, null, null, HTTP_KEY, null, null, null));

      assertThat(voiceProperties.getAsr().getApiKey()).isEqualTo(HTTP_KEY);
      assertThat(voiceProperties.getTts().getApiKey()).isEqualTo(SHARED_KEY);
      assertThat(voiceProperties.getRealtime().getApiKey()).isEqualTo(SHARED_KEY);
      assertThat(Files.readString(tempEnv))
          .contains("PROVIDER_ASR_HTTP_API_KEY=" + HTTP_KEY)
          .contains("PROVIDER_OPENAI_AUDIO_API_KEY=" + SHARED_KEY);
      verify(asrService).reload(voiceProperties);
      verify(ttsService, never()).reload(any());
    }

    @Test
    @DisplayName("YAML 中写入协议、VAD 参数与带回退的密钥占位符")
    void writesProtocolAndVadToYaml() throws IOException {
      service.updateAsrConfig(asrRequest(AsrProtocol.HTTP_TRANSCRIPTION,
          "https://api.siliconflow.cn/v1", "FunAudioLLM/SenseVoiceSmall", null, 0.03f, 300, 15000));

      String yaml = Files.readString(tempYaml);
      assertThat(yaml)
          .contains("protocol: HTTP_TRANSCRIPTION")
          .contains("url: https://api.siliconflow.cn/v1")
          .contains("model: FunAudioLLM/SenseVoiceSmall")
          .contains("api-key: ${PROVIDER_ASR_HTTP_API_KEY:${PROVIDER_OPENAI_AUDIO_API_KEY:}}")
          .contains("vad-energy-threshold: 0.03")
          .contains("vad-min-speech-ms: 300")
          .contains("vad-max-segment-ms: 15000");
      assertThat(voiceProperties.getAsr().getProtocol()).isEqualTo(AsrProtocol.HTTP_TRANSCRIPTION);
      assertThat(voiceProperties.getAsr().getVadEnergyThreshold()).isEqualTo(0.03f);
      assertThat(voiceProperties.getAsr().getVadMinSpeechMs()).isEqualTo(300);
      assertThat(voiceProperties.getAsr().getVadMaxSegmentMs()).isEqualTo(15000);
    }

    @Test
    @DisplayName("切换到 HTTP 协议且未填密钥时沿用当前密钥，不改动环境变量")
    void switchingToHttpWithoutKeyKeepsCurrentKey() throws IOException {
      service.updateAsrConfig(asrRequest(AsrProtocol.HTTP_TRANSCRIPTION, null, null, null, null, null, null));

      assertThat(voiceProperties.getAsr().getApiKey()).isEqualTo(SHARED_KEY);
      assertThat(Files.readString(tempEnv)).isEqualTo("PROVIDER_OPENAI_AUDIO_API_KEY=" + SHARED_KEY + "\n");
    }

    @Test
    @DisplayName("TTS 换密钥时不覆盖 HTTP 协议 ASR 的独立密钥")
    void ttsKeyUpdateSkipsHttpAsr() {
      voiceProperties.getAsr().setProtocol(AsrProtocol.HTTP_TRANSCRIPTION);
      voiceProperties.getAsr().setApiKey(HTTP_KEY);

      service.updateTtsConfig(new TtsConfigRequest(null, null, "sk-tts-new", null, null));

      assertThat(voiceProperties.getAsr().getApiKey()).isEqualTo(HTTP_KEY);
      assertThat(voiceProperties.getTts().getApiKey()).isEqualTo("sk-tts-new");
    }

    @Test
    @DisplayName("从 HTTP 切回 WebSocket 且未填密钥时，恢复与 TTS 共用的密钥")
    void switchingBackRestoresSharedKey() throws IOException {
      voiceProperties.getAsr().setProtocol(AsrProtocol.HTTP_TRANSCRIPTION);
      voiceProperties.getAsr().setApiKey(HTTP_KEY);

      service.updateAsrConfig(asrRequest(AsrProtocol.REALTIME_WS, null, null, null, null, null, null));

      assertThat(voiceProperties.getAsr().getProtocol()).isEqualTo(AsrProtocol.REALTIME_WS);
      assertThat(voiceProperties.getAsr().getApiKey()).isEqualTo(SHARED_KEY);
      assertThat(Files.readString(tempYaml)).contains("api-key: ${PROVIDER_OPENAI_AUDIO_API_KEY}");
    }

    @Test
    @DisplayName("连接测试用探针音频真实调用转写端点")
    void testConnectionCallsTranscribe() {
      voiceProperties.getAsr().setProtocol(AsrProtocol.HTTP_TRANSCRIPTION);
      when(asrService.transcribe(any(byte[].class))).thenReturn("测试");

      ProviderTestResult result = service.testAsrConfig();

      assertThat(result.success()).isTrue();
      assertThat(result.message()).contains("gpt-4o-transcribe");
      verify(asrService).transcribe(any(byte[].class));
    }

    @Test
    @DisplayName("转写端点返回错误时连接测试失败并带上原因")
    void testConnectionReportsFailure() {
      voiceProperties.getAsr().setProtocol(AsrProtocol.HTTP_TRANSCRIPTION);
      when(asrService.transcribe(any(byte[].class)))
          .thenThrow(new IllegalStateException("ASR 转写失败: HTTP 401 [invalid_api_key]"));

      ProviderTestResult result = service.testAsrConfig();

      assertThat(result.success()).isFalse();
      assertThat(result.message())
          .contains("HTTP 401")
          .contains("IllegalStateException");
    }

    @Test
    @DisplayName("缺少密钥时连接测试直接失败，不调用端点")
    void testConnectionWithoutKey() {
      voiceProperties.getAsr().setProtocol(AsrProtocol.HTTP_TRANSCRIPTION);
      voiceProperties.getAsr().setApiKey("");

      ProviderTestResult result = service.testAsrConfig();

      assertThat(result.success()).isFalse();
      assertThat(result.message()).contains("API Key");
      verify(asrService, never()).transcribe(any());
    }
  }
}
