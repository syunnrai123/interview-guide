package interview.guide.modules.voiceinterview.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.audio.AudioResponseFormat;
import interview.guide.common.log.ErrorLogSanitizer;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.audio.transcription.AudioTranscriptionPrompt;
import org.springframework.ai.audio.transcription.AudioTranscriptionResponse;
import org.springframework.ai.openai.OpenAiAudioTranscriptionModel;
import org.springframework.ai.openai.OpenAiAudioTranscriptionOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * OpenAI /audio/transcriptions 兼容端点的 ASR 服务（HTTP，非流式）。
 *
 * 适用于只提供整段音频转写、不支持 Realtime WebSocket 的模型（如 SiliconFlow 的
 * FunAudioLLM/SenseVoiceSmall）。端点没有服务端 VAD，因此由 {@link EnergyVadSegmenter}
 * 在本地按能量静音检测切段，每段封装为 WAV 后交给 Spring AI
 * {@link OpenAiAudioTranscriptionModel} 转写，定稿文本通过 onFinal 回调；
 * 协议不提供增量字幕，onPartial 不会被调用。
 *
 * 通过 Spring AI 手工构建模型（与 TTS 一致，不走自动配置）。
 */
@Slf4j
@Service
public class HttpTranscriptionAsrService implements InterviewSpeechRecognizer {

  private static final String TRANSCRIPTION_PATH = "/audio/transcriptions";
  private static final int WAV_HEADER_BYTES = 44;
  private static final int REQUEST_TIMEOUT_SECONDS = 30;
  /** 连接测试探针音频时长 */
  private static final int PROBE_MS = 500;
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  /** 一次整段转写调用（便于测试替换上游） */
  @FunctionalInterface
  interface SegmentTranscriber {
    String transcribe(byte[] wav) throws Exception;
  }

  // Runtime configuration values (loaded from VoiceInterviewProperties)
  private String url;

  private String model;

  private String apiKey;

  private String language;

  private Integer sampleRate;

  private Integer turnDetectionSilenceDurationMs;

  private Float vadEnergyThreshold;

  private Integer vadMinSpeechMs;

  private Integer vadMaxSegmentMs;

  private final Executor executor;
  private final SegmentTranscriber transcriber;
  private volatile OpenAiAudioTranscriptionModel transcriptionModel;

  // 存在两个构造器（包私有版本供测试注入），必须显式标注 Spring 容器使用哪个
  @Autowired
  public HttpTranscriptionAsrService(VoiceInterviewProperties voiceInterviewProperties) {
    this(voiceInterviewProperties, Executors.newVirtualThreadPerTaskExecutor(), null);
  }

  HttpTranscriptionAsrService(VoiceInterviewProperties voiceInterviewProperties,
      Executor executor, SegmentTranscriber transcriber) {
    applyAsrConfig(voiceInterviewProperties);
    this.executor = executor;
    this.transcriber = transcriber != null ? transcriber : this::transcribeWithModel;
  }

  @PostConstruct
  public void init() {
    if (apiKey == null || apiKey.trim().isEmpty()) {
      log.info("HTTP 转写 ASR 尚未配置 API Key");
      return;
    }
    log.info("HttpTranscriptionAsrService initialized with model: {}, baseUrl: {}", model, url);
  }

  @Override
  public void reload(VoiceInterviewProperties voiceInterviewProperties) {
    applyAsrConfig(voiceInterviewProperties);
    log.info("HttpTranscriptionAsrService reloaded: model={}, baseUrl={}", model, url);
  }

  private void applyAsrConfig(VoiceInterviewProperties voiceInterviewProperties) {
    VoiceInterviewProperties.AsrConfig asr = voiceInterviewProperties.getAsr();
    this.url = normalizeBaseUrl(asr.getUrl());
    this.model = asr.getModel();
    this.apiKey = asr.getApiKey();
    this.language = asr.getLanguage();
    this.sampleRate = asr.getSampleRate();
    this.turnDetectionSilenceDurationMs = asr.getTurnDetectionSilenceDurationMs();
    this.vadEnergyThreshold = asr.getVadEnergyThreshold();
    this.vadMinSpeechMs = asr.getVadMinSpeechMs();
    this.vadMaxSegmentMs = asr.getVadMaxSegmentMs();
    rebuildModel();
  }

