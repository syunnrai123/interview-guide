package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.llmprovider.dto.EdgeVoiceDTO;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.TtsProtocol;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.function.Consumer;

/**
 * 按 {@code app.voice-interview.tts.protocol} 把 TTS 调用路由到对应协议实现的门面。
 * 半双工 Handler 与配置服务只依赖 {@link InterviewSpeechSynthesizer}，由本类作为唯一入口注入。
 */
@Service
@Primary
public class TtsProtocolRouter implements InterviewSpeechSynthesizer {

  private final VoiceInterviewProperties voiceInterviewProperties;
  private final OpenAiTtsService openAiTtsService;
  private final EdgeTtsService edgeTtsService;

  public TtsProtocolRouter(VoiceInterviewProperties voiceInterviewProperties,
      OpenAiTtsService openAiTtsService, EdgeTtsService edgeTtsService) {
    this.voiceInterviewProperties = voiceInterviewProperties;
    this.openAiTtsService = openAiTtsService;
    this.edgeTtsService = edgeTtsService;
  }

  /**
   * 当前生效的 TTS 接入协议。
   */
  public TtsProtocol protocol() {
    TtsProtocol protocol = voiceInterviewProperties.getTts().getProtocol();
    return protocol == null ? TtsProtocol.OPENAI : protocol;
  }

  /**
   * Edge 在线 TTS 的音色列表，供设置页在 EDGE_TTS 协议下选择音色。
   */
  public List<EdgeVoiceDTO> listEdgeVoices() {
    return edgeTtsService.listVoices();
  }

  public void reload(VoiceInterviewProperties voiceInterviewProperties) {
    openAiTtsService.reload(voiceInterviewProperties);
    edgeTtsService.reload(voiceInterviewProperties);
  }

  @Override
  public boolean synthesizeStream(String text, Consumer<byte[]> onAudio) {
    return protocol() == TtsProtocol.EDGE_TTS ? edgeTtsService.synthesizeStream(text, onAudio)
        : openAiTtsService.synthesizeStream(text, onAudio);
  }

  @Override
  public ProviderTestResult testConnection() {
    return protocol() == TtsProtocol.EDGE_TTS ? edgeTtsService.testConnection()
        : openAiTtsService.testConnection();
  }
}
