package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.AsrProtocol;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.function.Consumer;

/**
 * 按 {@code app.voice-interview.asr.protocol} 把 ASR 调用路由到对应协议实现的门面。
 * 半双工 Handler 与配置服务只依赖 {@link InterviewSpeechRecognizer}，由本类作为唯一入口注入。
 */
@Service
@Primary
public class AsrProtocolRouter implements InterviewSpeechRecognizer {

  private final VoiceInterviewProperties voiceInterviewProperties;
  private final RealtimeAsrService realtimeAsrService;
  private final HttpTranscriptionAsrService httpAsrService;

  public AsrProtocolRouter(VoiceInterviewProperties voiceInterviewProperties,
      RealtimeAsrService realtimeAsrService, HttpTranscriptionAsrService httpAsrService) {
    this.voiceInterviewProperties = voiceInterviewProperties;
    this.realtimeAsrService = realtimeAsrService;
    this.httpAsrService = httpAsrService;
  }

  /**
   * 当前生效的 ASR 接入协议。
   */
  public AsrProtocol protocol() {
    AsrProtocol protocol = voiceInterviewProperties.getAsr().getProtocol();
    return protocol == null ? AsrProtocol.REALTIME_WS : protocol;
  }

  /**
   * 对一段 WAV 音频执行同步转写，仅 HTTP_TRANSCRIPTION 协议可用。
   */
  public String transcribe(byte[] wav) {
    if (protocol() != AsrProtocol.HTTP_TRANSCRIPTION) {
      throw new UnsupportedOperationException("当前 ASR 协议不支持直接转写");
    }
    return httpAsrService.transcribe(wav);
  }

  private InterviewSpeechRecognizer target() {
    return protocol() == AsrProtocol.HTTP_TRANSCRIPTION ? httpAsrService : realtimeAsrService;
  }

  @Override
  public void reload(VoiceInterviewProperties voiceInterviewProperties) {
    realtimeAsrService.reload(voiceInterviewProperties);
    httpAsrService.reload(voiceInterviewProperties);
  }

  @Override
  public void startTranscription(String sessionId, Consumer<String> onFinal, Consumer<String> onPartial,
      Runnable onReady, Consumer<Throwable> onError) {
    target().startTranscription(sessionId, onFinal, onPartial, onReady, onError);
  }

  @Override
  public void restartTranscription(String sessionId, Consumer<String> onFinal, Consumer<String> onPartial,
      Runnable onReady, Consumer<Throwable> onError) {
    target().restartTranscription(sessionId, onFinal, onPartial, onReady, onError);
  }

  @Override
  public void sendAudio(String sessionId, byte[] audioData) {
    target().sendAudio(sessionId, audioData);
  }

  @Override
  public void stopTranscription(String sessionId) {
    target().stopTranscription(sessionId);
  }

  @Override
  public boolean isReady(String sessionId) {
    return target().isReady(sessionId);
  }
}
