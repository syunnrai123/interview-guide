package interview.guide.modules.voiceinterview.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.resume.model.ResumeEntity;
import interview.guide.modules.resume.repository.ResumeRepository;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.dto.RealtimeTokenDTO;
import interview.guide.modules.voiceinterview.model.VoiceInterviewMessageEntity;
import interview.guide.modules.voiceinterview.model.VoiceInterviewMode;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionEntity;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("全双工语音临时凭证签发")
class RealtimeTokenServiceTest {

    @Mock
    private VoiceInterviewPromptService promptService;
    @Mock
    private ResumeRepository resumeRepository;
    @Mock
    private VoiceInterviewService voiceInterviewService;
    @Mock
    private OpenAiRealtimeClient openAiRealtimeClient;

    private VoiceInterviewProperties properties;
    private RealtimeTokenService service;

    @BeforeEach
    void setUp() {
        properties = new VoiceInterviewProperties();
        properties.getRealtime().setBaseUrl("https://api.openai.com");
        properties.getRealtime().setModel("gpt-realtime");
        properties.getRealtime().setApiKey("server-key");
        properties.getRealtime().setVoice("alloy");
        properties.getRealtime().setEnabled(true);
        service = new RealtimeTokenService(
            properties, promptService, resumeRepository, voiceInterviewService, openAiRealtimeClient);
    }

    private VoiceInterviewSessionEntity session(VoiceInterviewMode mode) {
        return VoiceInterviewSessionEntity.builder()
            .id(7L)
            .skillId("java-backend")
            .status(VoiceInterviewSessionStatus.IN_PROGRESS)
            .interviewMode(mode)
            .build();
    }

    @Nested
    @DisplayName("成功签发")
    class Success {

        @Test
        @DisplayName("返回临时凭证、模型、音色与 WebRTC SDP 交换地址")
        void returnsTokenDto() {
            VoiceInterviewSessionEntity session = session(VoiceInterviewMode.FULL_DUPLEX);
            when(voiceInterviewService.requireOwnedSession(1L, 7L)).thenReturn(session);
            when(promptService.generateRealtimeSystemPrompt("java-backend", null, null))
                .thenReturn("SYSTEM_PROMPT");
            when(voiceInterviewService.getConversationHistory("7")).thenReturn(List.of());
            when(openAiRealtimeClient.createClientSecret(any(), anyString()))
                .thenReturn(new OpenAiRealtimeClient.ClientSecret("ek_abc", 1760000000L));

            RealtimeTokenDTO token = service.createToken(1L, 7L);

            assertThat(token.getClientSecret()).isEqualTo("ek_abc");
            assertThat(token.getExpiresAt()).isEqualTo(1760000000L);
            assertThat(token.getModel()).isEqualTo("gpt-realtime");
            assertThat(token.getVoice()).isEqualTo("alloy");
            assertThat(token.getCallsUrl()).isEqualTo("https://api.openai.com/v1/realtime/calls");
        }

        @Test
        @DisplayName("首次对话的指令要求模型直接提出第一个问题")
        void instructionsAskToOpenFirstQuestion() {
            VoiceInterviewSessionEntity session = session(VoiceInterviewMode.FULL_DUPLEX);
            when(voiceInterviewService.requireOwnedSession(1L, 7L)).thenReturn(session);
            when(promptService.generateRealtimeSystemPrompt("java-backend", null, null))
                .thenReturn("SYSTEM_PROMPT");
            when(voiceInterviewService.getConversationHistory("7")).thenReturn(List.of());
            when(openAiRealtimeClient.createClientSecret(any(), anyString()))
                .thenReturn(new OpenAiRealtimeClient.ClientSecret("ek_abc", 1L));

            service.createToken(1L, 7L);

            ArgumentCaptor<String> instructions = ArgumentCaptor.forClass(String.class);
            verify(openAiRealtimeClient).createClientSecret(any(), instructions.capture());
            assertThat(instructions.getValue())
                .contains("SYSTEM_PROMPT")
                .contains("【全双工语音面试】")
                .contains("提出第一个问题")
                .doesNotContain("【之前的对话】");
        }

