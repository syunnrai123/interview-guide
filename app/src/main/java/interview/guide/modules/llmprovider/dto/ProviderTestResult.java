package interview.guide.modules.llmprovider.dto;

import lombok.Builder;

/** dimensions 仅在向量用途测试成功时返回，表示模型实际输出的向量维度。 */
@Builder
public record ProviderTestResult(
    boolean success,
    String message,
    String model,
    Integer dimensions
) {}
