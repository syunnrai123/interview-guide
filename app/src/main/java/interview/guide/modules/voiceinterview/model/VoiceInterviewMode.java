package interview.guide.modules.voiceinterview.model;

/**
 * 语音面试交互模式。
 * PIPELINE：现有的 ASR → LLM → TTS 半双工回合制链路；
 * FULL_DUPLEX：OpenAI Realtime 兼容协议的全双工语音（浏览器 WebRTC 直连）。
 */
public enum VoiceInterviewMode {
    PIPELINE,
    FULL_DUPLEX
}
