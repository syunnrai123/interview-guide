package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;

import java.util.function.Consumer;

/**
 * 半双工语音面试的语音识别入口（与 {@link InterviewSpeechSynthesizer} 对称）。
 * 不同接入协议各自实现，由 {@link AsrProtocolRouter} 按 {@code app.voice-interview.asr.protocol} 路由。
 */
public interface InterviewSpeechRecognizer {

  /**
   * 未配置 ASR API Key 时通过 onError 上报，上层据此停止重试并只提示一次。
   */
  final class MissingApiKeyException extends IllegalStateException {
    public MissingApiKeyException() {
      super("请先配置 ASR API Key");
    }
  }

  /**
   * 热加载配置；进行中的会话保持原配置，直到重新 start。
   */
  void reload(VoiceInterviewProperties voiceInterviewProperties);

  /**
   * 开始识别。onFinal 收到定稿片段，onPartial 收到实时字幕（协议不支持时不会调用），
   * onReady 在可接收音频时调用一次，onError 用于不可自动恢复的错误。
   *
   * @throws IllegalStateException 会话已存在
   */
  void startTranscription(String sessionId, Consumer<String> onFinal, Consumer<String> onPartial,
      Runnable onReady, Consumer<Throwable> onError);

  /**
   * 停止旧会话并重新开始，回调与首次 start 一致。
   */
  void restartTranscription(String sessionId, Consumer<String> onFinal, Consumer<String> onPartial,
      Runnable onReady, Consumer<Throwable> onError);

  /**
   * 送入 PCM 音频。
   *
   * @throws IllegalStateException 会话不存在
   */
  void sendAudio(String sessionId, byte[] audioData);

  void stopTranscription(String sessionId);

  boolean isReady(String sessionId);
}
