package interview.guide.modules.llmprovider.service;

import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.config.LlmProviderProperties.ProviderConfig;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.LlmProviderEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("LlmProviderBootstrapService 启动播种")
class LlmProviderBootstrapServiceTest {

  private final LlmProviderProperties properties = new LlmProviderProperties();
  private final LlmProviderRepository providers = mock(LlmProviderRepository.class);
  private final LlmGlobalSettingRepository settings = mock(LlmGlobalSettingRepository.class);
  private final ApiKeyEncryptionService encryption = mock(ApiKeyEncryptionService.class);
  private final List<LlmProviderEntity> saved = new ArrayList<>();
  private final LlmProviderBootstrapService service =
      new LlmProviderBootstrapService(properties, providers, settings, encryption);

  @BeforeEach
  void setUp() {
    when(providers.count()).thenReturn(0L);
    when(providers.save(any())).thenAnswer(invocation -> {
      saved.add(invocation.getArgument(0));
      return invocation.getArgument(0);
    });
    when(providers.findAll()).thenAnswer(invocation -> List.copyOf(saved));
    when(providers.findById(any())).thenAnswer(invocation -> saved.stream()
        .filter(entity -> entity.getId().equals(invocation.getArgument(0)))
        .findFirst());
    when(encryption.encrypt(any()))
        .thenReturn(new ApiKeyEncryptionService.EncryptedValue("nonce", "ciphertext"));
  }

  @Test
  @DisplayName("配置同时声明聊天与向量模型时拆成两条单用途记录，默认向量服务指向新记录")
  void splitsDualModelSeed() {
    ProviderConfig dashscope = config("https://dashscope.example/v1", "qwen3.8-flash",
        "qwen3.7-text-embedding", true);
    properties.setProviders(new LinkedHashMap<>(Map.of("dashscope", dashscope)));
    properties.setDefaultProvider("dashscope");
    // 旧配置里默认向量服务仍然指向同一条记录
    properties.setDefaultEmbeddingProvider("dashscope");

    service.seedProvidersIfNecessary();

    assertThat(saved).extracting(LlmProviderEntity::getId).containsExactly("dashscope", "dashscope-embedding");
    LlmProviderEntity chat = saved.get(0);
    assertThat(chat.getModel()).isEqualTo("qwen3.8-flash");
    assertThat(chat.getEmbeddingModel()).isNull();
    assertThat(chat.getEmbeddingDimensions()).isNull();
    assertThat(chat.isSupportsEmbedding()).isFalse();
    LlmProviderEntity embedding = saved.get(1);
    assertThat(embedding.getModel()).isNull();
    assertThat(embedding.getEmbeddingModel()).isEqualTo("qwen3.7-text-embedding");
    assertThat(embedding.getEmbeddingDimensions()).isEqualTo(1024);
    assertThat(embedding.isSupportsEmbedding()).isTrue();
    assertThat(embedding.getBaseUrl()).isEqualTo(chat.getBaseUrl());
    assertThat(embedding.isBuiltin()).isTrue();

    ArgumentCaptor<LlmGlobalSettingEntity> setting = ArgumentCaptor.forClass(LlmGlobalSettingEntity.class);
    verify(settings).save(setting.capture());
    assertThat(setting.getValue().getDefaultChatProviderId()).isEqualTo("dashscope");
    assertThat(setting.getValue().getDefaultEmbeddingProviderId()).isEqualTo("dashscope-embedding");
  }

  @Test
  @DisplayName("只声明向量模型或只声明聊天模型的配置各自直接播种")
  void seedsSinglePurposeConfigs() {
    ProviderConfig embedding = config("https://glm.example/v4", null, "embedding-3", true);
    ProviderConfig chat = config("https://kimi.example/v1", "kimi-k3.1-pro", null, false);
    Map<String, ProviderConfig> configs = new LinkedHashMap<>();
    configs.put("glm-embedding", embedding);
    configs.put("kimi", chat);
    properties.setProviders(configs);
    properties.setDefaultProvider("kimi");
    properties.setDefaultEmbeddingProvider("glm-embedding");

    service.seedProvidersIfNecessary();

    assertThat(saved).extracting(LlmProviderEntity::getId).containsExactly("glm-embedding", "kimi");
    LlmProviderEntity glm = saved.get(0);
    assertThat(glm.getModel()).isNull();
    assertThat(glm.getEmbeddingModel()).isEqualTo("embedding-3");
    assertThat(glm.isSupportsEmbedding()).isTrue();
    LlmProviderEntity kimi = saved.get(1);
    assertThat(kimi.getModel()).isEqualTo("kimi-k3.1-pro");
    assertThat(kimi.getEmbeddingModel()).isNull();
    assertThat(kimi.getEmbeddingDimensions()).isNull();
    assertThat(kimi.isSupportsEmbedding()).isFalse();

    ArgumentCaptor<LlmGlobalSettingEntity> setting = ArgumentCaptor.forClass(LlmGlobalSettingEntity.class);
    verify(settings).save(setting.capture());
    assertThat(setting.getValue().getDefaultChatProviderId()).isEqualTo("kimi");
    assertThat(setting.getValue().getDefaultEmbeddingProviderId()).isEqualTo("glm-embedding");
  }

  @Test
  @DisplayName("既无聊天模型也无向量模型的配置跳过播种")
  void skipsConfigWithoutAnyModel() {
    ProviderConfig invalid = config("https://invalid.example/v1", " ", null, false);
    properties.setProviders(new LinkedHashMap<>(Map.of("invalid", invalid)));

    service.seedProvidersIfNecessary();

    assertThat(saved).isEmpty();
  }

  @Test
  @DisplayName("数据库已有 Provider 时不重复播种")
  void doesNotReseedWhenProvidersExist() {
    when(providers.count()).thenReturn(3L);
    when(settings.existsById(LlmGlobalSettingEntity.SINGLETON_ID)).thenReturn(true);
    properties.setProviders(new LinkedHashMap<>(
        Map.of("dashscope", config("https://dashscope.example/v1", "qwen3.8-flash", null, false))));

    service.seedProvidersIfNecessary();

    assertThat(saved).isEmpty();
    verify(settings, never()).save(any());
  }

  private ProviderConfig config(String baseUrl, String model, String embeddingModel,
      boolean supportsEmbedding) {
    ProviderConfig config = new ProviderConfig();
    config.setBaseUrl(baseUrl);
    config.setApiKey("key");
    config.setModel(model);
    config.setEmbeddingModel(embeddingModel);
    config.setEmbeddingDimensions(embeddingModel != null ? 1024 : null);
    config.setSupportsEmbedding(supportsEmbedding);
    return config;
  }
}
