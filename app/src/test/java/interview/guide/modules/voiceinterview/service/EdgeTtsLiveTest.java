package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.llmprovider.dto.EdgeVoiceDTO;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实调用微软 Edge 在线 TTS，用于上游协议或 Sec-MS-GEC 变更后的快速排查。
 * 需要网络且依赖第三方服务，默认跳过：RUN_EDGE_TTS_LIVE=true ./gradlew :app:test --tests "*EdgeTtsLiveTest"
 */
@EnabledIfEnvironmentVariable(named = "RUN_EDGE_TTS_LIVE", matches = "true")
@DisplayName("Edge TTS 真实上游连通性")
class EdgeTtsLiveTest {

  @Test
  @DisplayName("中文合成、连接测试与音色列表均可正常工作")
  void synthesizesSpeechAndListsVoices() {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    properties.getTts().setVoice("zh-CN-XiaoxiaoNeural");
    EdgeTtsService service = new EdgeTtsService(properties, new EdgeTtsDrm());

    ProviderTestResult probe = service.testConnection();
    assertThat(probe.success()).as(probe.message()).isTrue();

    byte[] pcm = service.synthesize("你好，欢迎参加今天的面试。请先简单介绍一下你自己。");
    assertThat(pcm.length).isGreaterThan(48000).isEven();
    assertThat(hasAudibleSample(pcm)).isTrue();

    List<EdgeVoiceDTO> voices = service.listVoices();
    assertThat(voices).extracting(EdgeVoiceDTO::shortName).contains("zh-CN-XiaoxiaoNeural");
    assertThat(voices).allSatisfy(voice -> assertThat(voice.locale()).isNotBlank());
  }

  @Test
  @DisplayName("OpenAI 音色名在 EDGE 协议下回退为默认中文音色")
  void fallsBackToDefaultVoice() {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    properties.getTts().setVoice("alloy");
    EdgeTtsService service = new EdgeTtsService(properties, new EdgeTtsDrm());

    assertThat(service.testConnection().success()).isTrue();
    assertThat(service.synthesize("你好")).isNotEmpty();
  }

  private static boolean hasAudibleSample(byte[] pcm) {
    for (int i = 0; i + 1 < pcm.length; i += 2) {
      short sample = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
      if (Math.abs(sample) > 1000) {
        return true;
      }
    }
    return false;
  }
}
