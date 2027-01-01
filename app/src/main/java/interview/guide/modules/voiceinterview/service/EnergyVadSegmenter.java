package interview.guide.modules.voiceinterview.service;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 基于 RMS 能量的语音分段器（本地 VAD），供 HTTP 整段转写使用。
 *
 * 按 20ms 帧计算 PCM16 小端单声道音频的能量，超过阈值的帧视为语音：
 * 语音起点前保证至少 300ms 静音作为前导（保留真实前导避免吞掉首字，不足时补零），
 * 语音后连续静音达到 {@code silenceDurationMs} 即判定一段结束并裁掉多余尾部静音（保留 400ms）；
 * 段内语音不足
 * {@code minSpeechMs} 视为噪声丢弃，段长达到 {@code maxSegmentMs} 强制截断，
 * 防止长时间不停顿导致单段过大。输入可按任意大小写入，内部按帧切分，余数字节保留到下次。
 *
 * 非线程安全，由调用方保证同一实例串行访问。
 */
final class EnergyVadSegmenter {

  static final int FRAME_MS = 20;
  /**
   * 段首保证的静音时长：真实前导不足时补零。识别模型需要足够的边界静音才能稳定识别首字，
   * 实测段首仅 140ms 静音时 SenseVoiceSmall 会把"我"识别成"或"
   */
  private static final int PRE_ROLL_MS = 300;
  /** 段尾保留的静音时长，其余尾部静音在切段时裁掉；与段首静音共同保证边界静音充足 */
  private static final int TAIL_SILENCE_MS = 400;

  private final int frameBytes;
  private final float energyThreshold;
  private final int silenceFrames;
  private final int minSpeechFrames;
  private final int maxSegmentFrames;
  private final int preRollFrames;
  private final int tailSilenceFrames;
  private final byte[] silentFrame;

  private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
  private final ArrayDeque<byte[]> preRoll = new ArrayDeque<>();
  private ByteArrayOutputStream segment;
  private int segmentFrames;
  private int speechFrames;
  private int trailingSilentFrames;

  EnergyVadSegmenter(int sampleRate, float energyThreshold, int silenceDurationMs,
      int minSpeechMs, int maxSegmentMs) {
    if (sampleRate <= 0) {
      throw new IllegalArgumentException("sampleRate must be positive: " + sampleRate);
    }
    this.frameBytes = Math.max(2, sampleRate * 2 * FRAME_MS / 1000);
    this.energyThreshold = energyThreshold;
    this.silenceFrames = Math.max(1, toFrames(silenceDurationMs));
    this.minSpeechFrames = Math.max(1, toFrames(minSpeechMs));
    this.maxSegmentFrames = Math.max(1, toFrames(maxSegmentMs));
    this.preRollFrames = toFrames(PRE_ROLL_MS);
    this.tailSilenceFrames = Math.min(toFrames(TAIL_SILENCE_MS), this.silenceFrames);
    this.silentFrame = new byte[this.frameBytes];
  }

  /**
   * 写入 PCM 数据，返回本次切出的语音段（可能为空列表）。
   */
  List<byte[]> accept(byte[] pcm) {
    List<byte[]> segments = new ArrayList<>();
    if (pcm == null || pcm.length == 0) {
      return segments;
    }
    pending.write(pcm, 0, pcm.length);
    byte[] buffer = pending.toByteArray();
    pending.reset();
    int offset = 0;
    while (buffer.length - offset >= frameBytes) {
      byte[] completed = acceptFrame(Arrays.copyOfRange(buffer, offset, offset + frameBytes));
      offset += frameBytes;
      if (completed != null) {
        segments.add(completed);
      }
    }
    if (buffer.length - offset > 0) {
      pending.write(buffer, offset, buffer.length - offset);
    }
    return segments;
  }

  /**
   * 输入结束时强制结束当前段；没有进行中的语音或语音过短时返回 null。
   */
  byte[] flush() {
    pending.reset();
    if (segment == null) {
      return null;
    }
    return takeSegment(Math.min(trailingSilentFrames, tailSilenceFrames), false);
  }

  private byte[] acceptFrame(byte[] frame) {
    boolean voiced = frameEnergy(frame) >= energyThreshold;
    if (segment == null) {
      if (!voiced) {
        preRoll.addLast(frame);
        while (preRoll.size() > preRollFrames) {
          preRoll.removeFirst();
        }
        return null;
      }
      segment = new ByteArrayOutputStream();
      // 补零不计入段长上限：它不是真实输入，不应挤占有效语音容量
      for (int i = preRoll.size(); i < preRollFrames; i++) {
        segment.write(silentFrame, 0, frameBytes);
      }
      int leadingFrames = 0;
      for (byte[] buffered : preRoll) {
        segment.write(buffered, 0, buffered.length);
        leadingFrames++;
      }
      preRoll.clear();
      segment.write(frame, 0, frame.length);
      segmentFrames = leadingFrames + 1;
      speechFrames = 1;
      trailingSilentFrames = 0;
      return null;
    }

    segment.write(frame, 0, frame.length);
    segmentFrames++;
    if (voiced) {
      speechFrames++;
      trailingSilentFrames = 0;
    } else {
      trailingSilentFrames++;
      if (trailingSilentFrames >= silenceFrames) {
        return takeSegment(tailSilenceFrames, false);
      }
    }
    if (segmentFrames >= maxSegmentFrames) {
      return takeSegment(0, true);
    }
    return null;
  }

  /**
   * 结束当前段。{@code keepTrailingFrames} 为保留的尾部静音帧数，其余尾部静音裁掉；
   * {@code forced} 为 true 表示因达到单段上限而截断，此时不按最短语音时长过滤。
   */
  private byte[] takeSegment(int keepTrailingFrames, boolean forced) {
    ByteArrayOutputStream current = segment;
    segment = null;
    preRoll.clear();
    // 段内语音时长不足视为噪声，丢弃；强制截断的段已达上限，不适用
    if (!forced && speechFrames < minSpeechFrames) {
      return null;
    }
    byte[] bytes = current.toByteArray();
    int dropFrames = trailingSilentFrames - keepTrailingFrames;
    if (dropFrames > 0) {
      bytes = Arrays.copyOf(bytes, bytes.length - dropFrames * frameBytes);
    }
    return bytes;
  }

  /**
   * 计算一帧的 RMS 能量，归一化到 0~1（满量程为 1）。
   */
  static float frameEnergy(byte[] frame) {
    int samples = frame.length / 2;
    if (samples == 0) {
      return 0f;
    }
    double sum = 0;
    for (int i = 0; i < samples; i++) {
      float sample = (short) ((frame[2 * i + 1] & 0xFF) << 8 | (frame[2 * i] & 0xFF)) / 32768f;
      sum += sample * sample;
    }
    return (float) Math.sqrt(sum / samples);
  }

  private static int toFrames(int millis) {
    return Math.max(0, millis / FRAME_MS);
  }
}
