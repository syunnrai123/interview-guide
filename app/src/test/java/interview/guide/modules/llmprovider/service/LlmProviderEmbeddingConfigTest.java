package interview.guide.modules.llmprovider.service;

import com.sun.net.httpserver.HttpServer;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.exception.BusinessException;
import interview.guide.modules.llmprovider.dto.CreateProviderRequest;
import interview.guide.modules.llmprovider.dto.DefaultProviderDTO;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.UpdateProviderRequest;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.LlmProviderEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("向量配置不能按模型系列名称误判能力")
class LlmProviderEmbeddingConfigTest {

  private static final String BASE_URL = "https://example.com/v1";

  private final LlmProviderProperties properties = new LlmProviderProperties();
  private final LlmProviderRegistry registry = mock(LlmProviderRegistry.class);
  private final LlmProviderRepository providers = mock(LlmProviderRepository.class);
  private final LlmGlobalSettingRepository settings = mock(LlmGlobalSettingRepository.class);
  private final ApiKeyEncryptionService encryption = mock(ApiKeyEncryptionService.class);
  private LlmProviderConfigService service;

  @BeforeEach
  void setUp() {
    when(settings.lockSettings()).thenReturn(Optional.of(new LlmGlobalSettingEntity()));
    service = new LlmProviderConfigService(properties, registry, providers, settings,
        encryption, new VoiceInterviewProperties(), null, null);
  }

  @ParameterizedTest
  @ValueSource(strings = {"qwen3-embedding-0.6b", "Qwen/Qwen3-Embedding-8B", "glm-vector-deployment"})
  @DisplayName("创建向量用途配置保留向量模型名及自定义部署别名，且不再要求聊天模型")
  void createEmbeddingProvider(String model) {
    when(encryption.encrypt("test-key"))
        .thenReturn(new ApiKeyEncryptionService.EncryptedValue("nonce", "ciphertext"));

    service.createProvider(request(model));

    ArgumentCaptor<LlmProviderEntity> saved = ArgumentCaptor.forClass(LlmProviderEntity.class);
    verify(providers).save(saved.capture());
    assertThat(saved.getValue().getEmbeddingModel()).isEqualTo(model);
    assertThat(saved.getValue().getModel()).isNull();
    assertThat(saved.getValue().getEmbeddingDimensions()).isEqualTo(1024);
    assertThat(saved.getValue().isSupportsEmbedding()).isTrue();
    verify(registry).reload();
  }

  @Test
  @DisplayName("创建向量用途配置时未显式给出用途标志，按向量模型推断")
  void createEmbeddingProviderInfersPurpose() {
    when(encryption.encrypt("test-key"))
        .thenReturn(new ApiKeyEncryptionService.EncryptedValue("nonce", "ciphertext"));

    service.createProvider(new CreateProviderRequest(
        "BAAI/bge-m3", BASE_URL, "test-key", null, "BAAI/bge-m3", null, null, null));

    ArgumentCaptor<LlmProviderEntity> saved = ArgumentCaptor.forClass(LlmProviderEntity.class);
    verify(providers).save(saved.capture());
    assertThat(saved.getValue().isSupportsEmbedding()).isTrue();
    assertThat(saved.getValue().getModel()).isNull();
    assertThat(saved.getValue().getEmbeddingDimensions()).isEqualTo(1024);
  }

  @Test
  @DisplayName("创建聊天用途配置不要求任何向量字段")
  void createChatOnlyProvider() {
    when(encryption.encrypt("test-key"))
        .thenReturn(new ApiKeyEncryptionService.EncryptedValue("nonce", "ciphertext"));

    service.createProvider(new CreateProviderRequest(
        "qwen", BASE_URL, "test-key", "qwen3.8-flash", null, null, null, null));

    ArgumentCaptor<LlmProviderEntity> saved = ArgumentCaptor.forClass(LlmProviderEntity.class);
    verify(providers).save(saved.capture());
    assertThat(saved.getValue().getModel()).isEqualTo("qwen3.8-flash");
    assertThat(saved.getValue().getEmbeddingModel()).isNull();
    assertThat(saved.getValue().getEmbeddingDimensions()).isNull();
    assertThat(saved.getValue().isSupportsEmbedding()).isFalse();
  }

