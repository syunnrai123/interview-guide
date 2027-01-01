package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.llmprovider.dto.ProviderTestResult;

/** 语音面试播放器使用 24 kHz、16 位、小端单声道 PCM。 */
public interface InterviewSpeechSynthesizer {

  byte[] synthesize(String text);

  /** 用一句固定的探针文本验证当前 TTS 配置可用，供设置页的连接测试使用。 */
  ProviderTestResult testConnection();
}
