package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.llmprovider.dto.EdgeVoiceDTO;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.TtsProtocol;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("TTS 协议路由")
class TtsProtocolRouterTest {

  @Mock
  private OpenAiTtsService openAiTtsService;
  @Mock
  private EdgeTtsService edgeTtsService;

  private VoiceInterviewProperties properties;
  private TtsProtocolRouter router;

  @BeforeEach
  void setUp() {
    properties = new VoiceInterviewProperties();
    router = new TtsProtocolRouter(properties, openAiTtsService, edgeTtsService);
  }

  @Test
  @DisplayName("默认协议为 OPENAI，合成与连接测试路由到 OpenAI 实现")
  void defaultsToOpenAi() {
    when(openAiTtsService.synthesize("你好")).thenReturn(new byte[]{1});
    when(openAiTtsService.testConnection()).thenReturn(successResult());

    assertThat(router.protocol()).isEqualTo(TtsProtocol.OPENAI);
    assertThat(router.synthesize("你好")).containsExactly(1);
    assertThat(router.testConnection().success()).isTrue();

    verify(openAiTtsService).testConnection();
    verify(edgeTtsService, never()).synthesize(anyString());
    verify(edgeTtsService, never()).testConnection();
  }

  @Test
  @DisplayName("协议为 EDGE_TTS 时调用路由到 Edge 实现")
  void routesToEdgeTts() {
    properties.getTts().setProtocol(TtsProtocol.EDGE_TTS);
    when(edgeTtsService.synthesize("你好")).thenReturn(new byte[]{2});
    when(edgeTtsService.testConnection()).thenReturn(successResult());

    assertThat(router.protocol()).isEqualTo(TtsProtocol.EDGE_TTS);
    assertThat(router.synthesize("你好")).containsExactly(2);
    assertThat(router.testConnection().success()).isTrue();

    verify(edgeTtsService).synthesize("你好");
    verify(openAiTtsService, never()).synthesize(anyString());
    verify(openAiTtsService, never()).testConnection();
  }

  @Test
  @DisplayName("实现返回 null 时归一为空数组，避免上层 WAV 封装出错")
  void normalizesNullAudio() {
    when(openAiTtsService.synthesize("你好")).thenReturn(null);

    assertThat(router.synthesize("你好")).isEmpty();
  }

  @Test
  @DisplayName("协议未配置时按 OPENAI 处理")
  void treatsMissingProtocolAsOpenAi() {
    properties.getTts().setProtocol(null);

    assertThat(router.protocol()).isEqualTo(TtsProtocol.OPENAI);
  }

  @Test
  @DisplayName("重载配置时两个实现一起重载")
  void reloadsBothImplementations() {
    router.reload(properties);

    verify(openAiTtsService).reload(properties);
    verify(edgeTtsService).reload(properties);
  }

  @Test
  @DisplayName("音色列表委托给 Edge 实现")
  void delegatesVoiceList() {
    List<EdgeVoiceDTO> voices = List.of(
        new EdgeVoiceDTO("zh-CN-XiaoxiaoNeural", "Xiaoxiao", "Female", "zh-CN", "GA", List.of()));
    when(edgeTtsService.listVoices()).thenReturn(voices);

    assertThat(router.listEdgeVoices()).isEqualTo(voices);
  }

  private static ProviderTestResult successResult() {
    return ProviderTestResult.builder().success(true).message("ok").build();
  }
}