  @Test
  @DisplayName("同一条配置不能同时填写聊天模型与向量模型")
  void rejectProviderCarryingBothModels() {
    assertThatThrownBy(() -> service.createProvider(new CreateProviderRequest(
            "probe", BASE_URL, "test-key", "chat-model", "BAAI/bge-m3", 1024, null, null)))
        .isInstanceOf(BusinessException.class).hasMessageContaining("只承担一种功能");
    verify(providers, never()).save(any());
  }

  @Test
  @DisplayName("同一个模型名不能在同一条配置里既当聊天又当向量")
  void rejectSameModelInBothFields() {
    assertThatThrownBy(() -> service.createProvider(new CreateProviderRequest(
            "BAAI/bge-m3", BASE_URL, "test-key", "BAAI/bge-m3", "BAAI/bge-m3", 1024, true, null)))
        .isInstanceOf(BusinessException.class).hasMessageContaining("只承担一种功能");
    verify(providers, never()).save(any());
  }

  @Test
  @DisplayName("聊天用途配置缺少聊天模型时拒绝保存")
  void rejectChatProviderWithoutModel() {
    assertThatThrownBy(() -> service.createProvider(new CreateProviderRequest(
            "probe", BASE_URL, "test-key", null, null, null, false, null)))
        .isInstanceOf(BusinessException.class).hasMessageContaining("聊天用途的 Provider 必须填写 model");
    verify(providers, never()).save(any());
  }

  @Test
  @DisplayName("更新已有配置允许同系列向量模型")
  void updateEmbeddingProvider() {
    LlmProviderEntity provider = provider(true, "text-embedding-v3");
    when(providers.findById("probe")).thenReturn(Optional.of(provider));

    service.updateProvider("probe",
        new UpdateProviderRequest(null, null, null, "qwen3-embedding-0.6b", 1024, true, null));

    verify(providers).save(provider);
    assertThat(provider.getEmbeddingModel()).isEqualTo("qwen3-embedding-0.6b");
    verify(registry).reload();
  }

  @Test
  @DisplayName("更新时切换用途：聊天改向量后清空聊天模型")
  void switchPurposeFromChatToEmbedding() {
    LlmProviderEntity provider = provider(false, null);
    provider.setModel("qwen3.8-flash");
    when(providers.findById("probe")).thenReturn(Optional.of(provider));

    service.updateProvider("probe",
        new UpdateProviderRequest(null, null, "", "BAAI/bge-m3", 1024, true, null));

    assertThat(provider.getModel()).isNull();
    assertThat(provider.getEmbeddingModel()).isEqualTo("BAAI/bge-m3");
    assertThat(provider.getEmbeddingDimensions()).isEqualTo(1024);
    assertThat(provider.isSupportsEmbedding()).isTrue();
  }

  @Test
  @DisplayName("更新时切换用途：向量改聊天后清空向量模型")
  void switchPurposeFromEmbeddingToChat() {
    LlmProviderEntity provider = provider(true, "text-embedding-v3");
    when(providers.findById("probe")).thenReturn(Optional.of(provider));

    service.updateProvider("probe",
        new UpdateProviderRequest(null, null, "qwen3.8-flash", "", null, false, null));

    assertThat(provider.getModel()).isEqualTo("qwen3.8-flash");
    assertThat(provider.getEmbeddingModel()).isNull();
    assertThat(provider.getEmbeddingDimensions()).isNull();
    assertThat(provider.isSupportsEmbedding()).isFalse();
  }

  @Test
  @DisplayName("更新时同样拒绝同时填写两种模型")
  void updateRejectsBothModels() {
    LlmProviderEntity provider = provider(false, null);
    provider.setModel("qwen3.8-flash");
    when(providers.findById("probe")).thenReturn(Optional.of(provider));

    assertThatThrownBy(() -> service.updateProvider("probe",
            new UpdateProviderRequest(null, null, "qwen3.8-flash", "BAAI/bge-m3", 1024, true, null)))
        .isInstanceOf(BusinessException.class).hasMessageContaining("只承担一种功能");
    verify(providers, never()).save(any());
  }

