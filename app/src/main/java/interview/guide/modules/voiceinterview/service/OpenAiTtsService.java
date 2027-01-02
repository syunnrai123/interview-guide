package interview.guide.modules.voiceinterview.service;

import com.openai.errors.BadRequestException;
import com.openai.errors.UnprocessableEntityException;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * OpenAI /v1/audio/speech 兼容端点的 TTS 服务。
 *
 * 通过 Spring AI {@link OpenAiAudioSpeechModel} 手工构建（与 ChatModel 一致，
 * 不走自动配置），PCM 输出为 24 kHz、16 位、小端单声道，满足语音面试播放器要求。
 * 合成走流式接口，音频产生过程中就逐段回调；端点不支持 stream_format 时回退整段调用。
 *
 * 失败时返回空结果（不抛异常），由上层按句跳过，与原实现行为一致。
 */
@Slf4j
@Service
public class OpenAiTtsService implements InterviewSpeechSynthesizer {

    /** 连接测试使用的固定探针文本 */
    static final String PROBE_TEXT = "你好";

    /** 整次请求上限相对单句合成超时的放大倍数，流式输出时整次时长随句子长度增长 */
    private static final int REQUEST_TIMEOUT_FACTOR = 4;

    /** 挂起或出错的上游最多重试一次，避免 SDK 默认的三次重试把一句拖到分钟级 */
    private static final int MAX_RETRIES = 1;

    // Runtime configuration values (loaded from VoiceInterviewProperties; setters kept for tests)
    private String baseUrl;

    private String model;

    private String apiKey;

    private String voice;

    private float speed;

    private int connectTimeoutSeconds;

    private int requestTimeoutSeconds;

    private volatile OpenAiAudioSpeechModel speechModel;

    /** 兼容端点拒绝流式参数后置为 false，之后直接整段调用，避免每句都白付一次失败请求 */
    private volatile boolean streamingSupported = true;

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
        this.requestTimeoutSeconds = Math.max(1, voiceInterviewProperties.getTtsTimeoutSeconds());
        rebuildModel();
    }

    private void rebuildModel() {
        // Spring AI options 要求必须提供凭据；未配置 Key 时不构建客户端，
        // synthesize 的缺 Key 检查会直接返回空结果
        if (apiKey == null || apiKey.isBlank()) {
            this.speechModel = null;
            return;
        }
        this.streamingSupported = true;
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
            .speed((double) speed)
            // Spring AI 把 options.timeout 作为每次请求的整次上限（会覆盖 HTTP 客户端级超时）；
            // 流式输出时整次时长随句子长度增长，取单句超时的数倍，卡死由读空闲超时兜底
            .timeout(Duration.ofSeconds((long) requestTimeoutSeconds * REQUEST_TIMEOUT_FACTOR))
            .maxRetries(MAX_RETRIES);
        if (baseUrl != null && !baseUrl.isBlank()) {
            builder.baseUrl(baseUrl);
        }
        if (apiKey != null && !apiKey.isBlank()) {
            builder.apiKey(apiKey);
        }
        return builder.build();
    }

    /**
     * 连接超时与读空闲超时通过拦截器作用到每次调用。Spring AI 执行每个请求时都会用请求级
     * Timeout 重新设置客户端的 connect/read/write/callTimeout，所以客户端级的 timeout(...) 对 TTS 不生效；
     * 拦截器随客户端保留，{@code chain.withReadTimeout} 直接作用于本次调用的链，不受该覆盖影响。
     */
    private OpenAiHttpClientBuilderCustomizer timeoutCustomizer() {
        int connectSeconds = connectTimeoutSeconds;
        int readSeconds = requestTimeoutSeconds;
        return builder -> builder.interceptor(chain -> chain
            .withConnectTimeout(connectSeconds, TimeUnit.SECONDS)
            .withReadTimeout(readSeconds, TimeUnit.SECONDS)
            .proceed(chain.request()));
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
     * Synthesize text to speech audio, emitting PCM pieces as they arrive.
     *
     * @param text    Text to synthesize (null, empty, or whitespace-only text returns false)
     * @param onAudio receives 24 kHz 16-bit little-endian mono PCM pieces in order
     * @return whether the whole sentence was synthesized; false means failure, possibly after partial audio
     */
    @Override
    public boolean synthesizeStream(String text, Consumer<byte[]> onAudio) {
        if (apiKey == null || apiKey.isBlank() || speechModel == null) {
            log.warn("语音合成缺少 OpenAI 兼容 TTS API Key");
            return false;
        }
        if (text == null || text.trim().isEmpty()) {
            log.debug("Empty or null text provided, skipping synthesis");
            return false;
        }
        try {
            if (streamingSupported) {
                StreamOutcome outcome = streamOnce(text, onAudio);
                if (outcome != StreamOutcome.FALLBACK) {
                    return outcome == StreamOutcome.COMPLETE;
                }
            }
            return synthesizeInOneCall(text, onAudio);
        } catch (Exception e) {
            log.error("Failed to synthesize text ({} characters)", text.length(), e);
            return false;
        }
    }

    private enum StreamOutcome { COMPLETE, FAILED, FALLBACK }

    /** 流式调用一次；端点拒绝流式参数且尚未产出音频时返回 FALLBACK，由调用方改走整段调用。 */
    private StreamOutcome streamOnce(String text, Consumer<byte[]> onAudio) {
        AtomicBoolean received = new AtomicBoolean();
        try {
            speechModel.stream(new TextToSpeechPrompt(text, buildOptions()))
                .doOnNext(response -> emitAudio(response, onAudio, received))
                .blockLast();
            return received.get() ? StreamOutcome.COMPLETE : StreamOutcome.FAILED;
        } catch (Exception e) {
            // 已产出部分音频后不能再回退整段调用，否则同一句会重复播放
            if (received.get() || !isStreamingUnsupported(e)) {
                return StreamOutcome.FAILED;
            }
            streamingSupported = false;
            log.warn("TTS 端点不支持流式合成，改为整段调用: {}", HttpTranscriptionAsrService.describeFailure(e));
            return StreamOutcome.FALLBACK;
        }
    }

    /** 整段调用：收到完整响应后一次性回调。 */
    private boolean synthesizeInOneCall(String text, Consumer<byte[]> onAudio) {
        TextToSpeechResponse response = speechModel.call(new TextToSpeechPrompt(text, buildOptions()));
        AtomicBoolean received = new AtomicBoolean();
        emitAudio(response, onAudio, received);
        return received.get();
    }

    private static void emitAudio(TextToSpeechResponse response, Consumer<byte[]> onAudio, AtomicBoolean received) {
        byte[] audioData = response.getResult().getOutput();
        if (audioData != null && audioData.length > 0) {
            received.set(true);
            onAudio.accept(audioData);
        }
    }

    /** 只有明确拒绝请求参数的 4xx 才判定为不支持流式；限流、服务端错误与网络问题不改变策略 */
    private static boolean isStreamingUnsupported(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof BadRequestException || cause instanceof UnprocessableEntityException) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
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
     * HTTP 客户端随 speechModel 复用，连接由 OkHttp 连接池管理，这里无需额外清理。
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
