package interview.guide.modules.voiceinterview.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.dto.EdgeVoiceDTO;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 微软 Edge 在线语音合成（{@code EDGE_TTS} 协议）。
 *
 * 与 rany2/edge-tts 使用同一上游：免 API Key，每次合成经 WebSocket 直连并请求 MP3，
 * 音频帧一到就增量解码为播放器要求的 24 kHz 16 位单声道 PCM；握手 403 时按服务端时间校正
 * Sec-MS-GEC 后重试一次。失败时返回空结果（不抛异常），由上层按句跳过，与 {@link OpenAiTtsService} 一致。
 */
@Slf4j
@Service
public class EdgeTtsService implements InterviewSpeechSynthesizer {

  /** 切换到 EDGE 协议但未选音色（voice 仍是 OpenAI 音色名）时的默认中文音色 */
  static final String DEFAULT_VOICE = "zh-CN-XiaoxiaoNeural";
  static final String PROBE_TEXT = "你好";
  /** 解码只处理已经到达的字节，正常情况下毫秒级结束；这只是异常路径下防止线程遗留的上限 */
  private static final long DECODER_JOIN_TIMEOUT_MILLIS = 5_000;
  private static final long VOICE_CACHE_MILLIS = TimeUnit.HOURS.toMillis(1);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int HTTP_FORBIDDEN = 403;

  private final EdgeTtsDrm drm;
  private final OkHttpClient httpClient;
  private final String webSocketUrl;
  private final String voiceListUrl;

  private volatile String configuredVoice;
  private volatile float speed;
  private volatile int requestTimeoutSeconds;
  // 音色列表变化很少，缓存一份避免每次打开下拉都请求上游
  private volatile List<EdgeVoiceDTO> cachedVoices;
  private volatile long voicesCachedAtMillis;

  // 存在两个构造器（包私有版本供测试注入），必须显式标注 Spring 容器使用哪个
  @Autowired
  public EdgeTtsService(VoiceInterviewProperties voiceInterviewProperties, EdgeTtsDrm drm) {
    this(voiceInterviewProperties, drm, defaultHttpClient(voiceInterviewProperties),
        EdgeTtsProtocol.WSS_URL, EdgeTtsProtocol.VOICE_LIST_URL);
  }

  EdgeTtsService(VoiceInterviewProperties voiceInterviewProperties, EdgeTtsDrm drm,
      OkHttpClient httpClient, String webSocketUrl, String voiceListUrl) {
    this.drm = drm;
    this.httpClient = httpClient;
    this.webSocketUrl = webSocketUrl;
    this.voiceListUrl = voiceListUrl;
    applyConfig(voiceInterviewProperties);
  }

  private static OkHttpClient defaultHttpClient(VoiceInterviewProperties properties) {
    int connectTimeout = Math.max(1, properties.getTtsConnectTimeoutSeconds());
    return new OkHttpClient.Builder()
        .connectTimeout(connectTimeout, TimeUnit.SECONDS)
        // 留出余量，让应用层的合成超时先触发并给出准确的错误
        .readTimeout(Math.max(connectTimeout, properties.getTtsTimeoutSeconds()) + 5, TimeUnit.SECONDS)
        .build();
  }

  public void reload(VoiceInterviewProperties voiceInterviewProperties) {
    applyConfig(voiceInterviewProperties);
    log.info("EdgeTtsService reloaded: voice={}, speed={}", configuredVoice, speed);
  }

  private void applyConfig(VoiceInterviewProperties properties) {
    VoiceInterviewProperties.OpenAiTtsConfig tts = properties.getTts();
    this.configuredVoice = tts.getVoice();
    this.speed = tts.getSpeed();
    this.requestTimeoutSeconds = Math.max(1, properties.getTtsTimeoutSeconds());
  }

  /** 音色允许短名或完整名；仍是 OpenAI 音色（如 alloy）时回退到默认中文音色。 */
  static String resolveVoice(String configured) {
    String voice = configured == null ? "" : configured.trim();
    if (voice.isEmpty()) {
      return DEFAULT_VOICE;
    }
    boolean fullName = voice.startsWith("Microsoft Server Speech Text to Speech Voice (");
    boolean shortName = !EdgeTtsProtocol.normalizeVoice(voice).equals(voice);
    return fullName || shortName ? voice : DEFAULT_VOICE;
  }

