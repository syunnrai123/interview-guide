package interview.guide.modules.voiceinterview.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("能量静音分段器")
class EnergyVadSegmenterTest {

  private static final int SAMPLE_RATE = 16000;
  private static final int FRAME_BYTES = SAMPLE_RATE * 2 * EnergyVadSegmenter.FRAME_MS / 1000;
  private static final float THRESHOLD = 0.02f;

  /** 静音 600ms 判为一段结束、语音不足 100ms 丢弃、单段最长 2000ms（测试输入不会撞上限） */
  private static EnergyVadSegmenter newSegmenter() {
    return new EnergyVadSegmenter(SAMPLE_RATE, THRESHOLD, 600, 100, 2000);
  }

  private static byte[] silence(int frames) {
    return new byte[frames * FRAME_BYTES];
  }

  /** 恒定幅度的方波，RMS 约为 0.2 */
  private static byte[] speech(int frames) {
    byte[] pcm = new byte[frames * FRAME_BYTES];
    short amplitude = (short) (32767 * 0.2);
    for (int i = 0; i < pcm.length / 2; i++) {
      short value = (short) ((i / 8 % 2 == 0) ? amplitude : -amplitude);
      pcm[2 * i] = (byte) (value & 0xFF);
      pcm[2 * i + 1] = (byte) ((value >> 8) & 0xFF);
    }
    return pcm;
  }

