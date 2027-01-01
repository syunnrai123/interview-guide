package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.AsrProtocol;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ASR 协议路由")
class AsrProtocolRouterTest {

  @Mock
  private RealtimeAsrService realtimeAsrService;
  @Mock
  private HttpTranscriptionAsrService httpAsrService;

  private VoiceInterviewProperties properties;
  private AsrProtocolRouter router;

  @BeforeEach
  void setUp() {
    properties = new VoiceInterviewProperties();
    router = new AsrProtocolRouter(properties, realtimeAsrService, httpAsrService);
  }

  @Test
  @DisplayName("默认协议为 REALTIME_WS，调用路由到 Realtime 实现")
  void defaultsToRealtimeWebSocket() {
    assertThat(router.protocol()).isEqualTo(AsrProtocol.REALTIME_WS);
    when(realtimeAsrService.isReady("s1")).thenReturn(true);

    router.startTranscription("s1", null, null, null, null);
    router.sendAudio("s1", new byte[0]);
    assertThat(router.isReady("s1")).isTrue();
    router.restartTranscription("s1", null, null, null, null);
    router.stopTranscription("s1");

    verify(realtimeAsrService).startTranscription("s1", null, null, null, null);
    verify(realtimeAsrService).sendAudio("s1", new byte[0]);
    verify(realtimeAsrService).restartTranscription("s1", null, null, null, null);
    verify(realtimeAsrService).stopTranscription("s1");
    verify(httpAsrService, never()).startTranscription(anyString(), any(), any(), any(), any());
  }

  @Test
  @DisplayName("协议为 HTTP_TRANSCRIPTION 时调用路由到 HTTP 实现")
  void routesToHttpTranscription() {
    properties.getAsr().setProtocol(AsrProtocol.HTTP_TRANSCRIPTION);
    byte[] wav = new byte[0];
    when(httpAsrService.transcribe(wav)).thenReturn("你好");

    assertThat(router.protocol()).isEqualTo(AsrProtocol.HTTP_TRANSCRIPTION);
    router.startTranscription("s1", null, null, null, null);
    router.sendAudio("s1", wav);
    assertThat(router.transcribe(wav)).isEqualTo("你好");
    router.stopTranscription("s1");

    verify(httpAsrService).startTranscription("s1", null, null, null, null);
    verify(httpAsrService).sendAudio("s1", wav);
    verify(httpAsrService).stopTranscription("s1");
    verify(realtimeAsrService, never()).startTranscription(anyString(), any(), any(), any(), any());
  }

  @Test
  @DisplayName("重载配置时两个实现一起重载")
  void reloadsBothImplementations() {
    router.reload(properties);

    verify(realtimeAsrService).reload(properties);
    verify(httpAsrService).reload(properties);
  }

  @Test
  @DisplayName("Realtime 协议下不支持直接转写")
  void rejectsTranscribeUnderRealtimeProtocol() {
    assertThrows(UnsupportedOperationException.class, () -> router.transcribe(new byte[0]));
  }
}
