package interview.guide.modules.llmprovider.service;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.RealtimeConfigDTO;
import interview.guide.modules.llmprovider.dto.RealtimeConfigRequest;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.service.AsrProtocolRouter;
import interview.guide.modules.voiceinterview.service.OpenAiRealtimeClient;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("全双工语音配置管理")
class RealtimeConfigServiceTest {

    @Mock
    private LlmProviderProperties properties;
    @Mock
    private LlmProviderRegistry registry;
    @Mock
    private AsrProtocolRouter asrService;
    @Mock
    private TtsProtocolRouter ttsService;
    @Mock
    private OpenAiRealtimeClient realtimeClient;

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
        Files.writeString(tempEnv, "");

        when(properties.getConfigYamlPath()).thenReturn(tempYaml.toString());
        when(properties.getConfigEnvPath()).thenReturn(tempEnv.toString());

        voiceProperties = new VoiceInterviewProperties();
        voiceProperties.getRealtime().setApiKey("sk-abcdefxyz");
        service = new LlmProviderConfigService(
            properties, registry, voiceProperties, asrService, ttsService, realtimeClient);
    }

    @Test
    @DisplayName("读取配置时返回脱敏后的 API Key")
    void masksApiKeyOnRead() {
        RealtimeConfigDTO dto = service.getRealtimeConfig();

        assertThat(dto.isEnabled()).isTrue();
        assertThat(dto.getBaseUrl()).isEqualTo("https://api.openai.com");
        assertThat(dto.getModel()).isEqualTo("gpt-realtime");
        assertThat(dto.getVoice()).isEqualTo("alloy");
        assertThat(dto.getTranscriptionModel()).isEqualTo("gpt-4o-transcribe");
        assertThat(dto.getMaskedApiKey()).isEqualTo("sk-***xyz");
    }

    @Nested
    @DisplayName("更新配置")
    class Update {

        @Test
        @DisplayName("更新字段并写入 YAML，API Key 写 .env 并同步 ASR/TTS")
        void updatesFieldsAndPersists() throws IOException {
            RealtimeConfigRequest request = new RealtimeConfigRequest(
                true,
                "https://api.example.com",
                "gpt-realtime-mini",
                "sk-newkey-123",
                "marin",
                "gpt-4o-mini-transcribe",
                "en",
                "server_vad",
                0.65f,
                800);

            service.updateRealtimeConfig(request);

            VoiceInterviewProperties.RealtimeConfig realtime = voiceProperties.getRealtime();
            assertThat(realtime.getBaseUrl()).isEqualTo("https://api.example.com");
            assertThat(realtime.getModel()).isEqualTo("gpt-realtime-mini");
            assertThat(realtime.getVoice()).isEqualTo("marin");
            assertThat(realtime.getTranscriptionModel()).isEqualTo("gpt-4o-mini-transcribe");
            assertThat(realtime.getLanguage()).isEqualTo("en");
            assertThat(realtime.getTurnDetectionThreshold()).isEqualTo(0.65f);
            assertThat(realtime.getTurnDetectionSilenceDurationMs()).isEqualTo(800);
            assertThat(realtime.getApiKey()).isEqualTo("sk-newkey-123");
            assertThat(voiceProperties.getAsr().getApiKey()).isEqualTo("sk-newkey-123");
            assertThat(voiceProperties.getTts().getApiKey()).isEqualTo("sk-newkey-123");

            String yaml = Files.readString(tempYaml, StandardCharsets.UTF_8);
            assertThat(yaml)
                .contains("realtime:")
                .contains("base-url: https://api.example.com")
                .contains("model: gpt-realtime-mini")
                .contains("api-key: ${PROVIDER_OPENAI_AUDIO_API_KEY}")
                .contains("voice: marin")
                .contains("transcription-model: gpt-4o-mini-transcribe")
                .contains("language: en")
                .contains("turn-detection-threshold: 0.65")
                .contains("turn-detection-silence-duration-ms: 800")
                .doesNotContain("sk-newkey-123");

            String env = Files.readString(tempEnv, StandardCharsets.UTF_8);
            assertThat(env).contains("PROVIDER_OPENAI_AUDIO_API_KEY=sk-newkey-123");

            verify(asrService).reload(voiceProperties);
            verify(ttsService).reload(voiceProperties);
        }

        @Test
        @DisplayName("不传 API Key 时保持原密钥且不重载 ASR/TTS")
        void keepsApiKeyWhenNotProvided() throws IOException {
            RealtimeConfigRequest request = new RealtimeConfigRequest(
                false, null, "gpt-realtime-2", null, null, null, null, null, null, null);

            service.updateRealtimeConfig(request);

            assertThat(voiceProperties.getRealtime().isEnabled()).isFalse();
            assertThat(voiceProperties.getRealtime().getModel()).isEqualTo("gpt-realtime-2");
            assertThat(voiceProperties.getRealtime().getApiKey()).isEqualTo("sk-abcdefxyz");
            assertThat(Files.readString(tempEnv, StandardCharsets.UTF_8)).isEmpty();
            verify(asrService, never()).reload(voiceProperties);
            verify(ttsService, never()).reload(voiceProperties);
        }
    }

    @Test
    @DisplayName("测试连接委托给 OpenAI Realtime 客户端")
    void testConnectionDelegatesToClient() {
        voiceProperties.getRealtime().setModel("gpt-realtime");
        ProviderTestResult expected = ProviderTestResult.builder()
            .success(true).message("连接成功").model("gpt-realtime").build();
        when(realtimeClient.testConnection(voiceProperties.getRealtime())).thenReturn(expected);

        ProviderTestResult result = service.testRealtimeConfig();

        assertThat(result).isSameAs(expected);
    }
}
