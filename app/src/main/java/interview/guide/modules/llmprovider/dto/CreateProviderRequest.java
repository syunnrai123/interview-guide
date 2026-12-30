package interview.guide.modules.llmprovider.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 用途单选：supportsEmbedding=false 时只填 model（聊天模型）；true 时只填 embeddingModel（向量模型）。
 * supportsEmbedding 为空时按填写的模型字段推断用途；两者同时填写会被拒绝。
 */
public record CreateProviderRequest(
    @NotBlank String id,
    @NotBlank String baseUrl,
    @NotBlank String apiKey,
    String model,
    String embeddingModel,
    Integer embeddingDimensions,
    Boolean supportsEmbedding,
    Double temperature
) {
    public CreateProviderRequest(
        String id,
        String baseUrl,
        String apiKey,
        String model,
        String embeddingModel,
        Double temperature
    ) {
        this(id, baseUrl, apiKey, model, embeddingModel, null, null, temperature);
    }
}
