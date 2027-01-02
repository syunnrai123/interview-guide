package interview.guide.common.ai;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StructuredOutputInvokerTest {

  private static final Logger log = LoggerFactory.getLogger(StructuredOutputInvokerTest.class);

  public record Answer(String name) {
  }

  private static ChatClient chatClientReplying(String text, AtomicInteger calls) {
    ChatModel model = new ChatModel() {
      @Override
      public ChatResponse call(Prompt prompt) {
        calls.incrementAndGet();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
      }
    };
    return ChatClient.builder(model).build();
  }

  private static Answer invoke(ChatClient chatClient, boolean schemaValidationEnabled) {
    StructuredOutputProperties properties = new StructuredOutputProperties();
    properties.setStructuredSchemaValidationEnabled(schemaValidationEnabled);
    return new StructuredOutputInvoker(properties, null).invoke(
        chatClient, "system", "user", new BeanOutputConverter<>(Answer.class),
        ErrorCode.INTERNAL_ERROR, "测试前缀", "结构化输出测试", log);
  }

  @Nested
  @DisplayName("模型把 JSON 包在 Markdown 代码围栏里")
  class FencedJson {

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
        "```json\n{\"name\":\"甲\"}\n```",
        "```\n{\"name\":\"甲\"}\n```",
        "```JSON\r\n{\"name\":\"甲\"}\r\n```",
        "~~~json\n{\"name\":\"甲\"}\n~~~",
        "<think>先想一下</think>\n```json\n{\"name\":\"甲\"}\n```",
        "以下是生成的结果：\n```json\n{\"name\":\"甲\"}\n```",
        "```json\n{\"name\":\"甲\"}\n```\n以上即为答案。"
    })
    @DisplayName("开启 schema 校验时一次解析成功，不触发校验 advisor 重调模型")
    void schemaValidationPassesWithoutRecalls(String text) {
      AtomicInteger calls = new AtomicInteger();
      Answer answer = invoke(chatClientReplying(text, calls), true);
      assertThat(answer.name()).isEqualTo("甲");
      assertThat(calls.get()).as("模型调用次数").isEqualTo(1);
    }

    @Test
    @DisplayName("关闭 schema 校验时，BeanOutputConverter 自身不认识的围栏也能一次解析成功")
    void withoutSchemaValidation() {
      AtomicInteger calls = new AtomicInteger();
      Answer answer = invoke(chatClientReplying("~~~json\n{\"name\":\"甲\"}\n~~~", calls), false);
      assertThat(answer.name()).isEqualTo("甲");
      assertThat(calls.get()).as("模型调用次数").isEqualTo(1);
    }
  }

  @Test
  @DisplayName("模型直接返回纯 JSON 时行为不变")
  void plainJson() {
    AtomicInteger calls = new AtomicInteger();
    Answer answer = invoke(chatClientReplying("{\"name\":\"乙\"}", calls), true);
    assertThat(answer.name()).isEqualTo("乙");
    assertThat(calls.get()).as("模型调用次数").isEqualTo(1);
  }

  @Test
  @DisplayName("围栏内不是合法 JSON 时仍按最大次数重试并抛出 BusinessException")
  void invalidJsonStillFails() {
    AtomicInteger calls = new AtomicInteger();
    ChatClient chatClient = chatClientReplying("```json\n{\"name\":}\n```", calls);
    assertThatThrownBy(() -> invoke(chatClient, true)).isInstanceOf(BusinessException.class);
    assertThat(calls.get()).as("模型调用次数").isGreaterThan(1);
  }
}
