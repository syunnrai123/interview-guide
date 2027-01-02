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
import org.mockito.stubbing.Answer;

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
  @DisplayName("默认协议为 OPENAI，流式合成与连接测试路由到 OpenAI 实现")
  void defaultsToOpenAi() {
    when(openAiTtsService.synthesizeStream(eq("你好"), any())).thenAnswer(emitting(new byte[]{1}, true));
    when(openAiTtsService.testConnection()).thenReturn(successResult());

    assertThat(router.protocol()).isEqualTo(TtsProtocol.OPENAI);
    assertThat(router.synthesizeStream("你好", piece -> { })).isTrue();
    assertThat(router.testConnection().success()).isTrue();

    verify(openAiTtsService).testConnection();
    verify(edgeTtsService, never()).synthesizeStream(anyString(), any());
    verify(edgeTtsService, never()).testConnection();
  }

  @Test
  @DisplayName("协议为 EDGE_TTS 时调用路由到 Edge 实现")
  void routesToEdgeTts() {
    properties.getTts().setProtocol(TtsProtocol.EDGE_TTS);
    when(edgeTtsService.synthesizeStream(eq("你好"), any())).thenAnswer(emitting(new byte[]{2}, true));
    when(edgeTtsService.testConnection()).thenReturn(successResult());

    assertThat(router.protocol()).isEqualTo(TtsProtocol.EDGE_TTS);
    assertThat(router.synthesizeStream("你好", piece -> { })).isTrue();
    assertThat(router.testConnection().success()).isTrue();

    verify(edgeTtsService).synthesizeStream(eq("你好"), any());
    verify(openAiTtsService, never()).synthesizeStream(anyString(), any());
    verify(openAiTtsService, never()).testConnection();
  }

  @Test
  @DisplayName("整段合成按序拼接流式片段；流式失败时即使已有片段也返回空数组")
  void collectsPiecesOrEmptyOnFailure() {
    when(openAiTtsService.synthesizeStream(eq("你好"), any()))
        .thenAnswer(emitting(new byte[]{1, 2}, true))
        .thenAnswer(emitting(new byte[]{3}, false));

    assertThat(router.synthesize("你好")).containsExactly(1, 2);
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

  /** 模拟实现：按序回调片段并返回给定结果 */
  private static Answer<Boolean> emitting(byte[] piece, boolean result) {
    return invocation -> {
      Consumer<byte[]> onAudio = invocation.getArgument(1);
      onAudio.accept(piece);
      return result;
    };
  }
}