  @Override
  public boolean synthesizeStream(String text, Consumer<byte[]> onAudio) {
    if (text == null || text.isBlank()) {
      return false;
    }
    try {
      synthesizeOrThrow(text, onAudio);
      return true;
    } catch (Exception e) {
      // 异常消息均由本类或客户端构造，不含用户文本
      log.error("Edge TTS 合成失败（{} 字）", text.length(), e);
      return false;
    }
  }

  byte[] synthesizeOrThrow(String text) throws Exception {
    ByteArrayOutputStream pcm = new ByteArrayOutputStream();
    synthesizeOrThrow(text, pcm::writeBytes);
    return pcm.toByteArray();
  }

  void synthesizeOrThrow(String text, Consumer<byte[]> onAudio) throws Exception {
    String escaped = EdgeTtsProtocol.escapeXml(EdgeTtsProtocol.removeIncompatibleCharacters(text));
    String voice = EdgeTtsProtocol.normalizeVoice(resolveVoice(configuredVoice));
    String rate = EdgeTtsProtocol.toRate(speed);
    for (String chunk : EdgeTtsProtocol.splitTextByByteLength(escaped, EdgeTtsProtocol.MAX_REQUEST_BYTES)) {
      synthesizeChunk(voice, rate, chunk, onAudio);
    }
  }

  private void synthesizeChunk(String voice, String rate, String escapedChunk, Consumer<byte[]> onAudio)
      throws Exception {
    AtomicBoolean emitted = new AtomicBoolean();
    Consumer<byte[]> tracked = pcm -> {
      emitted.set(true);
      onAudio.accept(pcm);
    };
    boolean drmRetried = false;
    while (true) {
      try {
        synthesizeChunkOnce(voice, rate, escapedChunk, tracked);
        return;
      } catch (EdgeTtsProtocol.ForbiddenException e) {
        // 403 只出现在握手阶段；若已经产出音频就不能重试，否则同一段会重复
        if (drmRetried || emitted.get()) {
          throw e;
        }
        drm.handleForbidden(e.serverDate());
        drmRetried = true;
      }
    }
  }

  /**
   * 单段合成：音频帧一到就投喂给解码线程，解码出的 PCM 实时回调。
   * 解码线程阻塞读取投喂的字节流，所以分片切在帧中间也能正确衔接。
   */
  private void synthesizeChunkOnce(String voice, String rate, String escapedChunk, Consumer<byte[]> onAudio)
      throws Exception {
    EdgeTtsProtocol.ChunkInputStream mp3 = new EdgeTtsProtocol.ChunkInputStream();
    AtomicReference<Throwable> decodeFailure = new AtomicReference<>();
    Thread decoder = Thread.ofVirtual().name("edge-tts-mp3-decoder").start(() -> {
      try {
        EdgeTtsProtocol.decodeMp3StreamToPcm16(mp3, onAudio);
      } catch (Throwable t) {
        decodeFailure.set(t);
      }
    });
    try {
      requestAudio(voice, rate, escapedChunk, mp3::feed);
    } catch (Exception e) {
      mp3.fail(new IOException("Edge TTS 音频流中断", e));
      awaitDecoder(decoder);
      throw e;
    }
    if (mp3.totalBytes() == 0) {
      mp3.endOfInput();
      awaitDecoder(decoder);
      throw new IllegalStateException("Edge TTS 未返回音频，音色 " + voice + " 可能不可用");
    }
    mp3.endOfInput();
    awaitDecoder(decoder);
    Throwable failure = decodeFailure.get();
    if (failure instanceof Exception exception) {
      throw exception;
    }
    if (failure != null) {
      throw new IllegalStateException("Edge TTS MP3 解码失败", failure);
    }
  }

  /** 等待解码线程退出；它只处理已投递的字节，超时说明解码卡住，中断后不再等待。 */
  private static void awaitDecoder(Thread decoder) throws InterruptedException {
    decoder.join(DECODER_JOIN_TIMEOUT_MILLIS);
    if (decoder.isAlive()) {
      decoder.interrupt();
      log.warn("Edge TTS MP3 解码线程未在 {} ms 内结束，已中断", DECODER_JOIN_TIMEOUT_MILLIS);
    }
  }

