package interview.guide.common.ai;

import interview.guide.common.exception.BusinessException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("向量维度自适应：不接受 dimensions 的服务商也能用")
class DimensionAwareEmbeddingModelTest {

  private final EmbeddingModel nativeModel = mock(EmbeddingModel.class);
  private final EmbeddingModel sizedModel = mock(EmbeddingModel.class);
  private final DimensionAwareEmbeddingModel model =
      new DimensionAwareEmbeddingModel("probe", nativeModel, sizedModel, 4);

  @Test
  @DisplayName("原生输出维度匹配时只用不带 dimensions 的模型，后续调用不再探测")
  void usesNativeModelWhenDimensionMatches() {
    when(nativeModel.call(any())).thenReturn(vector(4));

    model.call(request());
    model.call(request());

    verify(nativeModel, times(2)).call(any());
    verify(sizedModel, never()).call(any());
  }

  @Test
  @DisplayName("原生维度不匹配时改用带 dimensions 的模型，并在后续调用中保持")
  void switchesToSizedModelWhenNativeDimensionDiffers() {
    when(nativeModel.call(any())).thenReturn(vector(8));
    when(sizedModel.call(any())).thenReturn(vector(4));

    EmbeddingResponse first = model.call(request());
    EmbeddingResponse second = model.call(request());

    assertThat(first.getResults().get(0).getOutput()).hasSize(4);
    assertThat(second.getResults().get(0).getOutput()).hasSize(4);
    verify(nativeModel, times(1)).call(any());
    verify(sizedModel, times(2)).call(any());
  }

  @Test
  @DisplayName("服务商不支持 dimensions 且原生维度不符时抛出明确错误")
  void throwsWhenDimensionsCannotBeAdjusted() {
    when(nativeModel.call(any())).thenReturn(vector(8));
    when(sizedModel.call(any())).thenReturn(vector(8));

    assertThatThrownBy(() -> model.call(request()))
        .isInstanceOf(BusinessException.class)
        .hasMessageContaining("原生返回 8 维")
        .hasMessageContaining("配置的 4 维");
  }

  @Test
  @DisplayName("embed(Document) 走同一套维度回退逻辑")
  void embedDocumentUsesFallback() {
    when(nativeModel.call(any())).thenReturn(vector(8));
    when(sizedModel.call(any())).thenReturn(vector(4));

    float[] output = model.embed(new Document("hello"));

    assertThat(output).hasSize(4);
    verify(sizedModel).call(any());
  }

  @Test
  @DisplayName("批量结果中任一向量维度不符即触发回退")
  void retriesWhenAnyBatchVectorDiffers() {
    EmbeddingResponse nativeBatch = new EmbeddingResponse(List.of(
        new Embedding(new float[4], 0), new Embedding(new float[8], 1)));
    when(nativeModel.call(any())).thenReturn(nativeBatch);
    when(sizedModel.call(any())).thenReturn(new EmbeddingResponse(List.of(
        new Embedding(new float[4], 0), new Embedding(new float[4], 1))));

    EmbeddingResponse response = model.call(request());

    assertThat(response.getResults()).allSatisfy(result -> assertThat(result.getOutput()).hasSize(4));
    verify(sizedModel).call(any());
  }

  @Test
  @DisplayName("响应为空时直接返回，不误触发回退")
  void returnsEmptyResponseWithoutFallback() {
    when(nativeModel.call(any())).thenReturn(new EmbeddingResponse(List.of()));

    EmbeddingResponse response = model.call(request());

    assertThat(response.getResults()).isEmpty();
    verify(sizedModel, never()).call(any());
  }

  private static EmbeddingRequest request() {
    return new EmbeddingRequest(List.of("hello"), EmbeddingOptions.builder().build());
  }

  private static EmbeddingResponse vector(int dimensions) {
    return new EmbeddingResponse(List.of(new Embedding(new float[dimensions], 0)));
  }
}
