package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.llmprovider.dto.ProviderTestResult;

import java.io.ByteArrayOutputStream;
import java.util.function.Consumer;

/** 语音面试播放器使用 24 kHz、16 位、小端单声道 PCM。 */
public interface InterviewSpeechSynthesizer {

  /**
   * 流式合成：音频产生过程中按序回调 24 kHz 16 位小端单声道 PCM 片段，结束后返回是否完整成功。
   * 失败返回 false，此前可能已回调部分片段，由调用方决定丢弃还是续接。
   */
  boolean synthesizeStream(String text, Consumer<byte[]> onAudio);

  /** 整段合成并拼接为一个 PCM 数组；失败或无音频时返回空数组。 */
  default byte[] synthesize(String text) {
    ByteArrayOutputStream pcm = new ByteArrayOutputStream();
    return synthesizeStream(text, pcm::writeBytes) ? pcm.toByteArray() : new byte[0];
  }

  /** 用一句固定的探针文本验证当前 TTS 配置可用，供设置页的连接测试使用。 */
  ProviderTestResult testConnection();
}
