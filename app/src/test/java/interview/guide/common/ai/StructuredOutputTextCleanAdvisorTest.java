package interview.guide.common.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.StructuredOutputValidationAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.Ordered;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StructuredOutputTextCleanAdvisorTest {

  @Mock
  private CallAdvisorChain chain;

  @Nested
  @DisplayName("adviseCall 改写响应文本")
  class AdviseCall {

    @Test
    @DisplayName("围栏被剥掉，响应元数据、finishReason 与 advisor 上下文原样保留")
    void rewritesTextAndKeepsMetadata() {
      ChatClientRequest request = mock(ChatClientRequest.class);
      when(chain.nextCall(request)).thenReturn(response("```json\n{\"a\":1}\n```", "stop"));

      ChatClientResponse cleaned = StructuredOutputTextCleanAdvisor.INSTANCE.adviseCall(request, chain);

      assertThat(cleaned.chatResponse().getResult().getOutput().getText()).isEqualTo("{\"a\":1}");
      assertThat(cleaned.chatResponse().getResult().getMetadata().getFinishReason()).isEqualTo("stop");
      assertThat(cleaned.chatResponse().getMetadata().getId()).isEqualTo("resp-1");
      assertThat(cleaned.chatResponse().getMetadata().getModel()).isEqualTo("stub");
      assertThat(cleaned.context()).containsEntry("k", "v");
    }

    @Test
    @DisplayName("多个 generation 都会被清洗")
    void cleansEveryGeneration() {
      ChatClientRequest request = mock(ChatClientRequest.class);
      ChatResponse chatResponse = new ChatResponse(List.of(
          new Generation(new AssistantMessage("<think>想</think>\n```\n[1]\n```")),
          new Generation(new AssistantMessage("  {\"b\":2}  "))));
      when(chain.nextCall(request)).thenReturn(ChatClientResponse.builder().chatResponse(chatResponse).build());

      ChatClientResponse cleaned = StructuredOutputTextCleanAdvisor.INSTANCE.adviseCall(request, chain);

      assertThat(cleaned.chatResponse().getResults())
          .extracting(generation -> generation.getOutput().getText())
          .containsExactly("[1]", "{\"b\":2}");
    }

    @Test
    @DisplayName("文本无需清洗时直接返回原响应对象")
    void returnsSameInstanceWhenNothingToClean() {
      ChatClientRequest request = mock(ChatClientRequest.class);
      ChatClientResponse original = response("{\"a\":1}", "stop");
      when(chain.nextCall(request)).thenReturn(original);

      assertThat(StructuredOutputTextCleanAdvisor.INSTANCE.adviseCall(request, chain)).isSameAs(original);
    }

    @Test
    @DisplayName("响应没有 chatResponse 时原样返回且不报错")
    void toleratesMissingChatResponse() {
      ChatClientRequest request = mock(ChatClientRequest.class);
      ChatClientResponse original = ChatClientResponse.builder().build();
      when(chain.nextCall(request)).thenReturn(original);

      assertThat(StructuredOutputTextCleanAdvisor.INSTANCE.adviseCall(request, chain)).isSameAs(original);
    }

    @Test
    @DisplayName("order 落在校验 advisor 默认 order 与 LOWEST_PRECEDENCE 之间，才能位于校验内层且不被丢弃")
    void orderSitsInsideValidationAdvisor() {
      int validationOrder = StructuredOutputValidationAdvisor.builder()
          .outputJsonSchema("{}")
          .build()
          .getOrder();

      assertThat(StructuredOutputTextCleanAdvisor.INSTANCE.getOrder())
          .isGreaterThan(validationOrder)
          .isLessThan(Ordered.LOWEST_PRECEDENCE);
    }

    @Test
    @DisplayName("空文本不会触发任何改写")
    void ignoresBlankText() {
      ChatClientRequest request = mock(ChatClientRequest.class);
      ChatClientResponse original = response("   ", "stop");
      when(chain.nextCall(request)).thenReturn(original);

      assertThat(StructuredOutputTextCleanAdvisor.INSTANCE.adviseCall(request, chain)).isSameAs(original);
    }

    private ChatClientResponse response(String text, String finishReason) {
      ChatResponse chatResponse = new ChatResponse(
          List.of(new Generation(new AssistantMessage(text),
              ChatGenerationMetadata.builder().finishReason(finishReason).build())),
          ChatResponseMetadata.builder().id("resp-1").model("stub").build());
      return ChatClientResponse.builder()
          .chatResponse(chatResponse)
          .context("k", "v")
          .build();
    }
  }

  @Nested
  @DisplayName("clean 文本清洗规则")
  class Clean {

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
        "```json\n{\"a\":1}\n```",
        "```JSON\r\n{\"a\":1}\r\n```",
        "~~~\n{\"a\":1}\n~~~",
        "<think>推理</think>\n```json\n{\"a\":1}\n```",
        "结果如下：\n```json\n{\"a\":1}\n```",
        "```json\n{\"a\":1}\n```\n请查收。",
        "```json\n{\"a\":1}",
        "先给结论\n~~~json\n[1, 2]\n~~~\n完毕"
    })
    @DisplayName("各种围栏/思考标签变体都能剥出 JSON 正文")
    void stripsFences(String text) {
      assertThat(StructuredOutputTextCleanAdvisor.clean(text)).isIn("{\"a\":1}", "[1, 2]");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\n\t"})
    @DisplayName("null / 空白文本不会被改写")
    void keepsBlank(String text) {
      String cleaned = StructuredOutputTextCleanAdvisor.clean(text);
      assertThat(cleaned == null || cleaned.isBlank()).isTrue();
    }

    @Test
    @DisplayName("JSON 字符串内部的代码片段不会被误伤")
    void keepsFencesInsideJsonStrings() {
      String json = "{\"code\":\"```java\\nint a;\\n```\"}";
      assertThat(StructuredOutputTextCleanAdvisor.clean("  " + json + "  ")).isEqualTo(json);
    }

    @Test
    @DisplayName("没有围栏的普通文本只做首尾空白清理")
    void trimsOnly() {
      assertThat(StructuredOutputTextCleanAdvisor.clean("  plain  ")).isEqualTo("plain");
    }
  }
}
