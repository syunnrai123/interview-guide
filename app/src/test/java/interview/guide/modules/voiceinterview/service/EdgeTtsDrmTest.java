package interview.guide.modules.voiceinterview.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Edge TTS Sec-MS-GEC 令牌")
class EdgeTtsDrmTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** 对照向量由上游 edge-tts 7.4.3 的 edge_tts.drm 在固定时间戳下生成 */
  private static JsonNode vectors() throws IOException {
    try (InputStream in = EdgeTtsDrmTest.class.getResourceAsStream("/edge-tts/sec-ms-gec-vectors.json")) {
      return JSON.readTree(in).get("vectors");
    }
  }

  @Test
  @DisplayName("固定时间戳下的 CS64、SHA-256 与完整 v2 令牌均与上游逐位一致")
  void matchesUpstreamVectors() throws IOException {
    JsonNode vectors = vectors();
    assertThat(vectors.size()).isGreaterThan(10);
    for (JsonNode vector : vectors) {
      double timestamp = vector.get("unixTimestamp").asDouble();
      byte[] salt = vector.get("salt").asText().getBytes(StandardCharsets.US_ASCII);

      String[] hash = EdgeTtsDrm.tokenHash(salt);

      assertThat(hash[0]).as("CS64 @ %s", timestamp).isEqualTo(vector.get("cs64").asText());
      assertThat(hash[1]).as("SHA-256 @ %s", timestamp).isEqualTo(vector.get("sha256Digest").asText());
      assertThat(EdgeTtsDrm.generateSecMsGecV2(timestamp)).as("token @ %s", timestamp)
          .isEqualTo(vector.get("token").asText());
    }
  }

  @Test
  @DisplayName("盐使用浮点值的精确十进制展开，而不是最短表示")
  void saltUsesExactDecimalExpansion() throws IOException {
    JsonNode vector = vectors().get(5);
    // 上游以 :.0f 输出，该量级下与基于最短表示的格式化结果不同
    double ticks = 1.33444737e26;
    assertThat(new BigDecimal(ticks).toPlainString()).hasSize(27).startsWith("1334447370");
    assertThat(new BigDecimal(ticks).toPlainString()).isNotEqualTo(String.format(Locale.ROOT, "%.0f", ticks));
    assertThat(vector.get("salt").asText()).startsWith("1334447370");
  }

  @Test
  @DisplayName("同一 5 分钟窗口内的时间戳得到相同令牌，跨窗口则不同")
  void quantizesToFiveMinuteWindow() {
    // 1700000123.456 所在窗口为 [1700000100, 1700000400)
    String baseline = EdgeTtsDrm.generateSecMsGecV2(1700000123.456);

    assertThat(EdgeTtsDrm.generateSecMsGecV2(1700000100.0)).isEqualTo(baseline);
    assertThat(EdgeTtsDrm.generateSecMsGecV2(1700000399.999)).isEqualTo(baseline);
    assertThat(EdgeTtsDrm.generateSecMsGecV2(1700000099.999)).isNotEqualTo(baseline);
    assertThat(EdgeTtsDrm.generateSecMsGecV2(1700000400.0)).isNotEqualTo(baseline);
  }

  @Test
  @DisplayName("按当前时钟生成令牌，403 校正时钟偏差后令牌随之变化")
  void usesClockAndAppliesSkewCorrection() {
    Clock fixed = Clock.fixed(Instant.ofEpochMilli(1_735_689_600_000L), ZoneOffset.UTC);
    EdgeTtsDrm drm = new EdgeTtsDrm(fixed);
    String before = drm.generateSecMsGec();
    assertThat(before).isEqualTo(EdgeTtsDrm.generateSecMsGecV2(1735689600.0));

    // 本机时钟比服务端慢 10 分钟
    drm.handleForbidden("Wed, 01 Jan 2025 00:10:00 GMT");

    assertThat(drm.unixTimestamp()).isEqualTo(1735689600.0 + 600.0);
    assertThat(drm.generateSecMsGec()).isEqualTo(EdgeTtsDrm.generateSecMsGecV2(1735690200.0));
    assertThat(drm.generateSecMsGec()).isNotEqualTo(before);
  }

  @Test
  @DisplayName("403 但服务端时间缺失或无法解析时抛出异常")
  void rejectsUnusableServerDate() {
    EdgeTtsDrm drm = new EdgeTtsDrm(Clock.systemUTC());

    assertThatThrownBy(() -> drm.handleForbidden(null)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> drm.handleForbidden("not a date")).isInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("设备标识为 32 位大写十六进制且每次不同")
  void generatesRandomMuid() {
    EdgeTtsDrm drm = new EdgeTtsDrm(Clock.systemUTC());

    assertThat(drm.generateMuid()).hasSize(32).matches("[0-9A-F]{32}");
    assertThat(drm.generateMuid()).isNotEqualTo(drm.generateMuid());
  }

  @Test
  @DisplayName("盐不足 7 字节时拒绝计算")
  void rejectsShortSalt() {
    assertThatThrownBy(() -> EdgeTtsDrm.tokenHash("123456".getBytes(StandardCharsets.US_ASCII)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