  @Test
  @DisplayName("向量用途的 Provider 不能设为默认聊天服务")
  void rejectEmbeddingProviderAsDefaultChat() {
    when(providers.findById("probe")).thenReturn(Optional.of(provider(true, "BAAI/bge-m3")));

    assertThatThrownBy(() -> service.updateDefaultProvider(new DefaultProviderDTO("probe")))
        .isInstanceOf(BusinessException.class).hasMessageContaining("不能作为默认聊天服务");
    verify(settings, never()).save(any());
  }

  @Test
  @DisplayName("同系列向量模型可以设为默认向量服务")
  void selectDefaultEmbeddingProvider() {
    when(providers.findById("probe"))
        .thenReturn(Optional.of(provider(true, "qwen3-embedding-0.6b")));
    LlmGlobalSettingEntity setting = LlmGlobalSettingEntity.builder().id(1L).build();
    when(settings.lockSettings()).thenReturn(Optional.of(setting));

    service.updateDefaultEmbeddingProvider(new DefaultProviderDTO(null, "probe"));

    verify(settings).save(setting);
    assertThat(setting.getPendingEmbeddingProvider()).isEqualTo("probe");
    assertThat(setting.getDefaultEmbeddingProviderId()).isNull();
  }

  @Test
  @DisplayName("已有索引时拒绝原地替换活动向量模型")
  void protectsActiveEmbeddingConfiguration() {
    when(settings.lockSettings()).thenReturn(Optional.of(LlmGlobalSettingEntity.builder()
        .defaultEmbeddingProviderId("probe").build()));
    when(settings.hasIndexedChunks()).thenReturn(true);
    when(providers.findById("probe")).thenReturn(Optional.of(provider(true, "original")));
    assertThatThrownBy(() -> service.updateProvider("probe",
        new UpdateProviderRequest(null, null, null, "another", 1024, true, null)))
        .isInstanceOf(BusinessException.class).hasMessageContaining("重建");
    verify(providers, never()).save(any());
  }

  @Test
  @DisplayName("开启向量能力时仍拒绝空模型名")
  void rejectMissingEmbeddingModel() {
    assertThatThrownBy(() -> service.createProvider(request("  ")))
        .isInstanceOf(BusinessException.class).hasMessageContaining("embeddingModel");
    verify(providers, never()).save(any());
  }

  @Test
  @DisplayName("向量维度仍必须为正整数")
  void rejectInvalidEmbeddingDimensions() {
    properties.setEmbeddingDimensions(0);
    CreateProviderRequest request = new CreateProviderRequest("probe", BASE_URL,
        "test-key", null, "qwen3-embedding-0.6b", null, true, null);
    assertThatThrownBy(() -> service.createProvider(request))
        .isInstanceOf(BusinessException.class).hasMessageContaining("向量维度必须为正整数");
    verify(providers, never()).save(any());
  }

