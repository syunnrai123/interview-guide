package interview.guide.modules.voiceinterview.service;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.BitstreamException;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.DecoderException;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;
import okio.ByteString;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 微软 Edge 在线 TTS 的线协议：常量、消息构造与解析、文本预处理与 MP3 解码。
 *
 * 常量与消息格式同步自上游 rany2/edge-tts 7.4.3 的
 * {@code src/edge_tts/constants.py}、{@code protocol.py}、{@code text.py}、{@code communicate.py}
 * （LGPL-3.0 / MIT）。上游升级时以 {@link #UPSTREAM_VERSION} 为基准核对本类与 {@link EdgeTtsDrm}。
 */
final class EdgeTtsProtocol {

  private EdgeTtsProtocol() {
  }

  static final String UPSTREAM_VERSION = "7.4.3";

  // ===== constants.py =====

  static final String TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
  private static final String BASE_URL =
      "speech.platform.bing.com/consumer/speech/synthesize/readaloud";
  static final String WSS_URL = "wss://" + BASE_URL + "/edge/v1?TrustedClientToken=" + TRUSTED_CLIENT_TOKEN;
  static final String VOICE_LIST_URL =
      "https://" + BASE_URL + "/voices/list?trustedclienttoken=" + TRUSTED_CLIENT_TOKEN;
  /** 请求头与 Sec-MS-GEC 版本串都要带上 Edge 的 Chromium 版本号，上游会随微软要求更新 */
  static final String CHROMIUM_FULL_VERSION = "143.0.3650.75";
  private static final String CHROMIUM_MAJOR_VERSION = CHROMIUM_FULL_VERSION.split("\\.", 2)[0];
  static final String SEC_MS_GEC_VERSION = "2-" + CHROMIUM_FULL_VERSION;
  private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
      + " (KHTML, like Gecko) Chrome/" + CHROMIUM_MAJOR_VERSION + ".0.0.0 Safari/537.36"
      + " Edg/" + CHROMIUM_MAJOR_VERSION + ".0.0.0";
  private static final String ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold";
  /** 服务端只开放 MP3（24 kHz 48/96/160 kbps）与 WebM-Opus，RIFF/RAW PCM 会被静默拒绝 */
  static final String OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3";
  /** 单次 SSML 请求的 UTF-8 字节上限，超出需分块多次请求 */
  static final int MAX_REQUEST_BYTES = 4096;
  static final int SAMPLE_RATE = 24000;

  // ===== communicate.py / protocol.py =====

  private static final DateTimeFormatter TIMESTAMP_FORMAT = DateTimeFormatter
      .ofPattern("EEE MMM dd HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
      .withZone(ZoneOffset.UTC);
  private static final Pattern SHORT_NAME_VOICE =
      Pattern.compile("^([a-z]{2,}(?:-[A-Z][a-z]{3})?)-([A-Z]{2,})-(.+Neural)$");
  // 先在句末断句，再退而求其次在句内停顿处；闭合引号与括号跟随前文
  private static final List<Pattern> CJK_SPLIT_PATTERNS = List.of(
      Pattern.compile("(?:。|！|？|…)(?:」|』|”|’|）|】|》)*"),
      Pattern.compile("(?:，|、|；|：)(?:」|』|”|’|）|】|》)*"));

  /** 解析后的二进制帧：CRLF 头与音频载荷。 */
  record BinaryMessage(Map<String, String> headers, byte[] payload) {

    String header(String name) {
      return headers.get(name);
    }
  }

  /** 握手被 403 拒绝，通常是 Sec-MS-GEC 因本地时钟偏差失效，携带服务端 Date 头用于校正。 */
  static final class ForbiddenException extends Exception {

    private final String serverDate;

    ForbiddenException(String serverDate) {
      super("Edge TTS 拒绝访问（HTTP 403），服务端时间: " + serverDate);
      this.serverDate = serverDate;
    }

    String serverDate() {
      return serverDate;
    }
  }

  /** WebSocket 握手请求头；Sec-WebSocket-Version 由 OkHttp 自行添加。 */
  static Map<String, String> webSocketHeaders(String muid) {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Pragma", "no-cache");
    headers.put("Cache-Control", "no-cache");
    headers.put("Origin", ORIGIN);
    headers.put("User-Agent", USER_AGENT);
    headers.put("Accept-Language", "en-US,en;q=0.9");
    headers.put("Cookie", "muid=" + muid + ";");
    return headers;
  }

  /** 音色列表请求头。 */
  static Map<String, String> voiceListHeaders(String muid) {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Sec-CH-UA",
        "\" Not;A Brand\";v=\"99\", \"Microsoft Edge\";v=\"" + CHROMIUM_MAJOR_VERSION + "\","
            + " \"Chromium\";v=\"" + CHROMIUM_MAJOR_VERSION + "\"");
    headers.put("Sec-CH-UA-Mobile", "?0");
    headers.put("Accept", "*/*");
    headers.put("Sec-Fetch-Site", "none");
    headers.put("Sec-Fetch-Mode", "cors");
    headers.put("Sec-Fetch-Dest", "empty");
    headers.put("User-Agent", USER_AGENT);
    headers.put("Accept-Language", "en-US,en;q=0.9");
    headers.put("Cookie", "muid=" + muid + ";");
    return headers;
  }

  static String connectId() {
    return UUID.randomUUID().toString().replace("-", "");
  }

  /** 服务端要求的 JavaScript 风格时间戳，固定英文星期与月份。 */
  static String dateToString(Instant instant) {
    return TIMESTAMP_FORMAT.format(instant);
  }

  /** 配置输出格式与边界事件的 speech.config 消息。 */
  static String speechConfigMessage(String timestamp) {
    return "X-Timestamp:" + timestamp + "\r\n"
        + "Content-Type:application/json; charset=utf-8\r\n"
        + "Path:speech.config\r\n\r\n"
        + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{"
        + "\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"true\"},"
        + "\"outputFormat\":\"" + OUTPUT_FORMAT + "\""
        + "}}}}\r\n";
  }

  /** SSML 请求；时间戳后的 Z 是服务端的历史缺陷，必须保留。 */
  static String ssmlMessage(String requestId, String timestamp, String ssml) {
    return "X-RequestId:" + requestId + "\r\n"
        + "Content-Type:application/ssml+xml\r\n"
        + "X-Timestamp:" + timestamp + "Z\r\n"
        + "Path:ssml\r\n\r\n"
        + ssml;
  }

  static String mkSsml(String voice, String rate, String escapedText) {
    return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>"
        + "<voice name='" + voice + "'>"
        + "<prosody pitch='+0Hz' rate='" + rate + "' volume='+0%'>"
        + escapedText
        + "</prosody>"
        + "</voice>"
        + "</speak>";
  }

  /**
   * 把短音色名（zh-CN-XiaoxiaoNeural）展开为服务端使用的完整名称；
   * 带脚本子标签（iu-Latn-CA-TaqqiqNeural）与地区后缀（zh-CN-liaoning-XiaobeiNeural）都要归入地区段。
   */
  static String normalizeVoice(String voice) {
    if (voice == null) {
      return null;
    }
    Matcher matcher = SHORT_NAME_VOICE.matcher(voice);
    if (!matcher.matches()) {
      return voice;
    }
    String lang = matcher.group(1);
    String region = matcher.group(2);
    String name = matcher.group(3);
    int dash = name.indexOf('-');
    if (dash >= 0) {
      region = region + "-" + name.substring(0, dash);
      name = name.substring(dash + 1);
    }
    return "Microsoft Server Speech Text to Speech Voice (" + lang + "-" + region + ", " + name + ")";
  }

  /** 语速倍率转为 prosody rate 百分比：1.0 为 +0%，1.2 为 +20%，0.8 为 -20%。 */
  static String toRate(float speed) {
    return String.format(Locale.ROOT, "%+d%%", Math.round((speed - 1f) * 100f));
  }

  /** 服务端不接受 XML 1.0 之外的早期控制字符（常见于 OCR 结果），统一替换为空格。 */
  static String removeIncompatibleCharacters(String text) {
    StringBuilder builder = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      boolean incompatible = (c < 0x20 && c != '\t' && c != '\n' && c != '\r');
      builder.append(incompatible ? ' ' : c);
    }
    return builder.toString();
  }

  /** 与 xml.sax.saxutils.escape 一致，只转义 &lt; &gt; &amp;，引号保留。 */
  static String escapeXml(String text) {
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  /**
   * 按 UTF-8 字节数分块，优先在换行、空格、中日韩标点处切分，且不切断多字节字符与 XML 实体。
   */
  static List<String> splitTextByByteLength(String text, int maxBytes) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    List<String> chunks = new ArrayList<>();
    if (bytes.length <= maxBytes) {
      addIfNotBlank(chunks, text);
      return chunks;
    }
    // offsets[i] 为第 i 个字符的起始字节偏移；代理对的两个 char 指向同一个偏移
    int[] offsets = new int[text.length() + 1];
    int charIndex = 0;
    int byteOffset = 0;
    while (charIndex < text.length()) {
      int codePoint = text.codePointAt(charIndex);
      offsets[charIndex] = byteOffset;
      if (Character.charCount(codePoint) == 2) {
        offsets[charIndex + 1] = byteOffset;
      }
      byteOffset += codePoint < 0x80 ? 1 : codePoint < 0x800 ? 2 : codePoint < 0x10000 ? 3 : 4;
      charIndex += Character.charCount(codePoint);
    }
    offsets[text.length()] = byteOffset;
    int startByte = 0;
    while (bytes.length - startByte > maxBytes) {
      int start = charIndexAt(text, offsets, startByte);
      int end = charIndexAt(text, offsets, startByte + maxBytes);
      if (end <= start) {
        throw new IllegalArgumentException("maxBytes 过小，无法在字符边界切分");
      }
      String window = text.substring(start, end);
      int splitAt = window.lastIndexOf('\n');
      if (splitAt < 0) {
        splitAt = window.lastIndexOf(' ');
      }
      if (splitAt < 0) {
        splitAt = findLastCjkPunctuation(window);
      }
      if (splitAt < 0) {
        splitAt = window.length();
      }
      splitAt = adjustForXmlEntity(window, splitAt);
      addIfNotBlank(chunks, window.substring(0, splitAt));
      startByte += Math.max(1, offsets[start + splitAt] - offsets[start]);
    }
    addIfNotBlank(chunks, text.substring(charIndexAt(text, offsets, startByte)));
    return chunks;
  }

  private static void addIfNotBlank(List<String> chunks, String chunk) {
    String stripped = chunk.strip();
    if (!stripped.isEmpty()) {
      chunks.add(stripped);
    }
  }

  /**
   * 不超过给定字节偏移的最后一个字符下标：偏移落在多字节字符中间时回退到该字符起点，
   * 落在代理对中间时回退到高位代理，保证 substring 不会切坏字符。
   */
  private static int charIndexAt(String text, int[] offsets, int byteIndex) {
    int low = 0;
    int high = offsets.length - 1;
    while (low < high) {
      int mid = (low + high) >>> 1;
      if (offsets[mid] < byteIndex) {
        low = mid + 1;
      } else {
        high = mid;
      }
    }
    int index = low;
    if (offsets[index] > byteIndex) {
      index--;
    }
    if (index > 0 && Character.isLowSurrogate(text.charAt(index))) {
      index--;
    }
    return index;
  }

  private static int findLastCjkPunctuation(String window) {
    for (Pattern pattern : CJK_SPLIT_PATTERNS) {
      Matcher matcher = pattern.matcher(window);
      int end = -1;
      while (matcher.find()) {
        end = matcher.end();
      }
      if (end >= 0) {
        return end;
      }
    }
    return -1;
  }

  /** 切点落在未闭合的 XML 实体（如 &amp;）中间时，向前移动到 & 之前；实体内出现 ; 即视为已闭合。 */
  private static int adjustForXmlEntity(String window, int splitAt) {
    while (splitAt > 0) {
      int ampersand = window.lastIndexOf('&', splitAt - 1);
      if (ampersand < 0) {
        break;
      }
      int semicolon = window.indexOf(';', ampersand);
      if (semicolon >= 0 && semicolon < splitAt) {
        break;
      }
      splitAt = ampersand;
    }
    return splitAt;
  }

  /** 解析文本帧：CRLF 分隔的头与空行后的消息体。 */
  static Map<String, String> parseTextMessage(String text) {
    int separator = text.indexOf("\r\n\r\n");
    if (separator < 0) {
      throw new IllegalStateException("Edge TTS 文本消息缺少头部分隔符: " + abbreviate(text));
    }
    return parseHeaders(text.substring(0, separator));
  }

  /** 解析二进制帧：2 字节大端头长度 + CRLF 分隔的头 + 音频载荷。 */
  static BinaryMessage parseBinaryMessage(ByteString bytes) {
    if (bytes.size() < 2) {
      throw new IllegalStateException("Edge TTS 二进制消息缺少头长度");
    }
    int headerLength = ((bytes.getByte(0) & 0xFF) << 8) | (bytes.getByte(1) & 0xFF);
    if (headerLength + 2 > bytes.size()) {
      throw new IllegalStateException("Edge TTS 二进制消息头长度越界: " + headerLength);
    }
    String headerText = bytes.substring(2, 2 + headerLength).string(StandardCharsets.UTF_8);
    byte[] payload = bytes.substring(2 + headerLength).toByteArray();
    return new BinaryMessage(parseHeaders(headerText), payload);
  }

  private static Map<String, String> parseHeaders(String headerText) {
    Map<String, String> headers = new LinkedHashMap<>();
    for (String line : headerText.split("\r\n")) {
      if (line.isEmpty()) {
        continue;
      }
      int colon = line.indexOf(':');
      if (colon < 0) {
        throw new IllegalStateException("Edge TTS 消息头格式错误: " + abbreviate(line));
      }
      headers.put(line.substring(0, colon), line.substring(colon + 1));
    }
    return headers;
  }

  static String abbreviate(String text) {
    if (text == null) {
      return "";
    }
    return text.length() <= 120 ? text : text.substring(0, 120) + "...";
  }

  /** 把上游返回的 24 kHz 单声道 MP3 整段解码为 16 位小端 PCM。 */
  static byte[] decodeMp3ToPcm16(byte[] mp3) throws DecoderException {
    ByteArrayOutputStream pcm = new ByteArrayOutputStream(mp3.length * 8);
    decodeMp3StreamToPcm16(new ByteArrayInputStream(mp3), pcm::writeBytes);
    return pcm.toByteArray();
  }

  /**
   * 把持续到达的 24 kHz 单声道 MP3 流增量解码为 16 位小端 PCM：每解出一帧就回调一次，
   * 输入流读到结尾即结束。解码器的帧间状态（重叠合成、比特池）在同一个实例内保持，
   * 跨帧切在任何字节位置的 MP3 分片都能正确衔接。
   */
  static void decodeMp3StreamToPcm16(InputStream mp3, Consumer<byte[]> onPcm) throws DecoderException {
    Bitstream bitstream = new Bitstream(mp3);
    Decoder decoder = new Decoder();
    try {
      Header header;
      int frames = 0;
      while ((header = bitstream.readFrame()) != null) {
        SampleBuffer buffer = (SampleBuffer) decoder.decodeFrame(header, bitstream);
        if (buffer.getSampleFrequency() != SAMPLE_RATE || buffer.getChannelCount() != 1) {
          throw new DecoderException("Edge TTS 返回了非预期的音频规格: " + buffer.getSampleFrequency() + " Hz, "
              + buffer.getChannelCount() + " 声道", null);
        }
        short[] samples = buffer.getBuffer();
        int length = buffer.getBufferLength();
        byte[] pcm = new byte[length * 2];
        for (int i = 0; i < length; i++) {
          pcm[2 * i] = (byte) (samples[i] & 0xFF);
          pcm[2 * i + 1] = (byte) ((samples[i] >> 8) & 0xFF);
        }
        onPcm.accept(pcm);
        bitstream.closeFrame();
        frames++;
      }
      if (frames == 0) {
        // 解码器对非 MP3 数据只是找不到帧而不报错，这里显式判为失败
        throw new DecoderException("Edge TTS MP3 解码失败: 未找到有效的 MP3 帧", null);
      }
    } catch (BitstreamException e) {
      throw new DecoderException("Edge TTS MP3 解码失败: " + e.getMessage(), e);
    }
  }

  /**
   * 由 WebSocket 回调逐段投喂、供解码线程阻塞读取的字节流：没有数据时 read 阻塞，
   * {@link #endOfInput()} 后返回 -1，{@link #fail(IOException)} 后唤醒读取方并抛出给定的异常。
   */
  static final class ChunkInputStream extends InputStream {

    private final Deque<byte[]> chunks = new ArrayDeque<>();
    private int headOffset;
    private boolean eof;
    private IOException failure;
    private long totalBytes;

    /** 投递一段音频字节；读取方会按投递顺序看到它们。 */
    synchronized void feed(byte[] data) {
      if (eof || data.length == 0) {
        return;
      }
      chunks.addLast(data);
      totalBytes += data.length;
      notifyAll();
    }

    /** 上游已结束，读取方排空已投递的数据后读到结尾。 */
    synchronized void endOfInput() {
      eof = true;
      notifyAll();
    }

    /** 上游中断，读取方立即失败。 */
    synchronized void fail(IOException cause) {
      if (!eof) {
        failure = cause;
        eof = true;
        notifyAll();
      }
    }

    /** 已投递的字节数。 */
    synchronized long totalBytes() {
      return totalBytes;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      int read = read(one, 0, 1);
      return read < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
      if (length == 0) {
        return 0;
      }
      synchronized (this) {
        while (chunks.isEmpty() && !eof) {
          try {
            wait(1000);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等待 Edge TTS 音频流时被中断", e);
          }
        }
        if (chunks.isEmpty()) {
          if (failure != null) {
            throw failure;
          }
          return -1;
        }
        byte[] head = chunks.peekFirst();
        int available = head.length - headOffset;
        int count = Math.min(available, length);
        System.arraycopy(head, headOffset, target, offset, count);
        headOffset += count;
        if (headOffset == head.length) {
          chunks.pollFirst();
          headOffset = 0;
        }
        return count;
      }
    }

    @Override
    public int available() throws IOException {
      synchronized (this) {
        int buffered = -headOffset;
        for (byte[] chunk : chunks) {
          buffered += chunk.length;
        }
        return Math.max(0, buffered);
      }
    }
  }
}
