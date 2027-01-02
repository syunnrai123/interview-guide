package interview.guide.common.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.converter.CompositeResponseTextCleaner;
import org.springframework.ai.converter.MarkdownCodeBlockCleaner;
import org.springframework.ai.converter.ResponseTextCleaner;
import org.springframework.ai.converter.ThinkingTagCleaner;
import org.springframework.ai.converter.WhitespaceCleaner;
import org.springframework.core.Ordered;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结构化输出专用的响应文本清洗 advisor。
 *
 * <p>Spring AI 的 {@code StructuredOutputValidationAdvisor}（{@code spec.validateSchema()}）会直接拿
 * AssistantMessage 原文调用 {@code JsonMapper.readTree} 做 schema 校验，不经过
 * {@code BeanOutputConverter} 自带的 {@code ResponseTextCleaner}。模型一旦把 JSON 包在 Markdown 代码围栏
 * 或思考标签里，校验就会失败并反复重调模型（默认 4 轮），即使最终能解析也要多花数倍时间。
 * 本 advisor 挂在校验 advisor 内层，在响应文本被校验和转换之前先完成清洗。
 */
public final class StructuredOutputTextCleanAdvisor implements CallAdvisor {

  private static final Logger log = LoggerFactory.getLogger(StructuredOutputTextCleanAdvisor.class);

  private static final String NAME = "Structured Output Text Clean Advisor";

  /**
   * 必须同时满足两个约束，否则清洗不会生效：
   * <ul>
   *   <li>小于 {@link Ordered#LOWEST_PRECEDENCE}：等于它的 advisor 会被 Spring AI 2.1.0 的 advisor 链丢弃，
   *       该位置保留给真正执行模型调用的 {@code ChatModelCallAdvisor}。</li>
   *   <li>大于 {@code StructuredOutputValidationAdvisor} 的 order（默认 {@code Integer.MAX_VALUE - 2000}）：
   *       order 越小越靠外层，只有位于校验 advisor 内层，清洗才能发生在校验之前。</li>
   * </ul>
   */
  private static final int ORDER = Ordered.LOWEST_PRECEDENCE - 1;

  /** 与 {@code BeanOutputConverter} 默认清洗链保持一致：空白 → 思考标签 → 首尾代码围栏 → 空白。 */
  private static final ResponseTextCleaner DEFAULT_CLEANER = CompositeResponseTextCleaner.builder()
      .addCleaner(new WhitespaceCleaner())
      .addCleaner(new ThinkingTagCleaner())
      .addCleaner(new MarkdownCodeBlockCleaner())
      .addCleaner(new WhitespaceCleaner())
      .build();

  /**
   * 兜底提取正文任意位置的代码围栏块：行首的 ``` 或 ~~~（可带语言标记），到匹配的闭合围栏或文本末尾。
   * 只在文本不是以 { 或 [ 开头时使用，避免误伤 JSON 字符串内部的代码片段。
   */
  private static final Pattern FENCED_BLOCK = Pattern.compile(
      "(?s)(?:^|\\n)[ \\t]*(`{3,}|~{3,})[^\\n]*\\R(.*?)(?:\\R[ \\t]*\\1|\\z)");

  public static final StructuredOutputTextCleanAdvisor INSTANCE = new StructuredOutputTextCleanAdvisor();

  private StructuredOutputTextCleanAdvisor() {
  }

  @Override
  public String getName() {
    return NAME;
  }

  @Override
  public int getOrder() {
    return ORDER;
  }

  @Override
  public ChatClientResponse adviseCall(ChatClientRequest chatClientRequest, CallAdvisorChain callAdvisorChain) {
    ChatClientResponse response = callAdvisorChain.nextCall(chatClientRequest);
    ChatResponse chatResponse = response.chatResponse();
    if (chatResponse == null || chatResponse.getResults() == null) {
      return response;
    }

    List<Generation> cleanedGenerations = new ArrayList<>(chatResponse.getResults().size());
    boolean changed = false;
    for (Generation generation : chatResponse.getResults()) {
      Generation cleaned = cleanGeneration(generation);
      changed |= cleaned != generation;
      cleanedGenerations.add(cleaned);
    }
    if (!changed) {
      return response;
    }

    log.debug("结构化输出响应包含代码围栏或思考标签，已清洗后继续校验解析");
    ChatResponse cleanedResponse = ChatResponse.builder()
        .from(chatResponse)
        .generations(cleanedGenerations)
        .build();
    return response.mutate()
        .chatResponse(cleanedResponse)
        .build();
  }

  private Generation cleanGeneration(Generation generation) {
    AssistantMessage output = generation.getOutput();
    if (output == null) {
      return generation;
    }
    String text = output.getText();
    if (text == null || text.isBlank()) {
      return generation;
    }
    String cleaned = clean(text);
    if (Objects.equals(text, cleaned)) {
      return generation;
    }
    return new Generation(output.mutate().content(cleaned).build(), generation.getMetadata());
  }

  static String clean(String text) {
    String cleaned = DEFAULT_CLEANER.clean(text);
    if (cleaned == null || cleaned.isBlank()) {
      return cleaned;
    }
    char first = cleaned.charAt(0);
    if (first == '{' || first == '[') {
      return cleaned;
    }
    Matcher matcher = FENCED_BLOCK.matcher(cleaned);
    return matcher.find() ? matcher.group(2).trim() : cleaned;
  }
}
