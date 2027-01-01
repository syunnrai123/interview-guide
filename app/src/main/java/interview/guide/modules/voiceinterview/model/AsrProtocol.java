package interview.guide.modules.voiceinterview.model;

/**
 * 半双工语音面试的 ASR 接入协议。
 * REALTIME_WS：OpenAI Realtime 兼容 WebSocket，服务端 VAD 断句并提供实时字幕；
 * HTTP_TRANSCRIPTION：OpenAI /audio/transcriptions 兼容 HTTP 端点，整段音频非流式转写，
 * 由后端本地能量 VAD 分段（适用于 SenseVoiceSmall 等不支持 Realtime 协议的模型）。
 */
public enum AsrProtocol {
  REALTIME_WS,
  HTTP_TRANSCRIPTION
}
