package interview.guide.modules.voiceinterview.model;

/**
 * 半双工语音面试的 TTS 接入协议。
 * OPENAI：OpenAI /audio/speech 兼容 HTTP 端点，需要 API Key；
 * EDGE_TTS：微软 Edge 在线语音合成服务（与 rany2/edge-tts 同一上游，免 API Key），
 * 后端经 WebSocket 直连并把 MP3 解码成播放器要求的 PCM，音色名形如 zh-CN-XiaoxiaoNeural。
 */
public enum TtsProtocol {
  OPENAI,
  EDGE_TTS
}
