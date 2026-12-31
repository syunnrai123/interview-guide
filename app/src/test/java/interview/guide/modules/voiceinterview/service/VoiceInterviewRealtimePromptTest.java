package interview.guide.modules.voiceinterview.service;

import interview.guide.common.ai.PromptSanitizer;
import interview.guide.common.config.LlmProviderProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("全双工语音面试提示词")
class VoiceInterviewRealtimePromptTest {

    private VoiceInterviewPromptService promptService;

    @BeforeEach
    void setUp() {
        promptService = new VoiceInterviewPromptService(new PromptSanitizer(new LlmProviderProperties()));
    }

    @Test
    @DisplayName("内联 SKILL.md 角色设定并去掉 front matter，不再要求调用 Skill 工具")
    void inlinesSkillBodyWithoutFrontMatter() {
        String prompt = promptService.generateRealtimeSystemPrompt("java-backend", null, null);

        assertThat(prompt)
            .contains("你是一位 Java 后端面试官")
            .contains("【语音面试输出约束】")
            .contains("# 安全边界")
            .doesNotContain("name: java-backend")
            .doesNotContain("Skill 工具");
    }

    @Test
    @DisplayName("包含自定义 JD 与简历内容并加数据边界包裹")
    void includesCustomJdAndResume() {
        String prompt = promptService.generateRealtimeSystemPrompt(
            "java-backend", "五年 Java 后端经验", "负责支付系统开发");

        assertThat(prompt)
            .contains("【目标岗位 JD】")
            .contains("负责支付系统开发")
            .contains("【实时语音面试 - 候选人简历内容】")
            .contains("五年 Java 后端经验")
            .contains("-jd>")
            .contains("-resume>");
    }

    @Test
    @DisplayName("非法 skillId 不读取文件也不回显原始输入")
    void illegalSkillIdFallsBackToGenericRole() {
        String prompt = promptService.generateRealtimeSystemPrompt("../../etc/passwd", null, null);

        assertThat(prompt)
            .contains("你是一位技术面试官。")
            .doesNotContain("../../etc/passwd");
    }
}