  private void requestAudio(String voice, String rate, String escapedChunk, Consumer<byte[]> onAudio)
      throws Exception {
    String url = webSocketUrl
        + "&ConnectionId=" + EdgeTtsProtocol.connectId()
        + "&Sec-MS-GEC=" + drm.generateSecMsGec()
        + "&Sec-MS-GEC-Version=" + EdgeTtsProtocol.SEC_MS_GEC_VERSION;
    Request.Builder builder = new Request.Builder().url(url);
    EdgeTtsProtocol.webSocketHeaders(drm.generateMuid()).forEach(builder::header);

    String timestamp = EdgeTtsProtocol.dateToString(Instant.now());
    String speechConfig = EdgeTtsProtocol.speechConfigMessage(timestamp);
    String ssml = EdgeTtsProtocol.ssmlMessage(EdgeTtsProtocol.connectId(), timestamp,
        EdgeTtsProtocol.mkSsml(voice, rate, escapedChunk));

    CompletableFuture<Void> future = new CompletableFuture<>();
    WebSocket webSocket = httpClient.newWebSocket(builder.build(),
        new AudioStreamListener(future, speechConfig, ssml, onAudio));
    try {
      future.get(requestTimeoutSeconds, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      webSocket.cancel();
      throw new TimeoutException("Edge TTS 合成超时（" + requestTimeoutSeconds + " 秒）");
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof Exception exception) {
        throw exception;
      }
      throw new IllegalStateException("Edge TTS 合成失败", cause);
    }
  }

  @Override
  public ProviderTestResult testConnection() {
    String voice = resolveVoice(configuredVoice);
    try {
      byte[] pcm = synthesizeOrThrow(PROBE_TEXT);
      if (pcm.length == 0) {
        return ProviderTestResult.builder()
            .success(false)
            .message("Edge TTS 未返回音频，请更换音色后重试")
            .model(voice)
            .build();
      }
      return ProviderTestResult.builder()
          .success(true)
          .message("Edge TTS 合成成功，音色: " + voice)
          .model(voice)
          .build();
    } catch (Exception e) {
      // 探针文本固定且由管理员主动触发，与 ASR 连接测试一致，附带截断后的错误
      return ProviderTestResult.builder()
          .success(false)
          .message("Edge TTS 合成失败: " + EdgeTtsProtocol.abbreviate(e.getMessage()))
          .model(voice)
          .build();
    }
  }

  /** 全部可用音色，来自微软服务的在线列表，结果缓存一小时。 */
  public List<EdgeVoiceDTO> listVoices() {
    List<EdgeVoiceDTO> cached = cachedVoices;
    if (cached != null && System.currentTimeMillis() - voicesCachedAtMillis < VOICE_CACHE_MILLIS) {
      return cached;
    }
    synchronized (this) {
      cached = cachedVoices;
      if (cached != null && System.currentTimeMillis() - voicesCachedAtMillis < VOICE_CACHE_MILLIS) {
        return cached;
      }
      List<EdgeVoiceDTO> voices = fetchVoices();
      cachedVoices = List.copyOf(voices);
      voicesCachedAtMillis = System.currentTimeMillis();
      return cachedVoices;
    }
  }

  private List<EdgeVoiceDTO> fetchVoices() {
    boolean drmRetried = false;
    while (true) {
      try {
        return doFetchVoices();
      } catch (EdgeTtsProtocol.ForbiddenException e) {
        if (drmRetried) {
          throw voiceListFailure(e);
        }
        drm.handleForbidden(e.serverDate());
        drmRetried = true;
      } catch (IOException | IllegalStateException e) {
        throw voiceListFailure(e);
      }
    }
  }

  private static BusinessException voiceListFailure(Exception e) {
    log.warn("获取 Edge TTS 音色列表失败: {}", EdgeTtsProtocol.abbreviate(e.getMessage()));
    return new BusinessException(ErrorCode.VOICE_CONFIG_READ_FAILED, "获取 Edge TTS 音色列表失败，请稍后重试");
  }

