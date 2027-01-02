package interview.guide.modules.voiceinterview.service;

import javazoom.jl.decoder.DecoderException;
import okio.ByteString;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Edge TTS 线协议")
class EdgeTtsProtocolTest {

  private static byte[] sampleMp3() throws IOException {
    try (InputStream in = EdgeTtsProtocolTest.class.getResourceAsStream("/edge-tts/zh-CN-XiaoxiaoNeural-sample.mp3")) {
      assertThat(in).as("上游合成的 MP3 样本").isNotNull();
      return in.readAllBytes();
    }
  }

  private static byte[] binaryFrame(String headers, byte[] payload) {
    byte[] headerBytes = headers.getBytes(StandardCharsets.UTF_8);
    byte[] frame = new byte[2 + headerBytes.length + payload.length];
    frame[0] = (byte) (headerBytes.length >>> 8);
    frame[1] = (byte) headerBytes.length;
    System.arraycopy(headerBytes, 0, frame, 2, headerBytes.length);
    System.arraycopy(payload, 0, frame, 2 + headerBytes.length, payload.length);
    return frame;
  }

  @Nested
  @DisplayName("常量与请求头")
  class Constants {

    @Test
    @DisplayName("Sec-MS-GEC 版本串由 v2 前缀与 Chromium 完整版本号组成")
    void secMsGecVersionTracksChromium() {
      assertThat(EdgeTtsProtocol.SEC_MS_GEC_VERSION)
          .isEqualTo("2-" + EdgeTtsProtocol.CHROMIUM_FULL_VERSION)
          .startsWith("2-1");
    }

    @Test
    @DisplayName("握手请求头模拟 Edge 浏览器并携带随机设备标识")
    void webSocketHeaders() {
      Map<String, String> headers = EdgeTtsProtocol.webSocketHeaders("MUID");

      assertThat(headers)
          .containsEntry("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
          .containsEntry("Cookie", "muid=MUID;")
          .containsEntry("Pragma", "no-cache");
      assertThat(headers.get("User-Agent")).contains("Edg/");
    }

    @Test
    @DisplayName("音色列表请求头携带 Sec-CH-UA 与 Sec-Fetch 头")
    void voiceListHeaders() {
      assertThat(EdgeTtsProtocol.voiceListHeaders("MUID"))
          .containsEntry("Accept", "*/*")
          .containsEntry("Sec-Fetch-Mode", "cors")
          .containsEntry("Cookie", "muid=MUID;");
      assertThat(EdgeTtsProtocol.voiceListHeaders("MUID").get("Sec-CH-UA")).contains("Microsoft Edge");
    }

    @Test
    @DisplayName("时间戳为服务端要求的英文星期与月份格式")
    void dateToStringUsesFixedEnglishNames() {
      assertThat(EdgeTtsProtocol.dateToString(Instant.parse("2025-01-01T08:09:10Z")))
          .isEqualTo("Wed Jan 01 08:09:10 GMT+0000 (Coordinated Universal Time)");
    }

    @Test
    @DisplayName("连接标识为 32 位十六进制且每次不同")
    void connectIdIsRandomHex() {
      assertThat(EdgeTtsProtocol.connectId()).hasSize(32).matches("[0-9a-f]{32}");
      assertThat(EdgeTtsProtocol.connectId()).isNotEqualTo(EdgeTtsProtocol.connectId());
    }
  }

  @Nested
  @DisplayName("消息构造")
  class Messages {

    @Test
    @DisplayName("speech.config 指定 MP3 输出格式与词边界事件")
    void speechConfigMessage() {
      String message = EdgeTtsProtocol.speechConfigMessage("TS");

      assertThat(message)
          .startsWith("X-Timestamp:TS\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n")
          .contains("\"outputFormat\":\"" + EdgeTtsProtocol.OUTPUT_FORMAT + "\"")
          .contains("\"wordBoundaryEnabled\":\"true\"")
          .endsWith("}\r\n");
    }

    @Test
    @DisplayName("SSML 请求的时间戳带服务端历史缺陷要求的 Z 后缀")
    void ssmlMessageKeepsTrailingZ() {
      assertThat(EdgeTtsProtocol.ssmlMessage("REQ", "TS", "<speak/>"))
          .isEqualTo("X-RequestId:REQ\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:TSZ\r\n"
              + "Path:ssml\r\n\r\n<speak/>");
    }

    @Test
    @DisplayName("SSML 包裹音色与语速")
    void mkSsml() {
      assertThat(EdgeTtsProtocol.mkSsml("VOICE", "+20%", "你好"))
          .contains("<voice name='VOICE'>")
          .contains("<prosody pitch='+0Hz' rate='+20%' volume='+0%'>你好</prosody>");
    }