  private void rebuildModel() {
    // Spring AI options 要求必须提供凭据；未配置 Key 时不构建客户端，
    // startTranscription 的缺 Key 检查会直接通过 onError 上报
    if (apiKey == null || apiKey.isBlank() || url == null || url.isBlank()) {
      this.transcriptionModel = null;
      return;
    }
    OpenAiAudioTranscriptionOptions.Builder builder = OpenAiAudioTranscriptionOptions.builder()
        .baseUrl(url)
        .apiKey(apiKey)
        .model(model)
        // 显式锁定 text：按 JSON 解析时 SDK 会把附带 language/usage 等额外字段的兼容端点响应
        // 误判为 verbose 变体并因缺少 duration 抛错；text 格式下 SDK 原样返回响应体，
        // 由 extractTranscriptText 兼容纯文本与 JSON 两种返回
        .responseFormat(AudioResponseFormat.TEXT)
        .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS));
    // 部分模型（如 SenseVoiceSmall）自动识别语言，留空即不传该参数
    if (language != null && !language.isBlank()) {
      builder.language(language);
    }
    this.transcriptionModel = OpenAiAudioTranscriptionModel.builder()
        .options(builder.build())
        .build();
  }

  /**
   * Active ASR sessions map.
   * Key: session ID; Value: HttpAsrSession holding the segmenter and callbacks
   */
  private final Map<String, HttpAsrSession> sessions = new ConcurrentHashMap<>();

  /** 防止同一 interview sessionId 上并发 stop/start */
  private final ConcurrentHashMap<String, Object> sessionLocks = new ConcurrentHashMap<>();

  private Object lockForSession(String sessionId) {
    return sessionLocks.computeIfAbsent(sessionId, k -> new Object());
  }

  @Override
  public void startTranscription(String sessionId, Consumer<String> onFinal, Consumer<String> onPartial,
      Runnable onReady, Consumer<Throwable> onError) {
    synchronized (lockForSession(sessionId)) {
      startTranscriptionLocked(sessionId, onFinal, onPartial, onReady, onError);
    }
  }

  @Override
  public void restartTranscription(String sessionId, Consumer<String> onFinal, Consumer<String> onPartial,
      Runnable onReady, Consumer<Throwable> onError) {
    synchronized (lockForSession(sessionId)) {
      log.info("[Session: {}] Restarting HTTP transcription ASR (stop + start)", sessionId);
      stopTranscription(sessionId);
      if (reportMissingKey(onError)) return;
      startTranscriptionLocked(sessionId, onFinal, onPartial, onReady, onError);
    }
  }

  private boolean reportMissingKey(Consumer<Throwable> onError) {
    if (apiKey != null && !apiKey.isBlank()) return false;
    onError.accept(new MissingApiKeyException());
    return true;
  }

  private void startTranscriptionLocked(String sessionId, Consumer<String> onFinal,
      Consumer<String> onPartial, Runnable onReady, Consumer<Throwable> onError) {
    if (reportMissingKey(onError)) {
      return;
    }
    if (sessions.containsKey(sessionId)) {
      throw new IllegalStateException("Session already exists: " + sessionId);
    }

    HttpAsrSession session = new HttpAsrSession(sessionId, createSegmenter(), onFinal, onReady, onError);
    sessions.put(sessionId, session);
    // 没有连接握手，注册后即可接收音频；onReady 异步触发，让欢迎消息先于就绪状态下发
    executor.execute(() -> {
      if (sessions.get(sessionId) == session && session.markReady()) {
        session.onReady.run();
      }
    });
  }

  private EnergyVadSegmenter createSegmenter() {
    return new EnergyVadSegmenter(sampleRate, vadEnergyThreshold, turnDetectionSilenceDurationMs,
        vadMinSpeechMs, vadMaxSegmentMs);
  }

  /**
   * Send audio data to the segmenter; completed speech segments are transcribed asynchronously.
   *
   * @throws IllegalStateException if session does not exist
   */
  @Override
  public void sendAudio(String sessionId, byte[] audioData) {
    HttpAsrSession session = sessions.get(sessionId);
    if (session == null) {
      throw new IllegalStateException("No active session found: " + sessionId);
    }

    List<byte[]> segments;
    synchronized (session) {
      if (session.closed) {
        throw new IllegalStateException("No active session found: " + sessionId);
      }
      segments = session.vad.accept(audioData);
    }
    segments.forEach(pcm -> submit(session, pcm));
  }

  private void submit(HttpAsrSession session, byte[] pcm) {
    byte[] wav = pcm16ToWav(pcm, sampleRate);
    synchronized (session) {
      if (session.closed) {
        return;
      }
      // 链式提交保证各段按说话顺序转写并回调；HTTP 调用不阻塞 WebSocket 接收线程
      session.chain = session.chain.thenRunAsync(() -> transcribeSegment(session, wav), executor);
    }
  }

  private void transcribeSegment(HttpAsrSession session, byte[] wav) {
    try {
      String text = transcriber.transcribe(wav);
      if (session.closed) {
        return;
      }
      log.debug("[Session: {}] HTTP transcription completed - textLength: {}",
          session.sessionId, text.length());
      if (!text.isBlank()) {
        session.onFinal.accept(text.trim());
      }
    } catch (Exception e) {
      log.error("[Session: {}] HTTP transcription failed", session.sessionId,
          ErrorLogSanitizer.summarize(e), ErrorLogSanitizer.forLogging(e));
      if (session.closed) {
        return;
      }
      session.onError.accept(new IllegalStateException("ASR 转写失败: " + describeFailure(e), e));
    }
  }

  @Override
  public void stopTranscription(String sessionId) {
    synchronized (lockForSession(sessionId)) {
      HttpAsrSession session = sessions.remove(sessionId);
      // Clean up the session lock to prevent memory leak
      sessionLocks.remove(sessionId);
      if (session == null) {
        log.warn("[Session: {}] Attempted to stop non-existent session", sessionId);
        return;
      }
      synchronized (session) {
        // 进行中的语音段丢弃：上层会话已关闭，结果无人接收
        session.closed = true;
      }
      log.info("[Session: {}] Transcription session stopped", sessionId);
    }
  }

  @Override
  public boolean isReady(String sessionId) {
    HttpAsrSession session = sessions.get(sessionId);
    return session != null && session.ready;
  }

  /**
   * 对一段 WAV 音频执行同步转写（供连接测试使用）。
   */
  public String transcribe(byte[] wav) {
    try {
      return transcriber.transcribe(wav);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("ASR 转写失败: " + describeFailure(e), e);
    }
  }

  /**
   * 提取可安全下发的失败原因：上游 HTTP 错误只保留状态码与结构化错误码
   * （与 Realtime 协议保留 type/code 的做法一致），其余仅输出异常类名，不回显 message。
   */
  public static String describeFailure(Throwable e) {
    Throwable current = e;
    while (current != null) {
      if (current instanceof OpenAIServiceException serviceException) {
        return "HTTP " + serviceException.statusCode() + errorLabel(serviceException);
      }
      current = current.getCause() == current ? null : current.getCause();
    }
    return ErrorLogSanitizer.summarize(e);
  }

  /** 第三方兼容服务的错误体常缺少 type 或 code，SDK 访问缺失字段会直接抛异常，因此逐个字段容错。 */
  private static String errorLabel(OpenAIServiceException exception) {
    String label = Stream.of(optionalField(exception::type), optionalField(exception::code))
        .flatMap(Optional::stream)
        .filter(value -> !value.isBlank())
        .collect(Collectors.joining("/"));
    return label.isEmpty() ? "" : " [" + label + "]";
  }

  private static Optional<String> optionalField(Supplier<Optional<String>> accessor) {
    try {
      return accessor.get();
    } catch (OpenAIInvalidDataException e) {
      return Optional.empty();
    }
  }

  private String transcribeWithModel(byte[] wav) {
    OpenAiAudioTranscriptionModel client = transcriptionModel;
    if (client == null) {
      throw new IllegalStateException("HTTP 转写服务未配置 API Key 或 URL");
    }
    AudioTranscriptionResponse response = client.call(
        new AudioTranscriptionPrompt(wavResource(wav), client.getOptions()));
    return extractTranscriptText(response.getResult().getOutput());
  }

  /**
   * 从转写模型返回的原始文本中取出转写结果。
   * 以 text 格式请求时，OpenAI 官方返回纯文本，而部分兼容端点（如 SiliconFlow）仍返回
   * {@code {"text": "...", ...}} JSON，此时提取其中的 text 字段；解析失败则按纯文本处理。
   */
  static String extractTranscriptText(String raw) {
    if (raw == null) {
      return "";
    }
    String trimmed = raw.trim();
    if (!trimmed.startsWith("{")) {
      return raw;
    }
    try {
      JsonNode text = OBJECT_MAPPER.readTree(trimmed).get("text");
      if (text != null && text.isTextual()) {
        return text.asText();
      }
    } catch (JsonProcessingException e) {
      log.debug("Transcription output starts with '{{' but is not JSON, treating as plain text");
    }
    return raw;
  }

  private static ByteArrayResource wavResource(byte[] wav) {
    return new ByteArrayResource(wav) {
      @Override
      public String getFilename() {
        return "segment.wav";
      }
    };
  }

  @PreDestroy
  public void destroy() {
    log.info("Destroying HttpTranscriptionAsrService with {} active sessions", sessions.size());
    sessions.keySet().forEach(this::stopTranscription);
    if (executor instanceof ExecutorService executorService) {
      executorService.shutdown();
    }
    log.info("HttpTranscriptionAsrService destroyed successfully");
  }

  /**
   * 允许直接填写完整的 /audio/transcriptions 地址，统一规整为 Spring AI 需要的 Base URL。
   */
  static String normalizeBaseUrl(String url) {
    if (url == null) {
      return null;
    }
    String trimmed = url.trim();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    if (trimmed.endsWith(TRANSCRIPTION_PATH)) {
      trimmed = trimmed.substring(0, trimmed.length() - TRANSCRIPTION_PATH.length());
    }
    return trimmed;
  }

  /**
   * 连接测试用探针：一段低幅 440Hz 正弦波 WAV，避免纯静音被部分端点拒绝。
   */
  public static byte[] buildProbeWav(int sampleRate) {
    int samples = Math.max(1, sampleRate) * PROBE_MS / 1000;
    byte[] pcm = new byte[samples * 2];
    for (int i = 0; i < samples; i++) {
      short value = (short) (Math.sin(2 * Math.PI * 440 * i / sampleRate) * 32767 * 0.05);
      pcm[2 * i] = (byte) (value & 0xFF);
      pcm[2 * i + 1] = (byte) ((value >> 8) & 0xFF);
    }
    return pcm16ToWav(pcm, sampleRate);
  }

  /**
   * PCM16 小端单声道封装为 WAV（44 字节头），供只接受音频文件的转写端点使用。
   */
  static byte[] pcm16ToWav(byte[] pcm, int sampleRate) {
    int dataSize = pcm.length;
    byte[] wav = new byte[WAV_HEADER_BYTES + dataSize];
    int pos = 0;
    wav[pos++] = 'R'; wav[pos++] = 'I'; wav[pos++] = 'F'; wav[pos++] = 'F';
    writeIntLE(wav, pos, 36 + dataSize); pos += 4;
    wav[pos++] = 'W'; wav[pos++] = 'A'; wav[pos++] = 'V'; wav[pos++] = 'E';
    wav[pos++] = 'f'; wav[pos++] = 'm'; wav[pos++] = 't'; wav[pos++] = ' ';
    writeIntLE(wav, pos, 16); pos += 4;
    writeShortLE(wav, pos, (short) 1); pos += 2;
    writeShortLE(wav, pos, (short) 1); pos += 2;
    writeIntLE(wav, pos, sampleRate); pos += 4;
    writeIntLE(wav, pos, sampleRate * 2); pos += 4;
    writeShortLE(wav, pos, (short) 2); pos += 2;
    writeShortLE(wav, pos, (short) 16); pos += 2;
    wav[pos++] = 'd'; wav[pos++] = 'a'; wav[pos++] = 't'; wav[pos++] = 'a';
    writeIntLE(wav, pos, dataSize); pos += 4;
    System.arraycopy(pcm, 0, wav, WAV_HEADER_BYTES, dataSize);
    return wav;
  }

  private static void writeIntLE(byte[] buf, int pos, int value) {
    buf[pos] = (byte) (value & 0xFF);
    buf[pos + 1] = (byte) ((value >> 8) & 0xFF);
    buf[pos + 2] = (byte) ((value >> 16) & 0xFF);
    buf[pos + 3] = (byte) ((value >> 24) & 0xFF);
  }

  private static void writeShortLE(byte[] buf, int pos, short value) {
    buf[pos] = (byte) (value & 0xFF);
    buf[pos + 1] = (byte) ((value >> 8) & 0xFF);
  }

  /**
   * Internal class to hold session data.
   */
  private static final class HttpAsrSession {
    private final String sessionId;
    private final EnergyVadSegmenter vad;
    private final Consumer<String> onFinal;
    private final Runnable onReady;
    private final Consumer<Throwable> onError;
    private CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
    private final AtomicBoolean readySignaled = new AtomicBoolean(false);
    private volatile boolean ready;
    private boolean closed;

    HttpAsrSession(String sessionId, EnergyVadSegmenter vad, Consumer<String> onFinal,
        Runnable onReady, Consumer<Throwable> onError) {
      this.sessionId = sessionId;
      this.vad = vad;
      this.onFinal = onFinal;
      this.onReady = onReady;
      this.onError = onError;
    }

    /**
     * @return true 表示应触发 onReady（首次就绪且上层提供了回调）
     */
    boolean markReady() {
      ready = true;
      return onReady != null && readySignaled.compareAndSet(false, true);
    }
  }
}