        @Test
        @DisplayName("已有历史对话时把历史压缩进指令并要求继续面试")
        void instructionsIncludeHistory() {
            VoiceInterviewSessionEntity session = session(VoiceInterviewMode.FULL_DUPLEX);
            when(voiceInterviewService.requireOwnedSession(1L, 7L)).thenReturn(session);
            when(promptService.generateRealtimeSystemPrompt("java-backend", null, null))
                .thenReturn("SYSTEM_PROMPT");
            when(voiceInterviewService.getConversationHistory("7")).thenReturn(List.of(
                VoiceInterviewMessageEntity.builder()
                    .aiGeneratedText("请介绍一下你自己")
                    .userRecognizedText("我是一名后端工程师")
                    .build(),
                VoiceInterviewMessageEntity.builder()
                    .aiGeneratedText("说说幂等设计")
                    .build()));
            when(openAiRealtimeClient.createClientSecret(any(), anyString()))
                .thenReturn(new OpenAiRealtimeClient.ClientSecret("ek_abc", 1L));

            service.createToken(1L, 7L);

            ArgumentCaptor<String> instructions = ArgumentCaptor.forClass(String.class);
            verify(openAiRealtimeClient).createClientSecret(any(), instructions.capture());
            assertThat(instructions.getValue())
                .contains("【之前的对话】")
                .contains("面试官：请介绍一下你自己")
                .contains("候选人：我是一名后端工程师")
                .contains("面试官：说说幂等设计")
                .contains("继续面试");
        }

        @Test
        @DisplayName("加载简历文本并透传自定义 JD 构造提示词")
        void passesResumeAndCustomJdToPrompt() {
            VoiceInterviewSessionEntity session = session(VoiceInterviewMode.FULL_DUPLEX);
            session.setResumeId(5L);
            session.setCustomJdText("岗位 JD 内容");
            ResumeEntity resume = new ResumeEntity();
            resume.setResumeText("简历解析文本");
            when(voiceInterviewService.requireOwnedSession(1L, 7L)).thenReturn(session);
            when(resumeRepository.findById(5L)).thenReturn(Optional.of(resume));
            when(promptService.generateRealtimeSystemPrompt("java-backend", "简历解析文本", "岗位 JD 内容"))
                .thenReturn("SYSTEM_PROMPT");
            when(voiceInterviewService.getConversationHistory("7")).thenReturn(List.of());
            when(openAiRealtimeClient.createClientSecret(any(), anyString()))
                .thenReturn(new OpenAiRealtimeClient.ClientSecret("ek_abc", 1L));

            service.createToken(1L, 7L);

            verify(promptService).generateRealtimeSystemPrompt(
                "java-backend", "简历解析文本", "岗位 JD 内容");
        }
    }

    @Nested
    @DisplayName("校验与拒绝")
    class Validation {

        @Test
        @DisplayName("半双工会话不允许签发全双工凭证")
        void rejectsPipelineSession() {
            when(voiceInterviewService.requireOwnedSession(1L, 7L))
                .thenReturn(session(VoiceInterviewMode.PIPELINE));

            assertThatThrownBy(() -> service.createToken(1L, 7L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不是全双工语音模式");
            verify(openAiRealtimeClient, never()).createClientSecret(any(), any());
        }

        @Test
        @DisplayName("非进行中的会话不允许签发凭证")
        void rejectsNonInProgressSession() {
            VoiceInterviewSessionEntity session = session(VoiceInterviewMode.FULL_DUPLEX);
            session.setStatus(VoiceInterviewSessionStatus.PAUSED);
            when(voiceInterviewService.requireOwnedSession(1L, 7L)).thenReturn(session);

            assertThatThrownBy(() -> service.createToken(1L, 7L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("PAUSED");
            verify(openAiRealtimeClient, never()).createClientSecret(any(), any());
        }

        @Test
        @DisplayName("全双工模式被关闭时拒绝签发")
        void rejectsWhenDisabled() {
            properties.getRealtime().setEnabled(false);
            when(voiceInterviewService.requireOwnedSession(1L, 7L))
                .thenReturn(session(VoiceInterviewMode.FULL_DUPLEX));

            assertThatThrownBy(() -> service.createToken(1L, 7L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("未启用");
        }

        @Test
        @DisplayName("缺少 API Key 时拒绝签发")
        void rejectsWhenApiKeyMissing() {
            properties.getRealtime().setApiKey("");
            when(voiceInterviewService.requireOwnedSession(1L, 7L))
                .thenReturn(session(VoiceInterviewMode.FULL_DUPLEX));

            assertThatThrownBy(() -> service.createToken(1L, 7L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("尚未配置全双工语音 API Key");
        }

        @Test
        @DisplayName("会话不存在或越权时由 requireOwnedSession 抛出业务异常")
        void propagatesOwnershipFailure() {
            when(voiceInterviewService.requireOwnedSession(1L, 7L))
                .thenThrow(new BusinessException(ErrorCode.VOICE_SESSION_NOT_FOUND, "会话不存在: 7"));

            assertThatThrownBy(() -> service.createToken(1L, 7L))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                    .isEqualTo(ErrorCode.VOICE_SESSION_NOT_FOUND.getCode()));
        }
    }
}
