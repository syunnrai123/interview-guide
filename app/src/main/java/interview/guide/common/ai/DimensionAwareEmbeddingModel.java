package interview.guide.common.ai;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

/**
 * 兼容不接受 OpenAI {@code dimensions} 参数的服务商（例如 SiliconFlow 的 {@code BAAI/bge-m3}
 * 只要请求里带 {@code dimensions} 就返回 400 / code 20015）。
 *
 * <p>优先使用不带 {@code dimensions} 的请求：若模型原生输出维度与配置一致，则后续一直不带；
 * 若原生输出维度与配置不一致，再带 {@code dimensions} 重试一次（用于 OpenAI text-embedding-3、
 * Qwen3-Embedding 等支持自定义维度的模型）。探测结果按实例缓存，Provider 配置变化时实例会重建。
 */
@Slf4j
public class DimensionAwareEmbeddingModel implements EmbeddingModel {

  private final String providerId;
  private final EmbeddingModel nativeModel;
  private final EmbeddingModel sizedModel;
  private final int expectedDimensions;

  // null = 尚未确定；true = 需要 dimensions 参数；false = 不带 dimensions
  private volatile Boolean requiresDimensions;

  public DimensionAwareEmbeddingModel(
      String providerId,
      EmbeddingModel nativeModel,
      EmbeddingModel sizedModel,
      int expectedDimensions) {
    this.providerId = providerId;
    this.nativeModel = nativeModel;
    this.sizedModel = sizedModel;
    this.expectedDimensions = expectedDimensions;
  }

  @Override
  public EmbeddingResponse call(EmbeddingRequest request) {
    if (Boolean.TRUE.equals(requiresDimensions)) {
      return sizedModel.call(request);
    }
    EmbeddingResponse nativeResponse = nativeModel.call(request);
    if (nativeResponse == null || nativeResponse.getResults() == null
        || nativeResponse.getResults().isEmpty()) {
      return nativeResponse;
    }
    if (Boolean.FALSE.equals(requiresDimensions) || matchesDimensions(nativeResponse)) {
      requiresDimensions = false;
      return nativeResponse;
    }
    log.warn(
        "[DimensionAwareEmbeddingModel] 原生输出 {} 维与配置的 {} 维不一致，尝试带 dimensions 重试: provider={}",
        dimensionsOf(nativeResponse), expectedDimensions, providerId);
    EmbeddingResponse sizedResponse = sizedModel.call(request);
    if (matchesDimensions(sizedResponse)) {
      requiresDimensions = true;
      return sizedResponse;
    }
    throw new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED, String.format(
        "向量模型 '%s' 原生返回 %d 维，且服务商不支持通过 dimensions 参数调整为配置的 %d 维",
        providerId, dimensionsOf(nativeResponse), expectedDimensions));
  }

  @Override
  public float[] embed(Document document) {
    EmbeddingResponse response = call(new EmbeddingRequest(
        List.of(getEmbeddingContent(document)), EmbeddingOptions.builder().build()));
    List<Embedding> results = response == null ? null : response.getResults();
    if (results == null || results.isEmpty() || results.get(0).getOutput() == null) {
      throw new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED, "向量模型未返回任何向量");
    }
    return results.get(0).getOutput();
  }

  private boolean matchesDimensions(EmbeddingResponse response) {
    List<Embedding> results = response == null ? null : response.getResults();
    if (results == null || results.isEmpty()) {
      return false;
    }
    return results.stream()
        .allMatch(result -> result.getOutput() != null && result.getOutput().length == expectedDimensions);
  }

  private int dimensionsOf(EmbeddingResponse response) {
    List<Embedding> results = response == null ? null : response.getResults();
    if (results == null || results.isEmpty() || results.get(0).getOutput() == null) {
      return 0;
    }
    return results.get(0).getOutput().length;
  }
}