  @Test
  @DisplayName("未启用向量能力的服务仍不能设为默认向量服务")
  void rejectDisabledEmbeddingProvider() {
    when(providers.findById("probe"))
        .thenReturn(Optional.of(provider(false, "qwen3-embedding-0.6b")));
    assertThatThrownBy(() -> service.updateDefaultEmbeddingProvider(new DefaultProviderDTO(null, "probe")))
        .isInstanceOf(BusinessException.class).hasMessageContaining("不支持 Embedding");
    verify(settings, never()).save(any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @DisplayName("失败目标可修改模型并重试，运行中的重建保护目标配置")
  void editPendingTarget(boolean failed) {
    var setting = LlmGlobalSettingEntity.builder().defaultEmbeddingProviderId("old")
        .pendingEmbeddingProvider("probe").embeddingRebuildFailed(failed).build();
    when(settings.lockSettings()).thenReturn(Optional.of(setting));
    var target = provider(true, "wrong-model");
    when(providers.findById("probe")).thenReturn(Optional.of(target));
    var update = new UpdateProviderRequest(null, null, null, "correct-model", 1024, true, null);
    if (failed) {
      service.updateProvider("probe", update);
      assertThat(target.getEmbeddingModel()).isEqualTo("correct-model");
      service.updateDefaultEmbeddingProvider(new DefaultProviderDTO(null, "probe"));
      assertThat(setting.isEmbeddingRebuildFailed()).isFalse();
    } else {
      assertThatThrownBy(() -> service.updateProvider("probe", update)).isInstanceOf(BusinessException.class);
      assertThat(target.getEmbeddingModel()).isEqualTo("wrong-model");
    }
    assertThat(setting.getDefaultEmbeddingProviderId()).isEqualTo("old");
    assertThat(setting.getPendingEmbeddingProvider()).isEqualTo("probe");
  }

  @Nested
  @DisplayName("测试连接按用途选择端点")
  class ConnectivityTest {

    private HttpServer server;
    private final List<String> paths = new ArrayList<>();
    private final List<String> bodies = new ArrayList<>();
    // 不带 dimensions 时返回的维度；带 dimensions 时返回 sizedEmbeddingDimensions（默认与 native 相同）
    private int nativeEmbeddingDimensions = 1024;
    private int sizedEmbeddingDimensions = -1;
    private int chatStatus = 200;
    private int embeddingStatus = 200;
    private int sizedEmbeddingStatus = 200;
    private LlmProviderConfigService service;

    @BeforeEach
    void startServer() throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", exchange -> {
        String path = exchange.getRequestURI().getPath();
        String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        paths.add(path);
        bodies.add(requestBody);
        boolean embedding = path.endsWith("/embeddings");
        boolean sized = requestBody.contains("\"dimensions\"");
        int status = embedding ? (sized ? sizedEmbeddingStatus : embeddingStatus) : chatStatus;
        String body;
        if (embedding) {
          int dimensions = sized
              ? (sizedEmbeddingDimensions > 0 ? sizedEmbeddingDimensions : nativeEmbeddingDimensions)
              : nativeEmbeddingDimensions;
          body = "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":["
              + String.join(",", Collections.nCopies(dimensions, "0.01")) + "]}],\"model\":\"probe\"}";
        } else {
          body = "{\"id\":\"chatcmpl-test\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,"
              + "\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";
        }
        if (status != 200) {
          body = "{\"message\":\"Model does not exist\",\"type\":\"invalid_request_error\"}";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
          output.write(bytes);
        }
      });
      server.start();
      service = new LlmProviderConfigService(properties, registry, providers, settings,
          encryption, new VoiceInterviewProperties(), null, null);
      when(encryption.decrypt(any(), any())).thenReturn("test-key");
    }

    @AfterEach
    void stopServer() {
      server.stop(0);
    }

    private String baseUrl() {
      return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private void stub(String id, boolean embeddingPurpose, String model, Integer dimensions) {
      LlmProviderEntity entity = LlmProviderEntity.builder().id(id).enabled(true)
          .baseUrl(baseUrl()).apiKeyNonce("nonce").apiKeyCiphertext("ciphertext")
          .supportsEmbedding(embeddingPurpose).embeddingDimensions(dimensions).build();
      if (embeddingPurpose) {
        entity.setEmbeddingModel(model);
      } else {
        entity.setModel(model);
      }
      when(providers.findById(id)).thenReturn(Optional.of(entity));
    }

    @Test
    @DisplayName("向量用途只请求 embeddings，且默认不携带 dimensions")
    void embeddingProviderCallsEmbeddingsEndpoint() {
      stub("BAAI/bge-m3", true, "BAAI/bge-m3", 1024);

      ProviderTestResult result = service.testProvider("BAAI/bge-m3");

      assertThat(result.success()).isTrue();
      assertThat(result.dimensions()).isEqualTo(1024);
      assertThat(result.model()).isEqualTo("BAAI/bge-m3");
      assertThat(result.message()).contains("向量模型 BAAI/bge-m3 可用").contains("1024 维")
          .doesNotContain("dimensions");
      assertThat(paths).containsExactly("/v1/embeddings");
      assertThat(bodies).singleElement().asString()
          .contains("\"model\":\"BAAI/bge-m3\"").contains("\"input\"").doesNotContain("dimensions");
    }

    @Test
    @DisplayName("原生维度与配置不一致时带 dimensions 重试并报告调整结果")
    void embeddingProviderRetriesWithDimensionsWhenNativeDimensionDiffers() {
      stub("qwen-embedding", true, "Qwen/Qwen3-Embedding-0.6B", 1024);
      nativeEmbeddingDimensions = 8;
      sizedEmbeddingDimensions = 1024;

      ProviderTestResult result = service.testProvider("qwen-embedding");

      assertThat(result.success()).isTrue();
      assertThat(result.dimensions()).isEqualTo(1024);
      assertThat(result.message()).contains("已通过 dimensions 参数调整");
      assertThat(paths).containsExactly("/v1/embeddings", "/v1/embeddings");
      assertThat(bodies.get(0)).doesNotContain("dimensions");
      assertThat(bodies.get(1)).contains("\"dimensions\":1024");
    }

    @Test
    @DisplayName("服务商忽略 dimensions 参数时测试失败并提示更换模型")
    void embeddingProviderFailsWhenDimensionsIgnored() {
      stub("BAAI/bge-m3", true, "BAAI/bge-m3", 1024);
      nativeEmbeddingDimensions = 8;
      sizedEmbeddingDimensions = 8;

      ProviderTestResult result = service.testProvider("BAAI/bge-m3");

      assertThat(result.success()).isFalse();
      assertThat(result.dimensions()).isEqualTo(8);
      assertThat(result.message()).contains("返回 8 维").contains("与配置的 1024 维不一致")
          .contains("未按 dimensions 参数调整");
      assertThat(paths).containsExactly("/v1/embeddings", "/v1/embeddings");
    }

    @Test
    @DisplayName("服务商拒绝 dimensions 参数时给出明确提示")
    void embeddingProviderFailsWhenDimensionsRejected() {
      stub("BAAI/bge-m3", true, "BAAI/bge-m3", 1024);
      nativeEmbeddingDimensions = 8;
      sizedEmbeddingStatus = 400;

      ProviderTestResult result = service.testProvider("BAAI/bge-m3");

      assertThat(result.success()).isFalse();
      assertThat(result.dimensions()).isEqualTo(8);
      assertThat(result.message()).contains("原生返回 8 维").contains("服务商不接受 dimensions 参数")
          .contains("HTTP 400");
      assertThat(paths).containsExactly("/v1/embeddings", "/v1/embeddings");
    }

    @Test
    @DisplayName("向量模型被上游拒绝时保留原始错误并提示检查模型类型")
    void embeddingProviderUpstreamRejectionKeepsMessage() {
      stub("BAAI/bge-m3", true, "BAAI/bge-m3", 1024);
      embeddingStatus = 400;

      ProviderTestResult result = service.testProvider("BAAI/bge-m3");

      assertThat(result.success()).isFalse();
      assertThat(result.message()).contains("HTTP 400").contains("Model does not exist").contains("/embeddings");
      assertThat(paths).containsExactly("/v1/embeddings");
    }

    @Test
    @DisplayName("聊天用途只请求 chat/completions，不会触碰 embeddings")
    void chatProviderCallsChatEndpointOnly() {
      stub("qwen", false, "qwen3.8-flash", null);

      ProviderTestResult result = service.testProvider("qwen");

      assertThat(result.success()).isTrue();
      assertThat(result.dimensions()).isNull();
      assertThat(paths).containsExactly("/v1/chat/completions");
    }

    @Test
    @DisplayName("聊天模型被上游拒绝时提示可能是向量模型")
    void chatProviderUpstreamRejectionHintsEmbeddingPurpose() {
      stub("qwen", false, "qwen3.8-flash", null);
      chatStatus = 400;

      ProviderTestResult result = service.testProvider("qwen");

      assertThat(result.success()).isFalse();
      assertThat(result.message()).contains("HTTP 400").contains("Model does not exist").contains("「向量」");
      assertThat(paths).containsExactly("/v1/chat/completions");
    }
  }

  private CreateProviderRequest request(String model) {
    return new CreateProviderRequest("probe", BASE_URL, "test-key",
        null, model, 1024, true, null);
  }

  private LlmProviderEntity provider(boolean supportsEmbedding, String model) {
    return LlmProviderEntity.builder().id("probe").enabled(true)
        .supportsEmbedding(supportsEmbedding).embeddingModel(model).embeddingDimensions(1024).build();
  }
}