    @Test
    @DisplayName("短音色名展开为服务端使用的完整名称")
    void expandsShortVoiceNames() {
      assertThat(EdgeTtsProtocol.normalizeVoice("zh-CN-XiaoxiaoNeural"))
          .isEqualTo("Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)");
      assertThat(EdgeTtsProtocol.normalizeVoice("zh-CN-liaoning-XiaobeiNeural"))
          .isEqualTo("Microsoft Server Speech Text to Speech Voice (zh-CN-liaoning, XiaobeiNeural)");
      assertThat(EdgeTtsProtocol.normalizeVoice("iu-Latn-CA-TaqqiqNeural"))
          .isEqualTo("Microsoft Server Speech Text to Speech Voice (iu-Latn-CA, TaqqiqNeural)");
    }

    @Test
    @DisplayName("完整音色名与非音色文本原样返回")
    void keepsFullNameAndUnknownVoice() {
      String full = "Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)";

      assertThat(EdgeTtsProtocol.normalizeVoice(full)).isEqualTo(full);
      assertThat(EdgeTtsProtocol.normalizeVoice("alloy")).isEqualTo("alloy");
      assertThat(EdgeTtsProtocol.normalizeVoice(null)).isNull();
    }

    @Test
    @DisplayName("语速倍率转为带符号的百分比")
    void convertsSpeedToRate() {
      assertThat(EdgeTtsProtocol.toRate(1.0f)).isEqualTo("+0%");
      assertThat(EdgeTtsProtocol.toRate(1.2f)).isEqualTo("+20%");
      assertThat(EdgeTtsProtocol.toRate(0.8f)).isEqualTo("-20%");
      assertThat(EdgeTtsProtocol.toRate(1.25f)).isEqualTo("+25%");
    }
  }

  @Nested
  @DisplayName("文本预处理")
  class Text {

    @Test
    @DisplayName("XML 1.0 之外的控制字符替换为空格，制表与换行保留")
    void removesIncompatibleCharacters() {
      assertThat(EdgeTtsProtocol.removeIncompatibleCharacters("a\u0000b\u000Bc\rd\te\nf\u001Fg"))
          .isEqualTo("a b c\rd\te\nf g");
    }

    @Test
    @DisplayName("只转义 & < >，引号保留")
    void escapesXmlLikeSaxUtils() {
      assertThat(EdgeTtsProtocol.escapeXml("a & b < c > d \" e"))
          .isEqualTo("a &amp; b &lt; c &gt; d \" e");
    }

    @Test
    @DisplayName("不超限的文本整块返回，纯空白返回空列表")
    void shortTextIsReturnedWhole() {
      assertThat(EdgeTtsProtocol.splitTextByByteLength("  你好  ", 4096)).containsExactly("你好");
      assertThat(EdgeTtsProtocol.splitTextByByteLength(" \n\t ", 4096)).isEmpty();
    }

