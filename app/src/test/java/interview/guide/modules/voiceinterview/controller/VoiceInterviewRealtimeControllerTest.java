package interview.guide.modules.voiceinterview.controller;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.result.Result;
import interview.guide.modules.auth.model.AccountPrincipal;
import interview.guide.modules.auth.model.AccountRole;
import interview.guide.modules.auth.model.UserAccountEntity;
import interview.guide.modules.resume.service.ResumePersistenceService;
import interview.guide.modules.voiceinterview.dto.RealtimeTokenDTO;
import interview.guide.modules.voiceinterview.dto.SaveMessageRequest;
import interview.guide.modules.voiceinterview.listener.VoiceEvaluateStreamProducer;
import interview.guide.modules.voiceinterview.model.VoiceInterviewMode;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionEntity;
import interview.guide.modules.voiceinterview.service.RealtimeTokenService;
import interview.guide.modules.voiceinterview.service.VoiceInterviewEvaluationService;
import interview.guide.modules.voiceinterview.service.VoiceInterviewService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("全双工语音接口")
class VoiceInterviewRealtimeControllerTest {

    @Mock
    private VoiceInterviewService voiceInterviewService;
    @Mock
    private VoiceInterviewEvaluationService evaluationService;
    @Mock
    private VoiceEvaluateStreamProducer voiceEvaluateStreamProducer;
    @Mock
    private ResumePersistenceService resumes;
    @Mock
    private RealtimeTokenService realtimeTokenService;

    @InjectMocks
    private VoiceInterviewController controller;

    private AccountPrincipal principal() {
        UserAccountEntity account = new UserAccountEntity();
        account.setId(1L);
        account.setUsername("tester");
        account.setRole(AccountRole.USER);
        account.setEnabled(true);
        account.setSessionVersion(0L);
        return new AccountPrincipal(account);
    }

    @Test
    @DisplayName("签发临时凭证接口返回凭证并设置 no-store")
    void createsRealtimeTokenWithNoStoreHeader() {
        RealtimeTokenDTO token = RealtimeTokenDTO.builder()
            .clientSecret("ek_123")
            .expiresAt(1760000000L)
            .model("gpt-realtime")
            .voice("alloy")
            .callsUrl("https://api.openai.com/v1/realtime/calls")
            .build();
        when(realtimeTokenService.createToken(1L, 5L)).thenReturn(token);
        MockHttpServletResponse response = new MockHttpServletResponse();

        Result<RealtimeTokenDTO> result = controller.createRealtimeToken(principal(), 5L, response);

        assertThat(result.getData().getClientSecret()).isEqualTo("ek_123");
        assertThat(result.getData().getCallsUrl())
            .isEqualTo("https://api.openai.com/v1/realtime/calls");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    @DisplayName("全双工会话保存一轮对话文本")
    void savesMessageForFullDuplexSession() {
        VoiceInterviewSessionEntity session = VoiceInterviewSessionEntity.builder()
            .id(5L)
            .interviewMode(VoiceInterviewMode.FULL_DUPLEX)
            .build();
        when(voiceInterviewService.requireOwnedSession(1L, 5L)).thenReturn(session);

        controller.saveMessage(principal(), 5L, new SaveMessageRequest("用户回答", "AI 追问"));

        verify(voiceInterviewService).saveMessage("5", "用户回答", "AI 追问");
    }

    @Test
    @DisplayName("半双工会话不允许直接保存消息")
    void rejectsSaveMessageForPipelineSession() {
        VoiceInterviewSessionEntity session = VoiceInterviewSessionEntity.builder()
            .id(5L)
            .interviewMode(VoiceInterviewMode.PIPELINE)
            .build();
        when(voiceInterviewService.requireOwnedSession(1L, 5L)).thenReturn(session);

        assertThatThrownBy(() ->
            controller.saveMessage(principal(), 5L, new SaveMessageRequest("用户回答", "AI 追问")))
            .isInstanceOf(BusinessException.class)
            .hasMessageContaining("仅全双工语音模式");
        verify(voiceInterviewService, never()).saveMessage("5", "用户回答", "AI 追问");
    }

    @Test
    @DisplayName("AI 回复为空时拒绝保存")
    void rejectsBlankAiText() {
        VoiceInterviewSessionEntity session = VoiceInterviewSessionEntity.builder()
            .id(5L)
            .interviewMode(VoiceInterviewMode.FULL_DUPLEX)
            .build();
        when(voiceInterviewService.requireOwnedSession(1L, 5L)).thenReturn(session);

        assertThatThrownBy(() ->
            controller.saveMessage(principal(), 5L, new SaveMessageRequest("用户回答", "   ")))
            .isInstanceOf(BusinessException.class)
            .satisfies(error -> assertThat(((BusinessException) error).getCode())
                .isEqualTo(ErrorCode.BAD_REQUEST.getCode()));
        verify(voiceInterviewService, never()).saveMessage("5", "用户回答", "   ");
    }
}
