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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 全双工语音会话凭证签发：校验会话归属与模式，构造面试官指令，
 * 通过 {@link OpenAiRealtimeClient} 向 OpenAI Realtime 兼容端点申请短期 client secret。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RealtimeTokenService {

    private static final int MAX_HISTORY_MESSAGES = 20;
    private static final int MAX_HISTORY_CHARS = 4000;

    private final VoiceInterviewProperties voiceInterviewProperties;
    private final VoiceInterviewPromptService promptService;
    private final ResumeRepository resumeRepository;
    private final VoiceInterviewService voiceInterviewService;
    private final OpenAiRealtimeClient openAiRealtimeClient;

    /**
     * 为指定全双工语音会话签发临时凭证。
     * 长期 API Key 只在服务端使用，响应中仅返回短期 client secret 与 WebRTC SDP 交换地址。
     */
    public RealtimeTokenDTO createToken(Long userId, Long sessionId) {
        VoiceInterviewSessionEntity session = voiceInterviewService.requireOwnedSession(userId, sessionId);
        if (session.getInterviewMode() != VoiceInterviewMode.FULL_DUPLEX) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "当前会话不是全双工语音模式");
        }
        if (session.getStatus() != VoiceInterviewSessionStatus.IN_PROGRESS) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                "会话状态为 " + session.getStatus() + "，无法开始全双工语音");
        }

        VoiceInterviewProperties.RealtimeConfig config = voiceInterviewProperties.getRealtime();
        if (config == null || !config.isEnabled()) {
            throw new BusinessException(ErrorCode.VOICE_REALTIME_CONFIG_INVALID, "全双工语音模式未启用");
        }
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            throw new BusinessException(ErrorCode.VOICE_REALTIME_CONFIG_INVALID, "尚未配置全双工语音 API Key");
        }

        String instructions = buildInstructions(session);
        OpenAiRealtimeClient.ClientSecret secret =
            openAiRealtimeClient.createClientSecret(config, instructions);

        log.info("签发全双工语音临时凭证: sessionId={}, model={}, expiresAt={}",
            sessionId, config.getModel(), secret.expiresAt());

        return RealtimeTokenDTO.builder()
            .clientSecret(secret.value())
            .expiresAt(secret.expiresAt())
            .model(config.getModel())
            .voice(config.getVoice())
            .callsUrl(OpenAiRealtimeClient.v1Base(config.getBaseUrl()) + "/realtime/calls")
            .build();
    }

    private String buildInstructions(VoiceInterviewSessionEntity session) {
        String resumeText = null;
        if (session.getResumeId() != null) {
            resumeText = resumeRepository.findById(session.getResumeId())
                .map(ResumeEntity::getResumeText)
                .orElse(null);
        }

        StringBuilder instructions = new StringBuilder(promptService.generateRealtimeSystemPrompt(
            session.getSkillId(), resumeText, session.getCustomJdText()));

        List<VoiceInterviewMessageEntity> history =
            voiceInterviewService.getConversationHistory(String.valueOf(session.getId()));
        if (history == null || history.isEmpty()) {
            instructions.append("\n\n【全双工语音面试】\n")
                .append("现在面试开始，请直接以口语向候选人提出第一个问题，不要等待候选人先发言。");
        } else {
            String formattedHistory = formatHistory(history);
            if (!formattedHistory.isBlank()) {
                instructions.append("\n\n【之前的对话】\n")
                    .append(formattedHistory)
                    .append("\n\n【全双工语音面试】\n")
                    .append("请基于之前的对话继续面试，提出下一个问题或追问；不要重复已问过的完整问题，也不要复述开场白。");
            } else {
                instructions.append("\n\n【全双工语音面试】\n")
                    .append("现在面试开始，请直接以口语向候选人提出第一个问题，不要等待候选人先发言。");
            }
        }
        return instructions.toString();
    }

    private String formatHistory(List<VoiceInterviewMessageEntity> history) {
        List<String> lines = new ArrayList<>();
        int totalChars = 0;
        for (int i = history.size() - 1;
             i >= 0 && lines.size() < MAX_HISTORY_MESSAGES; i--) {
            VoiceInterviewMessageEntity message = history.get(i);
            if (message == null) {
                continue;
            }
            String line = formatHistoryMessage(message);
            if (line == null) {
                continue;
            }
            if (!lines.isEmpty() && totalChars + line.length() > MAX_HISTORY_CHARS) {
                break;
            }
            lines.add(line);
            totalChars += line.length();
        }
        Collections.reverse(lines);
        return String.join("\n", lines);
    }

    private String formatHistoryMessage(VoiceInterviewMessageEntity message) {
        StringBuilder line = new StringBuilder();
        if (message.getAiGeneratedText() != null && !message.getAiGeneratedText().isBlank()) {
            line.append("面试官：").append(message.getAiGeneratedText().trim());
        }
        if (message.getUserRecognizedText() != null && !message.getUserRecognizedText().isBlank()) {
            if (!line.isEmpty()) {
                line.append('\n');
            }
            line.append("候选人：").append(message.getUserRecognizedText().trim());
        }
        return line.isEmpty() ? null : line.toString();
    }
}
