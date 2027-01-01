package interview.guide.modules.voiceinterview.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * 微软 Edge 在线 TTS 的 Sec-MS-GEC 令牌生成与时钟偏差校正。
 *
 * 算法与上游 rany2/edge-tts 7.4.3 的 {@code edge_tts/drm.py} 逐步对应（LGPL-3.0 / MIT）：
 * v2 令牌由 CS64 摘要与一段魔改 SHA-256 组合而成，正确性由 {@code EdgeTtsDrmTest} 中的
 * 上游对照向量保证。上游变更 DRM 时同步本类与 {@link EdgeTtsProtocol#SEC_MS_GEC_VERSION}。
 */
@Component
public class EdgeTtsDrm {

  private static final double WIN_EPOCH = 11644473600d;
  private static final long MASK = 0xFFFFFFFFL;
  private static final HexFormat HEX = HexFormat.of().withUpperCase();

  // FIPS 180-4 标准值
  private static final long[] SHA256_INITIAL = {
      0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
      0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L};
  // 以下四组为上游自 Edge 逆向得到的常量，把令牌固定前缀对前 14 轮的影响折叠在内
  private static final long[] SHA256_STATE = {
      0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
      0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L};
  private static final int[] SHA256_SCHEDULE = {
      0xEB24BF9E, 0x1558691F, 0xA0C09EE2, 0x0CFA32BA, 0xA622EE8C, 0xD1DD9491, 0xC0DD25A0,
      0xF9E70AB6, 0xF0C31573, 0x7058CE4E, 0x7188E606, 0x00E5AB33, 0xD258B060, 0x72766564};
  private static final int[] SHA256_ROUND_CONSTANTS = {
      0x428A2F98, 0x71374491, 0xB5C0FBCF, 0xE9B5DBA5, 0x3956C25B, 0x59F111F1, 0x923F82A4,
      0xAB1C5ED5, 0xD807AA98, 0x12835B01, 0x243185BE, 0x550C7DC3, 0x72BE5D74, 0x80DEB1FE,
      0x9BDC06A7, 0xC19BF174, 0xE49B69C1, 0xEFBE4786, 0x0FC19DC6, 0x240CA1CC, 0x2DE92C6F,
      0x4A7484AA, 0x5CB0A9DC, 0x76F988DA, 0x983E5152, 0xA831C66D, 0xB00327C8, 0xBF597FC7,
      0xC6E00BF3, 0xD5A79147, 0x06CA6351, 0x14292967, 0x27B70A85, 0x2E1B2138, 0x4D2C6DFC,
      0x53380D13, 0x650A7354, 0x766A0ABB, 0x81C2C92E, 0x92722C85, 0xA2BFE8A1, 0xA81A664B,
      0xC24B8B70, 0xC76C51A3, 0xD192E819, 0xD6990624, 0xF40E3585, 0x106AA070, 0x19A4C116,
      0x1E376C08, 0x2748774C, 0x34B0BCB5, 0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
      0x748F82EE, 0x78A5636F, 0x84C87814, 0x8CC70208, 0x90BEFFFA, 0xA4506CEB, 0xBEF9A3F7,
      0xC67178F2};
  private static final int SHA256_ADJUSTMENT = 0xC9DC06A7;
  private static final int[] SHA256_BLOCK_CONSTANTS = blockConstants();
  private static final int SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80;
  private static final int SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0;

  private static final int[] CS64_COEFFICIENTS = {
      0xE82E91B1, 0x44DE24C6, 0x3BEB65BC, 0xC89C5933, 0x8D1EC211, 0x314EF5D5, 0xE92491B1,
      0xF0A5B9D5, 0x06064CF3, 0xDA79FA60, 0xBED20560, 0x89F9C9F8, 0x35FA38C6, 0xCB49E3C6};
  private static final int[] CS64_OFFSETS = {
      0xB32700D0, 0x88DFF51D, 0x29514038, 0xB328CBDF, 0xD405B4D5, 0x26E55F3C, 0x607801C6,
      0x82B2C1FB, 0xFA51A3DA, 0x207CC464, 0x3C3C74F3, 0xD2D14B61, 0xBB04A2C1, 0xC5626167};
  private static final int CS64_FACTOR = 0x82893933;
  private static final int CS64_ADJUSTMENT0 = 0xF2F90B1A;
  private static final int CS64_ADJUSTMENT1 = 0x0B1A0000;

  /** 从该轮次开始压缩首块时，使用替换过轮常量的常量表 */
  private static final int BLOCK_CONSTANT_INDEX = 14;

  private final Clock clock;
  private final SecureRandom random = new SecureRandom();
  // 本机时钟与服务端的偏差（秒），仅在校正时写入
  private volatile double clockSkewSeconds;

  @Autowired
  public EdgeTtsDrm() {
    this(Clock.systemUTC());
  }

  EdgeTtsDrm(Clock clock) {
    this.clock = clock;
  }

  /** 从第 {@link #BLOCK_CONSTANT_INDEX} 轮起跑的首块使用替换过该轮常量的常量表。 */
  private static int[] blockConstants() {
    int[] constants = Arrays.copyOf(SHA256_ROUND_CONSTANTS, SHA256_ROUND_CONSTANTS.length);
    constants[BLOCK_CONSTANT_INDEX] = SHA256_ADJUSTMENT;
    return constants;
  }

  /** 基于当前时间（含已校正的时钟偏差）生成请求令牌。 */
  public String generateSecMsGec() {
    return generateSecMsGecV2(unixTimestamp());
  }

  /** 每次请求随机生成的设备标识，放在 Cookie 的 muid 中。 */
  public String generateMuid() {
    byte[] bytes = new byte[16];
    random.nextBytes(bytes);
    return HEX.formatHex(bytes);
  }

  /**
   * 服务端 403 拒绝时按其 Date 头校正本地时钟偏差；缺少或无法解析时抛出异常，由调用方按失败处理。
   */
  public void handleForbidden(String serverDate) {
    Double serverTimestamp = parseRfc1123Date(serverDate);
    if (serverTimestamp == null) {
      throw new IllegalStateException("Edge TTS 返回 403 且服务端时间不可用: " + serverDate);
    }
    adjustClockSkew(serverTimestamp - unixTimestamp());
  }

  synchronized double unixTimestamp() {
    Instant now = clock.instant();
    return now.getEpochSecond() + now.getNano() / 1_000_000_000d + clockSkewSeconds;
  }

  private synchronized void adjustClockSkew(double skewSeconds) {
    clockSkewSeconds += skewSeconds;
  }

  private static Double parseRfc1123Date(String date) {
    if (date == null || date.isBlank()) {
      return null;
    }
    try {
      return ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() / 1000d;
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  /**
   * v2 令牌：时间戳换成 Windows 纪元并向下取整到 5 分钟，转成 100ns 刻度后与客户端令牌拼接，
   * 结果为 "<16 hex>-<64 hex>"。
   */
  static String generateSecMsGecV2(double unixTimestamp) {
    double ticks = unixTimestamp + WIN_EPOCH;
    ticks -= ticks % 300;
    ticks *= 1e7;
    // 上游用 :.0f 输出，得到的是该浮点值的精确十进制展开；BigDecimal(double) 与之等价，
    // 而 String.format("%.0f") 与 BigDecimal.valueOf 都基于最短表示，在该量级会得到不同的串
    String salt = new BigDecimal(ticks).toPlainString() + EdgeTtsProtocol.TRUSTED_CLIENT_TOKEN;
    String[] hash = tokenHash(salt.getBytes(StandardCharsets.US_ASCII));
    return hash[0] + "-" + hash[1];
  }

  /** 返回 {CS64 十六进制, SHA-256 十六进制}，均为大写。 */
  static String[] tokenHash(byte[] data) {
    byte[] digest = sha256Digest(data);
    long[] cs64 = cs64Digest(data, digest);
    byte[] cs64Bytes = new byte[8];
    for (int word = 0; word < 2; word++) {
      for (int i = 0; i < 4; i++) {
        cs64Bytes[word * 4 + i] = (byte) (cs64[word] >>> (8 * i));
      }
    }
    return new String[] {HEX.formatHex(cs64Bytes), HEX.formatHex(digest)};
  }

  private static byte[] sha256Digest(byte[] data) {
    if (data.length < 7) {
      throw new IllegalArgumentException("Token salt must contain at least seven bytes");
    }
    int length = 57 + data.length;
    int bodyLength = data.length - 7;
    byte[] padded = new byte[bodyLength + 1 + Math.floorMod(55 - length, 64) + 8];
    System.arraycopy(data, 7, padded, 0, bodyLength);
    padded[bodyLength] = (byte) 0x80;
    long bitLength = (long) length * 8;
    for (int i = 0; i < 8; i++) {
      padded[padded.length - 1 - i] = (byte) (bitLength >>> (8 * i));
    }
    long[] state = sha256Init(Arrays.copyOfRange(data, 0, 7));
    for (int offset = 0; offset < padded.length; offset += 64) {
      long[] words = new long[64];
      for (int i = 0; i < 16; i++) {
        words[i] = readBe32(padded, offset + i * 4);
      }
      expandSha256Schedule(words, 16);
      long[] working = sha256Rounds(state, words, 0);
      for (int i = 0; i < 8; i++) {
        state[i] = (state[i] + working[i]) & MASK;
      }
    }
    byte[] out = new byte[32];
    for (int i = 0; i < 8; i++) {
      writeBe32(out, i * 4, state[i]);
    }
    return out;
  }

  /** 令牌前 7 字节与前缀常量合成的首块，从第 14 轮开始压缩。 */
  private static long[] sha256Init(byte[] prefix) {
    long[] words = initWords(prefix);
    long[] working = sha256Rounds(SHA256_STATE, words, 14);
    long[] state = new long[8];
    for (int i = 0; i < 8; i++) {
      state[i] = (SHA256_INITIAL[i] + working[i]) & MASK;
    }
    return state;
  }

  /** 首块的消息调度：前 14 个字已折入 {@link #SHA256_STATE}，从固定常量与令牌前 7 字节推出其余各字。 */
  static long[] initWords(byte[] prefix) {
    long[] words = new long[64];
    words[14] = ((prefix[0] & 0xFFL) << 16) | ((prefix[1] & 0xFFL) << 8) | (prefix[2] & 0xFFL);
    words[15] = readBe32(prefix, 3);
    for (int index = 16; index < 30; index++) {
      long value = Integer.toUnsignedLong(SHA256_SCHEDULE[index - 16]);
      long sigma1 = sigma1(words[index - 2]);
      value += index == 16 ? sigma1 ^ SHA256_SIGMA1_ADJUSTMENT : sigma1;
      if (index - 7 >= 14) {
        value += words[index - 7];
      }
      if (index - 15 >= 14) {
        long sigma0 = sigma0(words[index - 15]);
        value += index == 29 ? sigma0 ^ SHA256_SIGMA0_ADJUSTMENT : sigma0;
      }
      words[index] = value & MASK;
    }
    words[30] = (sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14]
        + Integer.toUnsignedLong(SHA256_ADJUSTMENT) - Integer.toUnsignedLong(SHA256_ROUND_CONSTANTS[14])) & MASK;
    expandSha256Schedule(words, 31);
    return words;
  }

  private static void expandSha256Schedule(long[] words, int firstWord) {
    for (int index = firstWord; index < 64; index++) {
      long x = words[index - 2];
      long y = words[index - 15];
      long sigma1 = (x >>> 17) ^ (x << 15) ^ (x >>> 19) ^ (x << 13) ^ (x >>> 10);
      long sigma0 = (y >>> 7) ^ (y << 25) ^ (y >>> 18) ^ (y << 14) ^ (y >>> 3);
      words[index] = (sigma1 + words[index - 7] + sigma0 + words[index - 16]) & MASK;
    }
  }

  /** 标准 SHA-256 轮函数，可从指定轮次开始；从 {@link #BLOCK_CONSTANT_INDEX} 开始时使用 {@link #SHA256_BLOCK_CONSTANTS}。 */
  private static long[] sha256Rounds(long[] state, long[] words, int firstRound) {
    int[] constants = firstRound == BLOCK_CONSTANT_INDEX ? SHA256_BLOCK_CONSTANTS : SHA256_ROUND_CONSTANTS;
    long a = state[0], b = state[1], c = state[2], d = state[3];
    long e = state[4], f = state[5], g = state[6], h = state[7];
    for (int index = firstRound; index < 64; index++) {
      long t1 = h + bigSigma1(e) + ((e & f) ^ (~e & g)) + Integer.toUnsignedLong(constants[index]) + words[index];
      long t2 = bigSigma0(a) + ((a & b) ^ (a & c) ^ (b & c));
      h = g;
      g = f;
      f = e;
      e = (d + t1) & MASK;
      d = c;
      c = b;
      b = a;
      a = (t1 + t2) & MASK;
    }
    return new long[] {a, b, c, d, e, f, g, h};
  }

  private static long bigSigma0(long value) {
    return rotr32(value, 2) ^ rotr32(value, 13) ^ rotr32(value, 22);
  }

  private static long bigSigma1(long value) {
    return rotr32(value, 6) ^ rotr32(value, 11) ^ rotr32(value, 25);
  }

  /** 32 位循环右移；不能用 Long.rotateRight，回绕位必须落回低 32 位。 */
  private static long rotr32(long value, int bits) {
    return (value >>> bits) | (value << (32 - bits));
  }

  private static long sigma0(long value) {
    return ((value >>> 7) ^ (value << 25) ^ (value >>> 18) ^ (value << 14) ^ (value >>> 3)) & MASK;
  }

  private static long sigma1(long value) {
    return ((value >>> 17) ^ (value << 15) ^ (value >>> 19) ^ (value << 13) ^ (value >>> 10)) & MASK;
  }

  /** 与上游 _cs64_digest 一致，返回两个 32 位字。 */
  private static long[] cs64Digest(byte[] data, byte[] digest) {
    long keyA = readLe32(digest, 0) | 1;
    long keyB = readLe32(digest, 4) | 1;
    long[] factors = {(keyA * CS64_FACTOR) & MASK, (keyB * CS64_FACTOR) & MASK};
    long[] words = wordsLe4Even(data);
    int total = CS64_COEFFICIENTS.length + words.length;
    long[] terms = new long[total];
    long[] offsets = new long[total];
    for (int index = 0; index < CS64_COEFFICIENTS.length; index++) {
      terms[index] = (Integer.toUnsignedLong(CS64_COEFFICIENTS[index]) * factors[index % 2]) & MASK;
      offsets[index] = Integer.toUnsignedLong(CS64_OFFSETS[index]);
    }
    for (int index = 0; index < words.length; index++) {
      long word = words[index];
      boolean even = index % 2 == 0;
      long term = word * (even ? keyA : keyB);
      long offset = rol16(word) * (even ? 0xEF0569FBL : 0xC31713DBL);
      if (index == 0) {
        term += Integer.toUnsignedLong(CS64_ADJUSTMENT0) * factors[0];
        offset += Integer.toUnsignedLong(CS64_ADJUSTMENT1);
      }
      terms[CS64_COEFFICIENTS.length + index] = term & MASK;
      offsets[CS64_COEFFICIENTS.length + index] = offset & MASK;
    }
    long swapAcc = 0;
    long swapLast = 0;
    long state = 0;
    long acc = 0;
    for (int index = 0; index < total; index += 2) {
      long x = terms[index];
      long y = terms[index + 1];
      long t = rol16((offsets[index] + x) & MASK);
      long q = (t * 0x76F50F34L) & MASK;
      swapAcc += (rol16(q) * 0xC3EFEA97L + q) & MASK;
      t = rol16((offsets[index + 1] + y) & MASK);
      q = (t * 0x1881CE3CL) & MASK;
      swapLast = (rol16(q) * 0x35BD1EC9L + q) & MASK;
      swapAcc = (swapAcc + swapLast) & MASK;

      state = (state * keyA + x) & MASK;
      state = (rol16(state) * 0xCF98B111L) & MASK;
      state = (rol16(state) * 0x87085B9FL) & MASK;
      state = (rol16(state) * 0x12CEB96DL) & MASK;
      state = (rol16(state) * 0x257E1D83L) & MASK;
      acc += state;
      t = (state * keyB + y) & MASK;
      t = (rol16(t) * 0xA27416F5L) & MASK;
      t = (rol16(t) * 0xD38396FFL) & MASK;
      state = (rol16((rol16(t) * 0x7C932B89L) & MASK) * 0xBFA49F69L) & MASK;
      acc = (acc + state) & MASK;
    }
    return new long[] {swapLast ^ state, swapAcc ^ acc};
  }

  private static long rol16(long value) {
    return ((value << 16) | (value >>> 16)) & MASK;
  }

  /** 前置一个 0 字节后按小端 4 字节切分，末尾补零到偶数个字。 */
  private static long[] wordsLe4Even(byte[] data) {
    int paddedLength = data.length + 1;
    paddedLength += Math.floorMod(-paddedLength, 4);
    int count = paddedLength / 4;
    long[] words = new long[count % 2 == 1 ? count + 1 : count];
    for (int i = 0; i < count; i++) {
      long word = 0;
      for (int b = 3; b >= 0; b--) {
        int index = i * 4 + b - 1;
        word = (word << 8) | (index >= 0 && index < data.length ? data[index] & 0xFFL : 0);
      }
      words[i] = word;
    }
    return words;
  }

  private static long readBe32(byte[] bytes, int offset) {
    return ((bytes[offset] & 0xFFL) << 24) | ((bytes[offset + 1] & 0xFFL) << 16)
        | ((bytes[offset + 2] & 0xFFL) << 8) | (bytes[offset + 3] & 0xFFL);
  }

  private static void writeBe32(byte[] bytes, int offset, long value) {
    for (int i = 0; i < 4; i++) {
      bytes[offset + i] = (byte) (value >>> (8 * (3 - i)));
    }
  }

  private static long readLe32(byte[] bytes, int offset) {
    return (bytes[offset] & 0xFFL) | ((bytes[offset + 1] & 0xFFL) << 8)
        | ((bytes[offset + 2] & 0xFFL) << 16) | ((bytes[offset + 3] & 0xFFL) << 24);
  }
}
