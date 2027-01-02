package interview.guide.modules.voiceinterview.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.ai.PromptSanitizer;
import interview.guide.modules.resume.repository.ResumeRepository;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("DashscopeLlmService 分句与日志隐私")
class DashscopeLlmServiceTest {

  @Mock
  private LlmProviderRegistry llmProviderRegistry;
  @Mock
  private VoiceInterviewPromptService promptService;
  @Mock
  private ResumeRepository resumeRepository;

  private final VoiceInterviewProperties properties = new VoiceInterviewProperties();
  private final PromptSanitizer promptSanitizer = new PromptSanitizer(mock(LlmProviderProperties.class));

  private DashscopeLlmService service;

  private ListAppender<ILoggingEvent> logAppender;
  private Logger serviceLogger;

  @BeforeEach
  void setUp() {
    service = new DashscopeLlmService(
        llmProviderRegistry, promptService, resumeRepository, properties, promptSanitizer);
    serviceLogger = (Logger) LoggerFactory.getLogger(DashscopeLlmService.class);
    logAppender = new ListAppender<>();
    logAppender.start();
    serviceLogger.addAppender(logAppender);
  }

  @AfterEach
  void tearDown() {
    serviceLogger.detachAppender(logAppender);
  }

  private String capturedLogs() {
    StringBuilder sb = new StringBuilder();
    for (ILoggingEvent event : logAppender.list) {
      sb.append(event.getFormattedMessage()).append('\n');
    }
    return sb.toString();
  }

  private ILoggingEvent findEvent(Level level, String keyword) {
    return logAppender.list.stream()
        .filter(event -> event.getLevel() == level && event.getFormattedMessage().contains(keyword))
        .findFirst()
        .orElse(null);
  }

  @Test
  @DisplayName("同步调用日志不包含用户输入与模型回答原文，只记录长度")
  void shouldNotLogUserInputOrModelReply() {
    String userInputMarker = "用户敏感标记MARKER-USER-7f3a";
    String replyMarker = "回答敏感标记MARKER-REPLY-9b2c";
    ChatClient chatClient = mock(ChatClient.class);
    ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
    ChatClient.CallResponseSpec callResponse = mock(ChatClient.CallResponseSpec.class);
    ChatResponse chatResponse = mock(ChatResponse.class);
    Generation generation = mock(Generation.class);
    when(promptService.generateSystemPromptWithContext(anyString(), isNull()))
        .thenReturn("系统提示");
    when(llmProviderRegistry.getVoiceChatClient("dashscope")).thenReturn(chatClient);
    when(chatClient.prompt()).thenReturn(requestSpec);
    when(requestSpec.system(anyString())).thenReturn(requestSpec);
    when(requestSpec.user(anyString())).thenReturn(requestSpec);
    when(requestSpec.call()).thenReturn(callResponse);
    when(callResponse.chatResponse()).thenReturn(chatResponse);
    when(chatResponse.getResult()).thenReturn(generation);
    when(generation.getOutput()).thenReturn(new AssistantMessage(replyMarker));

    VoiceInterviewSessionEntity session = new VoiceInterviewSessionEntity();
    String reply = service.chat(userInputMarker, session, List.of());

    assertThat(reply).contains(replyMarker);
    String logs = capturedLogs();
    assertThat(logs).doesNotContain(userInputMarker);
    assertThat(logs).doesNotContain(replyMarker);
    ILoggingEvent replyEvent = findEvent(Level.INFO, "replyLength");
    assertThat(replyEvent).isNotNull();
    assertThat(replyEvent.getFormattedMessage()).contains("replyLength=" + replyMarker.length());
  }

  @Nested
  @DisplayName("流式分句")
  class SentenceSplitting {

    private final ChatClient chatClient = mock(ChatClient.class);
    private final VoiceInterviewSessionEntity session = new VoiceInterviewSessionEntity();
    private final List<String> sentences = new ArrayList<>();

    private void givenStream(String... tokens) {
      ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
      ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);
      when(promptService.generateSystemPromptWithContext(anyString(), isNull())).thenReturn("系统提示");
      when(llmProviderRegistry.getVoiceChatClient("dashscope")).thenReturn(chatClient);
      when(chatClient.prompt()).thenReturn(requestSpec);
      when(requestSpec.system(anyString())).thenReturn(requestSpec);
      when(requestSpec.user(anyString())).thenReturn(requestSpec);
      when(requestSpec.stream()).thenReturn(streamSpec);
      when(streamSpec.content()).thenReturn(Flux.just(tokens));
      service.chatStreamSentences("介绍一下", null, sentences::add, session, List.of());
    }

    @Test
    @DisplayName("首句在句内停顿处提前切出，后续句子仍按句末标点切")
    void splitsFirstSentenceAtPause() {
      givenStream("好的，", "我们先从业务目标说起，", "然后讲核心模块。", "最后总结。");

      assertThat(sentences)
          .containsExactly("好的，我们先从业务目标说起，", "然后讲核心模块。", "最后总结。");
    }

    @Test
    @DisplayName("过短的停顿片段不切，等句末标点一起切出")
    void skipsTooShortPause() {
      givenStream("嗯，", "好。", "接下来请你介绍项目。");

      assertThat(sentences).containsExactly("嗯，好。", "接下来请你介绍项目。");
    }

    @Test
    @DisplayName("句内停顿切分只作用于首句")
    void pauseSplitAppliesOnlyToFirstSentence() {
      givenStream("我们先从业务目标说起，", "再讲核心模块，", "最后总结。");

      assertThat(sentences).containsExactly("我们先从业务目标说起，", "再讲核心模块，最后总结。");
    }
  }
}