    @Test
    @DisplayName("超长的无标点中文按 UTF-8 字节上限硬切且不切坏字符")
    void splitsLongChineseTextOnCharacterBoundary() {
      String text = "汉字".repeat(60);
      List<String> chunks = EdgeTtsProtocol.splitTextByByteLength(text, 100);

      assertThat(chunks).hasSize(4);
      assertThat(chunks).allSatisfy(chunk ->
          assertThat(chunk.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(100));
      assertThat(String.join("", chunks)).isEqualTo(text);
    }

    @Test
    @DisplayName("优先在换行与空格处切分，切点取窗口内最后一个分隔符")
    void prefersLineBreaksAndSpaces() {
      List<String> chunks = EdgeTtsProtocol.splitTextByByteLength(
          "The quick brown fox jumps over the lazy dog", 10);

      assertThat(chunks).containsExactly("The quick", "brown", "fox", "jumps", "over the", "lazy dog");
      assertThat(chunks).allSatisfy(chunk ->
          assertThat(chunk.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(10));
      assertThat(EdgeTtsProtocol.splitTextByByteLength("第一句\n第二句\n第三句", 13))
          .containsExactly("第一句", "第二句", "第三句");
    }

    @Test
    @DisplayName("中文长句在句末标点处切分，闭合引号跟随前文")
    void splitsAtCjkPunctuation() {
      String text = "这是第一个很长的句子，包含逗号。”这是第二个句子！结束\"";

      assertThat(EdgeTtsProtocol.splitTextByByteLength(text, 51))
          .containsExactly("这是第一个很长的句子，包含逗号。”", "这是第二个句子！结束\"");
    }

    @Test
    @DisplayName("窗口内没有句末标点时退而在句内停顿处切分")
    void fallsBackToInSentencePunctuation() {
      assertThat(EdgeTtsProtocol.splitTextByByteLength("这是第一个很长的句子，包含逗号。这是第二个句子", 40))
          .containsExactly("这是第一个很长的句子，", "包含逗号。这是第二个句子");
    }

    @Test
    @DisplayName("切点落在 XML 实体中间时向前移动到 & 之前")
    void avoidsSplittingXmlEntities() {
      assertThat(EdgeTtsProtocol.splitTextByByteLength("aaaaaaaa&amp;bbbb", 10))
          .containsExactly("aaaaaaaa", "&amp;bbbb");
    }

    @Test
    @DisplayName("多字节字符与代理对不会被切断")
    void neverSplitsMultiByteCharacters() {
      String text = "😀".repeat(20);
      List<String> chunks = EdgeTtsProtocol.splitTextByByteLength(text, 10);

      assertThat(chunks).isNotEmpty().allSatisfy(chunk ->
          assertThat(chunk.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(10));
      assertThat(String.join("", chunks)).isEqualTo(text);
    }
  }

  @Nested
  @DisplayName("消息解析")
  class Parsing {

    @Test
    @DisplayName("文本帧解析出 CRLF 头")
    void parsesTextMessageHeaders() {
      Map<String, String> headers = EdgeTtsProtocol.parseTextMessage(
          "X-RequestId:abc\r\nContent-Type:application/json; charset=utf-8\r\nPath:turn.end\r\n\r\n");

      assertThat(headers)
          .containsEntry("X-RequestId", "abc")
          .containsEntry("Path", "turn.end")
          .containsEntry("Content-Type", "application/json; charset=utf-8");
    }

    @Test
    @DisplayName("文本帧缺少头部分隔符时抛出异常")
    void rejectsTextMessageWithoutSeparator() {
      assertThatThrownBy(() -> EdgeTtsProtocol.parseTextMessage("Path:turn.end"))
          .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("二进制帧解析出长度前缀的头与音频载荷")
    void parsesBinaryMessage() {
      byte[] payload = {1, 2, 3, 4, 5};
      EdgeTtsProtocol.BinaryMessage message = EdgeTtsProtocol.parseBinaryMessage(ByteString.of(
          binaryFrame("X-RequestId:abc\r\nContent-Type:audio/mpeg\r\nPath:audio\r\n", payload)));

      assertThat(message.header("Path")).isEqualTo("audio");
      assertThat(message.header("Content-Type")).isEqualTo("audio/mpeg");
      assertThat(message.payload()).containsExactly(1, 2, 3, 4, 5);
    }

    @Test
    @DisplayName("流结束时的空帧没有 Content-Type 与载荷")
    void parsesEmptyTerminationFrame() {
      EdgeTtsProtocol.BinaryMessage message = EdgeTtsProtocol.parseBinaryMessage(ByteString.of(
          binaryFrame("X-RequestId:abc\r\nPath:audio\r\n", new byte[0])));

      assertThat(message.header("Content-Type")).isNull();
      assertThat(message.payload()).isEmpty();
    }

    @Test
    @DisplayName("头长度越界或帧过短时抛出异常")
    void rejectsMalformedBinaryFrames() {
      assertThatThrownBy(() -> EdgeTtsProtocol.parseBinaryMessage(ByteString.of((byte) 0, (byte) 9, (byte) 65)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("越界");
      assertThatThrownBy(() -> EdgeTtsProtocol.parseBinaryMessage(ByteString.of((byte) 0)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("缺少头长度");
    }
  }

  @Nested
  @DisplayName("MP3 解码")
  class Decoding {

    @Test
    @DisplayName("上游的 24 kHz 单声道 MP3 解码为非静音的 16 位小端 PCM")
    void decodesUpstreamSample() throws IOException, DecoderException {
      byte[] mp3 = sampleMp3();

      byte[] pcm = EdgeTtsProtocol.decodeMp3ToPcm16(mp3);

      assertThat(pcm.length).isEven().isGreaterThan(mp3.length * 4);
      assertThat(pcm.length / 2 / (float) EdgeTtsProtocol.SAMPLE_RATE)
          .as("时长约等于 48 kbps 码率下的音频时长")
          .isCloseTo(mp3.length * 8 / 48000f, Offset.offset(0.3f));
      boolean audible = false;
      for (int i = 0; i + 1 < pcm.length; i += 2) {
        audible |= Math.abs((short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8))) > 1000;
      }
      assertThat(audible).isTrue();
    }

    @Test
    @DisplayName("非 MP3 数据解码失败并给出明确错误")
    void rejectsNonMp3Data() throws DecoderException {
      assertThatThrownBy(() -> EdgeTtsProtocol.decodeMp3ToPcm16("not an mp3".getBytes(StandardCharsets.US_ASCII)))
          .isInstanceOf(DecoderException.class)
          .hasMessageContaining("解码失败");
    }
  }

  @Nested
  @DisplayName("流式 MP3 解码")
  class StreamingDecoding {

    private static Thread startDecoder(EdgeTtsProtocol.ChunkInputStream stream, Consumer<byte[]> onPcm) {
      return Thread.ofVirtual().start(() -> {
        try {
          EdgeTtsProtocol.decodeMp3StreamToPcm16(stream, onPcm);
        } catch (DecoderException e) {
          throw new IllegalStateException(e);
        }
      });
    }

    private static byte[] join(List<byte[]> pieces) {
      ByteArrayOutputStream pcm = new ByteArrayOutputStream();
      pieces.forEach(pcm::writeBytes);
      return pcm.toByteArray();
    }

    @Test
    @DisplayName("分片切在任意字节位置时，逐段投喂解码出的 PCM 与整段解码完全一致")
    void decodesFedPiecesExactlyLikeWholeBuffer() throws Exception {
      byte[] mp3 = sampleMp3();
      List<byte[]> pieces = new CopyOnWriteArrayList<>();
      EdgeTtsProtocol.ChunkInputStream stream = new EdgeTtsProtocol.ChunkInputStream();
      Thread decoder = startDecoder(stream, pieces::add);

      // 以 1~7 字节循环的步长投喂，必然切在帧头与帧中间
      int offset = 0;
      int step = 1;
      while (offset < mp3.length) {
        int length = Math.min(step, mp3.length - offset);
        stream.feed(Arrays.copyOfRange(mp3, offset, offset + length));
        offset += length;
        step = step % 7 + 1;
      }
      stream.endOfInput();
      decoder.join(10_000);

      assertThat(decoder.isAlive()).isFalse();
      assertThat(pieces).hasSizeGreaterThan(1);
      assertThat(join(pieces)).containsExactly(EdgeTtsProtocol.decodeMp3ToPcm16(mp3));
    }

    @Test
    @DisplayName("每解出一帧就回调一帧，不必等后续数据到达")
    void emitsFramesAsTheyArrive() throws Exception {
      byte[] mp3 = sampleMp3();
      CountDownLatch firstPiece = new CountDownLatch(1);
      List<byte[]> pieces = new CopyOnWriteArrayList<>();
      EdgeTtsProtocol.ChunkInputStream stream = new EdgeTtsProtocol.ChunkInputStream();
      Thread decoder = startDecoder(stream, piece -> {
        pieces.add(piece);
        firstPiece.countDown();
      });

      stream.feed(Arrays.copyOfRange(mp3, 0, 4000));

      assertThat(firstPiece.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(join(pieces).length).as("已解出的 PCM 恰为整数帧").isPositive();
      stream.feed(Arrays.copyOfRange(mp3, 4000, mp3.length));
      stream.endOfInput();
      decoder.join(10_000);
      assertThat(decoder.isAlive()).isFalse();
      assertThat(join(pieces)).containsExactly(EdgeTtsProtocol.decodeMp3ToPcm16(mp3));
    }

    private static CompletableFuture<Integer> readAsync(EdgeTtsProtocol.ChunkInputStream stream, byte[] buffer) {
      return CompletableFuture.supplyAsync(() -> {
        try {
          return stream.read(buffer);
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
      });
    }

    @Test
    @DisplayName("字节流没有数据时阻塞读取，投递后读到数据，结束后读到结尾")
    void chunkInputStreamBlocksUntilFed() throws Exception {
      EdgeTtsProtocol.ChunkInputStream stream = new EdgeTtsProtocol.ChunkInputStream();
      byte[] buffer = new byte[8];

      CompletableFuture<Integer> read = readAsync(stream, buffer);
      Thread.sleep(200);
      assertThat(read.isDone()).as("没有数据时 read 应阻塞").isFalse();

      stream.feed(new byte[]{1, 2, 3});
      assertThat(read.get(5, TimeUnit.SECONDS)).isEqualTo(3);
      assertThat(buffer).startsWith(1, 2, 3);

      stream.endOfInput();
      assertThat(stream.read(buffer)).isEqualTo(-1);
    }

    @Test
    @DisplayName("上游中断时唤醒阻塞的读取并抛出给定异常，之后的读取持续失败而不是伪装成结尾")
    void chunkInputStreamFailsOnAbort() throws Exception {
      EdgeTtsProtocol.ChunkInputStream stream = new EdgeTtsProtocol.ChunkInputStream();
      byte[] buffer = new byte[8];

      CompletableFuture<Integer> read = readAsync(stream, buffer);
      Thread.sleep(200);
      assertThat(read.isDone()).isFalse();

      stream.fail(new IOException("上游中断"));

      assertThatThrownBy(() -> read.get(5, TimeUnit.SECONDS))
          .hasRootCauseInstanceOf(IOException.class)
          .hasMessageContaining("上游中断");
      assertThatThrownBy(() -> stream.read(buffer)).isInstanceOf(IOException.class);
    }
  }
}