  private List<EdgeVoiceDTO> doFetchVoices() throws IOException, EdgeTtsProtocol.ForbiddenException {
    String url = voiceListUrl
        + "&Sec-MS-GEC=" + drm.generateSecMsGec()
        + "&Sec-MS-GEC-Version=" + EdgeTtsProtocol.SEC_MS_GEC_VERSION;
    Request.Builder builder = new Request.Builder().url(url);
    EdgeTtsProtocol.voiceListHeaders(drm.generateMuid()).forEach(builder::header);
    try (Response response = httpClient.newCall(builder.build()).execute()) {
      if (response.code() == HTTP_FORBIDDEN) {
        throw new EdgeTtsProtocol.ForbiddenException(response.header("Date"));
      }
      if (!response.isSuccessful()) {
        throw new IOException("HTTP " + response.code());
      }
      ResponseBody body = response.body();
      if (body == null) {
        throw new IOException("空响应");
      }
      return parseVoices(body.bytes());
    }
  }

  static List<EdgeVoiceDTO> parseVoices(byte[] json) throws IOException {
    List<EdgeVoiceDTO> voices = new ArrayList<>();
    for (JsonNode node : JSON.readTree(json)) {
      List<String> personalities = new ArrayList<>();
      JsonNode tags = node.path("VoiceTag").path("VoicePersonalities");
      if (tags.isArray()) {
        tags.forEach(tag -> personalities.add(tag.asText()));
      }
      voices.add(new EdgeVoiceDTO(
          node.path("ShortName").asText(),
          node.path("FriendlyName").asText(),
          node.path("Gender").asText(),
          node.path("Locale").asText(),
          node.path("Status").asText(),
          List.copyOf(personalities)));
    }
    return voices;
  }

  /** 单次合成的监听器：连上后发出配置与 SSML，音频帧一到就回调，直到 turn.end。 */
  static final class AudioStreamListener extends WebSocketListener {

    private final CompletableFuture<Void> future;
    private final String speechConfig;
    private final String ssmlMessage;
    private final Consumer<byte[]> onAudio;

    AudioStreamListener(CompletableFuture<Void> future, String speechConfig, String ssmlMessage,
        Consumer<byte[]> onAudio) {
      this.future = future;
      this.speechConfig = speechConfig;
      this.ssmlMessage = ssmlMessage;
      this.onAudio = onAudio;
    }

    @Override
    public void onOpen(WebSocket webSocket, Response response) {
      webSocket.send(speechConfig);
      webSocket.send(ssmlMessage);
    }

    @Override
    public void onMessage(WebSocket webSocket, String text) {
      String path;
      try {
        path = EdgeTtsProtocol.parseTextMessage(text).get("Path");
      } catch (IllegalStateException e) {
        future.completeExceptionally(e);
        webSocket.cancel();
        return;
      }
      if ("turn.end".equals(path)) {
        // 流结束时服务端还会补一个空帧，这里直接以已收到的音频为准
        webSocket.close(1000, "turn.end");
        future.complete(null);
      }
    }

    @Override
    public void onMessage(WebSocket webSocket, ByteString bytes) {
      EdgeTtsProtocol.BinaryMessage message;
      try {
        message = EdgeTtsProtocol.parseBinaryMessage(bytes);
      } catch (IllegalStateException e) {
        future.completeExceptionally(e);
        webSocket.cancel();
        return;
      }
      if ("audio".equals(message.header("Path")) && message.payload().length > 0) {
        // 回调跑在 OkHttp 读线程上，只做非阻塞投递
        onAudio.accept(message.payload());
      }
    }

    @Override
    public void onFailure(WebSocket webSocket, Throwable t, Response response) {
      if (response != null && response.code() == HTTP_FORBIDDEN) {
        future.completeExceptionally(new EdgeTtsProtocol.ForbiddenException(response.header("Date")));
        return;
      }
      String status = response == null ? "" : "HTTP " + response.code() + "; ";
      future.completeExceptionally(new IOException("Edge TTS 连接失败: " + status + t.getMessage(), t));
    }

    @Override
    public void onClosing(WebSocket webSocket, int code, String reason) {
      webSocket.close(code, reason);
    }

    @Override
    public void onClosed(WebSocket webSocket, int code, String reason) {
      // 正常结束已在 turn.end 完成；走到这里说明音频没收齐
      future.completeExceptionally(new IOException("Edge TTS 连接在合成完成前关闭: " + code));
    }
  }
}