  private static byte[] concat(byte[]... parts) {
    int length = 0;
    for (byte[] part : parts) {
      length += part.length;
    }
    byte[] result = new byte[length];
    int offset = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, result, offset, part.length);
      offset += part.length;
    }
    return result;
  }

  private static boolean isSilence(byte[] pcm, int fromFrame, int frames) {
    for (int i = fromFrame * FRAME_BYTES; i < (fromFrame + frames) * FRAME_BYTES; i++) {
      if (pcm[i] != 0) {
        return false;
      }
    }
    return true;
  }

  @Test
  @DisplayName("帧能量：静音为 0，方波约等于其幅度")
  void frameEnergyMatchesAmplitude() {
    assertThat(EnergyVadSegmenter.frameEnergy(silence(1))).isZero();
    assertThat(EnergyVadSegmenter.frameEnergy(speech(1))).isCloseTo(0.2f, within(0.001f));
  }

  @Test
  @DisplayName("纯静音不产生分段")
  void silenceProducesNothing() {
    EnergyVadSegmenter segmenter = newSegmenter();

    assertThat(segmenter.accept(silence(100))).isEmpty();
    assertThat(segmenter.flush()).isNull();
  }

  @Test
  @DisplayName("语音后持续静音达到阈值即切段，并裁掉多余尾部静音")
  void emitsSegmentAfterTrailingSilence() {
    EnergyVadSegmenter segmenter = newSegmenter();

    // 20 帧语音 + 30 帧静音（达到 600ms）
    List<byte[]> segments = segmenter.accept(concat(speech(20), silence(30)));

    assertThat(segments).hasSize(1);
    byte[] segment = segments.getFirst();
    // 补足的 15 帧段首静音 + 20 帧语音 + 保留的 20 帧（400ms）尾部静音
    assertThat(segment).hasSize(55 * FRAME_BYTES);
    assertThat(isSilence(segment, 0, 15)).isTrue();
    assertThat(isSilence(segment, 15, 20)).isFalse();
    assertThat(isSilence(segment, 35, 20)).isTrue();
  }

  @Test
  @DisplayName("语音起点前保留真实的 300ms 静音作为前导，避免吞掉首字")
  void keepsPreRollBeforeSpeech() {
    EnergyVadSegmenter segmenter = newSegmenter();

    segmenter.accept(silence(50));
    List<byte[]> segments = segmenter.accept(concat(speech(20), silence(30)));

    assertThat(segments).hasSize(1);
    byte[] segment = segments.getFirst();
    // 15 帧真实前导 + 20 帧语音 + 20 帧尾部静音
    assertThat(segment).hasSize(55 * FRAME_BYTES);
    assertThat(isSilence(segment, 0, 15)).isTrue();
    assertThat(isSilence(segment, 15, 20)).isFalse();
  }

  @Test
  @DisplayName("真实前导不足 300ms 时在段首补零，保证识别模型有足够的边界静音")
  void padsLeadingSilenceWhenPreRollIsShort() {
    EnergyVadSegmenter segmenter = newSegmenter();

    // 复现真实场景：音频流开头只有 7 帧（140ms）静音就开口
    List<byte[]> segments = segmenter.accept(concat(silence(7), speech(20), silence(30)));

    assertThat(segments).hasSize(1);
    byte[] segment = segments.getFirst();
    // 8 帧补零 + 7 帧真实前导 + 20 帧语音 + 20 帧尾部静音
    assertThat(segment).hasSize(55 * FRAME_BYTES);
    assertThat(isSilence(segment, 0, 15)).isTrue();
    assertThat(isSilence(segment, 15, 20)).isFalse();
  }

  @Test
  @DisplayName("语音不足最短时长视为噪声丢弃")
  void discardsShortBurst() {
    EnergyVadSegmenter segmenter = newSegmenter();

    // 3 帧（60ms）语音 < 100ms
    assertThat(segmenter.accept(concat(speech(3), silence(30)))).isEmpty();
    assertThat(segmenter.flush()).isNull();
  }

  @Test
  @DisplayName("语音中途短暂停顿不会切成多段")
  void shortPauseDoesNotSplit() {
    EnergyVadSegmenter segmenter = newSegmenter();

    List<byte[]> segments = segmenter.accept(concat(speech(10), silence(10), speech(10), silence(30)));

    assertThat(segments).hasSize(1);
    // 15 帧段首静音 + 20 帧语音 + 10 帧中间停顿 + 20 帧尾部静音
    assertThat(segments.getFirst()).hasSize(65 * FRAME_BYTES);
  }

  @Test
  @DisplayName("持续说话超过单段上限时强制截断，截断段不按最短语音过滤")
  void forceCutsAtMaxSegmentLength() {
    // 单段上限 1000ms = 50 帧
    EnergyVadSegmenter segmenter = new EnergyVadSegmenter(SAMPLE_RATE, THRESHOLD, 600, 100, 1000);

    List<byte[]> segments = segmenter.accept(speech(60));

    // 前 50 帧（1000ms）语音被强制切出（补零不计入上限），剩余 10 帧仍在进行中
    assertThat(segments).hasSize(1);
    assertThat(segments.getFirst()).hasSize(65 * FRAME_BYTES);
    assertThat(segmenter.flush()).hasSize(25 * FRAME_BYTES);
  }

  @Test
  @DisplayName("单段上限小于最短语音时长时，强制截断的段仍会保留")
  void forcedCutIgnoresMinSpeechFilter() {
    // 上限 100ms = 5 帧，最短语音 200ms = 10 帧
    EnergyVadSegmenter segmenter = new EnergyVadSegmenter(SAMPLE_RATE, THRESHOLD, 600, 200, 100);

    List<byte[]> segments = segmenter.accept(speech(5));

    assertThat(segments).hasSize(1);
    assertThat(segments.getFirst()).hasSize(20 * FRAME_BYTES);
  }

  @Test
  @DisplayName("输入结束时强制结束进行中的段")
  void flushEndsOpenSegment() {
    EnergyVadSegmenter segmenter = newSegmenter();

    assertThat(segmenter.accept(speech(20))).isEmpty();
    assertThat(segmenter.flush()).hasSize(35 * FRAME_BYTES);
  }

  @Test
  @DisplayName("非整帧大小的输入按帧对齐，余数字节保留到下次")
  void alignsArbitraryChunkSizes() {
    EnergyVadSegmenter segmenter = newSegmenter();
    byte[] audio = concat(speech(20), silence(30));
    List<byte[]> segments = new ArrayList<>();
    // 每块 1000 字节：与 640 字节帧不对齐
    for (int offset = 0; offset < audio.length; offset += 1000) {
      segments.addAll(segmenter.accept(
          Arrays.copyOfRange(audio, offset, Math.min(audio.length, offset + 1000))));
    }

    assertThat(segments).hasSize(1);
    assertThat(segments.getFirst()).hasSize(55 * FRAME_BYTES);
  }

  @Test
  @DisplayName("空输入不产生分段")
  void emptyInputProducesNothing() {
    EnergyVadSegmenter segmenter = newSegmenter();

    assertThat(segmenter.accept(new byte[0])).isEmpty();
    assertThat(segmenter.accept(null)).isEmpty();
  }

  @Test
  @DisplayName("采样率必须为正数")
  void rejectsInvalidSampleRate() {
    assertThrows(IllegalArgumentException.class, () -> new EnergyVadSegmenter(0, THRESHOLD, 600, 100, 1000));
  }
}
