package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.openai.OpenAiAudioSpeechModel;
import org.springframework.ai.openai.OpenAiAudioSpeechOptions;
import org.springframework.ai.audio.tts.TextToSpeechPrompt;
import org.springframework.ai.audio.tts.TextToSpeechResponse;
import org.springframework.stereotype.Service;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;

/**
 * OpenAI /v1/audio/speech 兼容端点的 TTS 服务。
 *
 * 通过 Spring AI {@link OpenAiAudioSpeechModel} 手工构建（与 ChatModel 一致，
 * 不走自动配置），PCM 输出为 24 kHz、16 位、小端单声道，满足语音面试播放器要求。
 *
 * 失败时返回空数组（不抛异常），由上层按句跳过，与原实现行为一致。
 */
@Slf4j
@Service
public class OpenAiTtsService implements InterviewSpeechSynthesizer {

    /** 连接测试使用的固定探针文本 */
    static final String PROBE_TEXT = "你好";

    // Runtime configuration values (loaded from VoiceInterviewProperties; setters kept for tests)
    private String baseUrl;

    private String model;

    private String apiKey;

    private String voice;

    private float speed;

    private int connectTimeoutSeconds;

    private volatile OpenAiAudioSpeechModel speechModel;

    public OpenAiTtsService(VoiceInterviewProperties voiceInterviewProperties) {
        applyTtsConfig(voiceInterviewProperties);
    }

    public void reload(VoiceInterviewProperties voiceInterviewProperties) {
        applyTtsConfig(voiceInterviewProperties);
        log.info("OpenAiTtsService reloaded: model={}, voice={}", model, voice);
    }

    private void applyTtsConfig(VoiceInterviewProperties voiceInterviewProperties) {
        VoiceInterviewProperties.OpenAiTtsConfig tts = voiceInterviewProperties.getTts();
        this.baseUrl = tts.getBaseUrl();
        this.model = tts.getModel();
        this.apiKey = tts.getApiKey();
        this.voice = tts.getVoice();
        this.speed = tts.getSpeed();
        this.connectTimeoutSeconds = Math.max(1, voiceInterviewProperties.getTtsConnectTimeoutSeconds());
        rebuildModel();
    }

    private void rebuildModel() {
        // Spring AI options 要求必须提供凭据；未配置 Key 时不构建客户端，
        // synthesize 的缺 Key 检查会直接返回空数组
        if (apiKey == null || apiKey.isBlank()) {
            this.speechModel = null;
            return;
        }
        this.speechModel = OpenAiAudioSpeechModel.builder()
            .options(buildOptions())
            .httpClientBuilderCustomizer(timeoutCustomizer())
            .build();
    }

    private OpenAiAudioSpeechOptions buildOptions() {
        OpenAiAudioSpeechOptions.Builder builder = OpenAiAudioSpeechOptions.builder()
            .model(model)
            .voice(voice)
            // 播放器要求 24 kHz、16 位、小端单声道 PCM；OpenAI PCM 格式即此规格
            .responseFormat(OpenAiAudioSpeechOptions.AudioResponseFormat.PCM.getValue())
            .speed((double) speed);
        if (baseUrl != null && !baseUrl.isBlank()) {
            builder.baseUrl(baseUrl);
        }
        if (apiKey != null && !apiKey.isBlank()) {
            builder.apiKey(apiKey);
        }
        return builder.build();
    }

    private OpenAiHttpClientBuilderCustomizer timeoutCustomizer() {
        return builder -> builder.timeout(Duration.ofSeconds(connectTimeoutSeconds));
    }

    /**
     * Initialize the TTS service.
     * This method is automatically called by Spring after the service is constructed
     * and all configuration values have been loaded from VoiceInterviewProperties.
     */
    @PostConstruct
    public void init() {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            log.info("OpenAI 兼容 TTS 尚未配置 API Key");
            return;
        }
        log.info("OpenAiTtsService initialized with model: {}, voice: {}", model, voice);
    }

    /**
     * Synthesize text to speech audio.
     *
     * @param text Text to synthesize (null, empty, or whitespace-only text returns empty array)
     * @return PCM audio data, or empty array if synthesis fails
     */
    @Override
    public byte[] synthesize(String text) {
        if (apiKey == null || apiKey.isBlank() || speechModel == null) {
            log.warn("语音合成缺少 OpenAI 兼容 TTS API Key");
            return new byte[0];
        }
        if (text == null || text.trim().isEmpty()) {
            log.debug("Empty or null text provided, returning empty audio array");
            return new byte[0];
        }

        try {
            TextToSpeechResponse response = speechModel.call(
                new TextToSpeechPrompt(text, buildOptions()));
            byte[] audioData = response.getResult().getOutput();
            log.debug("TTS synthesis completed - {} bytes of audio data",
                audioData == null ? 0 : audioData.length);
            return audioData == null ? new byte[0] : audioData;
        } catch (Exception e) {
            log.error("Failed to synthesize text ({} characters)", text.length(), e);
            return new byte[0];
        }
    }

    /**
     * 用一句固定的探针文本真实调用合成端点，可同时验证 Base URL、密钥与模型。
     */
    @Override
    public ProviderTestResult testConnection() {
        if (apiKey == null || apiKey.isBlank() || speechModel == null) {
            return ProviderTestResult.builder()
                .success(false)
                .message("尚未配置 TTS API Key")
                .model(model)
                .build();
        }
        try {
            byte[] audioData = speechModel.call(new TextToSpeechPrompt(PROBE_TEXT, buildOptions()))
                .getResult().getOutput();
            if (audioData == null || audioData.length == 0) {
                return ProviderTestResult.builder()
                    .success(false)
                    .message("TTS 服务未返回音频")
                    .model(model)
                    .build();
            }
            return ProviderTestResult.builder()
                .success(true)
                .message("TTS 合成成功: " + model + " / " + voice)
                .model(model)
                .build();
        } catch (Exception e) {
            // 探针文本固定且由管理员主动触发，与 ASR 连接测试一致，附带脱敏后的上游错误
            return ProviderTestResult.builder()
                .success(false)
                .message("TTS 合成失败: " + HttpTranscriptionAsrService.describeFailure(e)
                    + " - " + abbreviate(e.getMessage()))
                .model(model)
                .build();
        }
    }

    private static String abbreviate(String message) {
        if (message == null) {
            return "";
        }
        return message.length() <= 120 ? message : message.substring(0, 120) + "...";
    }

    /**
     * Destroy the service and cleanup resources.
     * The underlying HTTP client is stateless; each call opens its own connection.
     */
    @PreDestroy
    public void destroy() {
        log.info("OpenAiTtsService destroyed successfully");
    }

    // Setter methods for configuration (used by tests)

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public void setVoice(String voice) {
        this.voice = voice;
    }

    public void setSpeed(float speed) {
        this.speed = speed;
    }
}
