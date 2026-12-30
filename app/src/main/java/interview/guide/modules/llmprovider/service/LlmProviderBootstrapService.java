package interview.guide.modules.llmprovider.service;

import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.config.LlmProviderProperties.ProviderConfig;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.LlmProviderEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository;
import jakarta.annotation.PostConstruct;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class LlmProviderBootstrapService {

  // 配置同时声明聊天与向量模型时，向量模型拆到带该后缀的独立 Provider
  static final String EMBEDDING_SUFFIX = "-embedding";

  private final LlmProviderProperties properties;
  private final LlmProviderRepository providerRepository;
  private final LlmGlobalSettingRepository globalSettingRepository;
  private final ApiKeyEncryptionService encryptionService;

  @PostConstruct
  @Transactional
  public void seedProvidersIfNecessary() {
    if (providerRepository.count() == 0) {
      seedProviders();
    }
    ensureGlobalSetting();
  }

  private void seedProviders() {
    Map<String, ProviderConfig> providers = properties.getProviders();
    if (providers == null || providers.isEmpty()) {
      log.warn("No app.ai.providers seed configuration found");
      return;
    }

    providers.forEach((id, config) -> {
      if (isBlank(id) || config == null || isBlank(config.getBaseUrl())) {
        log.warn("Skip invalid provider seed: id={}", id);
        return;
      }
      boolean embeddingPurpose = Boolean.TRUE.equals(config.getSupportsEmbedding())
          || !isBlank(config.getEmbeddingModel());
      boolean hasChatModel = !isBlank(config.getModel());
      if (!hasChatModel && !embeddingPurpose) {
        log.warn("Skip invalid provider seed: id={}", id);
        return;
      }
      // 一个 Provider 只承担一种功能：配置同时声明聊天与向量模型时拆成两条
      if (hasChatModel) {
        providerRepository.save(buildEntity(id, config, false));
      }
      if (embeddingPurpose) {
        providerRepository.save(buildEntity(hasChatModel ? id + EMBEDDING_SUFFIX : id, config, true));
      }
    });
    log.info("Seeded {} LLM providers from application configuration", providerRepository.count());
  }

  private LlmProviderEntity buildEntity(String id, ProviderConfig config, boolean embeddingPurpose) {
    ApiKeyEncryptionService.EncryptedValue encrypted =
        encryptionService.encrypt(config.getApiKey() != null ? config.getApiKey() : "");
    return LlmProviderEntity.builder()
        .id(id)
        .baseUrl(config.getBaseUrl())
        .apiKeyNonce(encrypted.nonce())
        .apiKeyCiphertext(encrypted.ciphertext())
        .model(embeddingPurpose ? null : trimOrNull(config.getModel()))
        .embeddingModel(embeddingPurpose ? trimOrNull(config.getEmbeddingModel()) : null)
        .embeddingDimensions(embeddingPurpose ? resolveEmbeddingDimensions(config.getEmbeddingDimensions()) : null)
        .supportsEmbedding(embeddingPurpose)
        .temperature(config.getTemperature())
        .enabled(true)
        .builtin(true)
        .build();
  }

  private void ensureGlobalSetting() {
    if (globalSettingRepository.existsById(LlmGlobalSettingEntity.SINGLETON_ID)) {
      return;
    }
    String defaultChatProvider = resolveExistingChatProvider(
        properties.getDefaultProvider(),
        providerRepository.findAll().stream().filter(this::canProvideChat).findFirst()
            .map(LlmProviderEntity::getId).orElse("dashscope"));
    String configuredEmbeddingProvider = !isBlank(properties.getDefaultEmbeddingProvider())
        ? properties.getDefaultEmbeddingProvider()
        : defaultChatProvider;
    String defaultEmbeddingProvider = resolveExistingEmbeddingProvider(configuredEmbeddingProvider, defaultChatProvider);

    globalSettingRepository.save(LlmGlobalSettingEntity.builder()
        .id(LlmGlobalSettingEntity.SINGLETON_ID)
        .defaultChatProviderId(defaultChatProvider)
        .defaultEmbeddingProviderId(defaultEmbeddingProvider)
        .build());
    log.info("Initialized LLM global setting: chatProvider={}, embeddingProvider={}",
        defaultChatProvider, defaultEmbeddingProvider);
  }

  private String resolveExistingChatProvider(String preferredProvider, String fallbackProvider) {
    if (!isBlank(preferredProvider)
        && providerRepository.findById(preferredProvider).filter(this::canProvideChat).isPresent()) {
      return preferredProvider;
    }
    return fallbackProvider;
  }

  private String resolveExistingEmbeddingProvider(String preferredProvider, String fallbackProvider) {
    return providerRepository.findById(preferredProvider)
        .filter(this::canProvideEmbedding)
        .map(LlmProviderEntity::getId)
        .orElseGet(() -> providerRepository.findAll().stream()
            .filter(this::canProvideEmbedding)
            .findFirst()
            .map(LlmProviderEntity::getId)
            .orElse(fallbackProvider));
  }

  private boolean canProvideChat(LlmProviderEntity provider) {
    return !isBlank(provider.getModel());
  }

  private boolean canProvideEmbedding(LlmProviderEntity provider) {
    return provider.isEnabled()
        && provider.isSupportsEmbedding()
        && !isBlank(provider.getEmbeddingModel());
  }

  private Integer resolveEmbeddingDimensions(Integer configuredDimensions) {
    if (configuredDimensions != null && configuredDimensions > 0) {
      return configuredDimensions;
    }
    return properties.getEmbeddingDimensions();
  }

  private String trimOrNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  private boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
