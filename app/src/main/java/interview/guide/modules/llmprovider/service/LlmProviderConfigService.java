package interview.guide.modules.llmprovider.service;

import interview.guide.common.ai.ApiPathResolver;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.config.LlmProviderProperties.ProviderConfig;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.dto.AsrConfigDTO;
import interview.guide.modules.llmprovider.dto.AsrConfigRequest;
import interview.guide.modules.llmprovider.dto.EdgeVoiceDTO;
import interview.guide.modules.llmprovider.dto.CreateProviderRequest;
import interview.guide.modules.llmprovider.dto.DefaultProviderDTO;
import interview.guide.modules.llmprovider.dto.DefaultProviderResponse;
import interview.guide.modules.llmprovider.dto.ProviderDTO;
import interview.guide.modules.llmprovider.dto.ProviderPresetResponse;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.RealtimeConfigDTO;
import interview.guide.modules.llmprovider.dto.RealtimeConfigRequest;
import interview.guide.modules.llmprovider.dto.TtsConfigDTO;
import interview.guide.modules.llmprovider.dto.TtsConfigRequest;
import interview.guide.modules.llmprovider.dto.UpdateProviderRequest;
import interview.guide.modules.llmprovider.model.LlmGlobalSettingEntity;
import interview.guide.modules.llmprovider.model.LlmProviderEntity;
import interview.guide.modules.llmprovider.repository.LlmGlobalSettingRepository;
import interview.guide.modules.llmprovider.repository.LlmProviderRepository;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.AsrProtocol;
import interview.guide.modules.voiceinterview.service.AsrProtocolRouter;
import interview.guide.modules.voiceinterview.service.HttpTranscriptionAsrService;
import interview.guide.modules.voiceinterview.service.OpenAiRealtimeClient;
import interview.guide.modules.voiceinterview.service.TtsProtocolRouter;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Slf4j
public class LlmProviderConfigService {

  // pgvector 表固定为 1024 维，向量用途的 Provider 只有输出该维度才能用于知识库
  private static final int INDEX_EMBEDDING_DIMENSIONS = 1024;
  private static final ObjectMapper JSON = JsonMapper.builder().build();
  // ASR / TTS / 全双工在 Realtime 协议下共用一把语音密钥；HTTP 整段转写可独立配置
  private static final String SHARED_AUDIO_API_KEY_ENV = "PROVIDER_OPENAI_AUDIO_API_KEY";
  private static final String HTTP_ASR_API_KEY_ENV = "PROVIDER_ASR_HTTP_API_KEY";

  private final LlmProviderProperties properties;
  private final LlmProviderRegistry registry;
  private final LlmProviderRepository providerRepository;
  private final LlmGlobalSettingRepository globalSettingRepository;
  private final ApiKeyEncryptionService encryptionService;
  private final String yamlPath;
  private final String envPath;
  private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
  private final VoiceInterviewProperties voiceProperties;
  private final AsrProtocolRouter asrService;
  private final TtsProtocolRouter ttsService;
  private final OpenAiRealtimeClient realtimeClient;

  @Autowired
  public LlmProviderConfigService(
      LlmProviderProperties properties,
      LlmProviderRegistry registry,
      LlmProviderRepository providerRepository,
      LlmGlobalSettingRepository globalSettingRepository,
      ApiKeyEncryptionService encryptionService,
      VoiceInterviewProperties voiceProperties,
      AsrProtocolRouter asrService,
      TtsProtocolRouter ttsService,
      OpenAiRealtimeClient realtimeClient) {
    this.properties = properties;
    this.registry = registry;
    this.providerRepository = providerRepository;
    this.globalSettingRepository = globalSettingRepository;
    this.encryptionService = encryptionService;
    this.yamlPath = properties.getConfigYamlPath();
    this.envPath = properties.getConfigEnvPath();
    this.voiceProperties = voiceProperties;
    this.asrService = asrService;
    this.ttsService = ttsService;
    this.realtimeClient = realtimeClient;
  }

  public LlmProviderConfigService(
      LlmProviderProperties properties,
      LlmProviderRegistry registry,
      LlmProviderRepository providerRepository,
      LlmGlobalSettingRepository globalSettingRepository,
      ApiKeyEncryptionService encryptionService,
      VoiceInterviewProperties voiceProperties,
      AsrProtocolRouter asrService,
      TtsProtocolRouter ttsService) {
    this(properties, registry, providerRepository, globalSettingRepository, encryptionService,
        voiceProperties, asrService, ttsService, null);
  }

  public LlmProviderConfigService(
      LlmProviderProperties properties,
      LlmProviderRegistry registry,
      VoiceInterviewProperties voiceProperties,
      AsrProtocolRouter asrService,
      TtsProtocolRouter ttsService) {
    this(properties, registry, null, null, null, voiceProperties, asrService, ttsService, null);
  }

  public LlmProviderConfigService(
      LlmProviderProperties properties,
      LlmProviderRegistry registry,
      VoiceInterviewProperties voiceProperties,
      AsrProtocolRouter asrService,
      TtsProtocolRouter ttsService,
      OpenAiRealtimeClient realtimeClient) {
    this(properties, registry, null, null, null, voiceProperties, asrService, ttsService, realtimeClient);
  }

  @PostConstruct
  void validateWritablePaths() {
    ensureParentWritable(yamlPath, "config-yaml-path");
    ensureParentWritable(envPath, "config-env-path");
  }

  private void ensureParentWritable(String rawPath, String label) {
    if (rawPath == null || rawPath.isBlank()) {
      log.warn("{} is not configured; runtime Provider edits will be skipped", label);
      return;
    }
    Path parent = Path.of(rawPath).toAbsolutePath().getParent();
    if (parent == null) {
      return;
    }
    try {
      Files.createDirectories(parent);
    } catch (IOException e) {
      throw new BusinessException(ErrorCode.PROVIDER_CONFIG_WRITE_FAILED,
          label + " 的父目录不可创建: " + parent, e);
    }
    if (!Files.isWritable(parent)) {
      throw new BusinessException(ErrorCode.PROVIDER_CONFIG_WRITE_FAILED,
          label + " 的父目录不可写: " + parent);
    }
    log.info("{} resolved to {} (parent writable)", label, rawPath);
  }

  // ===== Read operations (read lock) =====

  public Map<String, ProviderPresetResponse> getPresets() {
    Map<String, ProviderPresetResponse> presets = new LinkedHashMap<>();
    if (properties.getProviders() == null) return presets;
    properties.getProviders().forEach((id, config) -> {
      if (config == null) return;
      // 聊天用途的预设提供候选聊天模型，向量用途的预设提供候选向量模型，二者可以只存在其一
      var models = new LinkedHashSet<String>();
      if (trimOrNull(config.getModel()) != null) {
        models.add(config.getModel());
      }
      if (config.getAlternativeModels() != null) {
        models.addAll(config.getAlternativeModels());
      }
      boolean embeddingPurpose = Boolean.TRUE.equals(config.getSupportsEmbedding())
          || trimOrNull(config.getEmbeddingModel()) != null;
      if (models.isEmpty() && !embeddingPurpose) return;
      presets.put(id, new ProviderPresetResponse(config.getBaseUrl(), List.copyOf(models),
          embeddingPurpose ? config.getEmbeddingModel() : null,
          embeddingPurpose ? resolveEmbeddingDimensions(config.getEmbeddingDimensions()) : null,
          config.getTemperature()));
    });
    return presets;
  }

  public List<ProviderDTO> listProviders() {
    rwLock.readLock().lock();
    try {
      if (!isDatabaseBacked()) {
        Map<String, ProviderConfig> providers = properties.getProviders();
        if (providers == null) return List.of();
        return providers.entrySet().stream()
            .map(e -> {
              boolean embeddingPurpose = legacyEmbeddingPurpose(e.getValue());
              return ProviderDTO.builder()
                  .id(e.getKey())
                  .baseUrl(e.getValue().getBaseUrl())
                  .maskedApiKey(maskApiKey(e.getValue().getApiKey()))
                  .model(e.getValue().getModel())
                  .embeddingModel(e.getValue().getEmbeddingModel())
                  .embeddingDimensions(onlyForEmbedding(embeddingPurpose,
                      resolveEmbeddingDimensions(e.getValue().getEmbeddingDimensions())))
                  .supportsEmbedding(embeddingPurpose)
                  .temperature(e.getValue().getTemperature())
                  .defaultChatProvider(e.getKey().equals(properties.getDefaultProvider()))
                  .defaultEmbeddingProvider(e.getKey().equals(properties.getDefaultEmbeddingProvider()))
                  .build();
            })
            .toList();
      }
      LlmGlobalSettingEntity setting = getGlobalSettingOrThrow();
      return providerRepository.findAll().stream()
          .map(provider -> ProviderDTO.builder()
              .id(provider.getId())
              .baseUrl(provider.getBaseUrl())
              .maskedApiKey(maskApiKey(decryptApiKey(provider)))
              .model(provider.getModel())
              .embeddingModel(provider.getEmbeddingModel())
              .embeddingDimensions(onlyForEmbedding(provider.isSupportsEmbedding(),
                  resolveEmbeddingDimensions(provider.getEmbeddingDimensions())))
              .supportsEmbedding(provider.isSupportsEmbedding())
              .temperature(provider.getTemperature())
              .defaultChatProvider(provider.getId().equals(setting.getDefaultChatProviderId()))
              .defaultEmbeddingProvider(provider.getId().equals(setting.getDefaultEmbeddingProviderId()))
              .build())
          .toList();
    } finally {
      rwLock.readLock().unlock();
    }
  }

  public ProviderDTO getProvider(String id) {
    rwLock.readLock().lock();
    try {
      if (!isDatabaseBacked()) {
        ProviderConfig config = getLegacyProviderConfigOrThrow(id);
        boolean embeddingPurpose = legacyEmbeddingPurpose(config);
        return ProviderDTO.builder()
            .id(id)
            .baseUrl(config.getBaseUrl())
            .maskedApiKey(maskApiKey(config.getApiKey()))
            .model(config.getModel())
            .embeddingModel(config.getEmbeddingModel())
            .embeddingDimensions(onlyForEmbedding(embeddingPurpose,
                resolveEmbeddingDimensions(config.getEmbeddingDimensions())))
            .supportsEmbedding(embeddingPurpose)
            .temperature(config.getTemperature())
            .defaultChatProvider(id.equals(properties.getDefaultProvider()))
            .defaultEmbeddingProvider(id.equals(properties.getDefaultEmbeddingProvider()))
            .build();
      }
      LlmGlobalSettingEntity setting = getGlobalSettingOrThrow();
      LlmProviderEntity provider = getProviderEntityOrThrow(id);
      return ProviderDTO.builder()
          .id(id)
          .baseUrl(provider.getBaseUrl())
          .maskedApiKey(maskApiKey(decryptApiKey(provider)))
          .model(provider.getModel())
          .embeddingModel(provider.getEmbeddingModel())
          .embeddingDimensions(onlyForEmbedding(provider.isSupportsEmbedding(),
              resolveEmbeddingDimensions(provider.getEmbeddingDimensions())))
          .supportsEmbedding(provider.isSupportsEmbedding())
          .temperature(provider.getTemperature())
          .defaultChatProvider(id.equals(setting.getDefaultChatProviderId()))
          .defaultEmbeddingProvider(id.equals(setting.getDefaultEmbeddingProviderId()))
          .build();
    } finally {
      rwLock.readLock().unlock();
    }
  }

  public DefaultProviderResponse getDefaultProvider() {
    rwLock.readLock().lock();
    try {
      if (!isDatabaseBacked()) {
        return new DefaultProviderResponse(properties.getDefaultProvider(), properties.getDefaultEmbeddingProvider(), null, false);
      }
      LlmGlobalSettingEntity setting = getGlobalSettingOrThrow();
      return new DefaultProviderResponse(
          setting.getDefaultChatProviderId(),
          setting.getDefaultEmbeddingProviderId(), setting.getPendingEmbeddingProvider(),
          setting.isEmbeddingRebuildFailed());
    } finally {
      rwLock.readLock().unlock();
    }
  }

  public AsrConfigDTO getAsrConfig() {
    rwLock.readLock().lock();
    try {
      VoiceInterviewProperties.AsrConfig asr = voiceProperties.getAsr();
      return AsrConfigDTO.builder()
          .protocol(asr.getProtocol())
          .url(asr.getUrl())
          .model(asr.getModel())
          .maskedApiKey(maskApiKey(asr.getApiKey()))
          .language(asr.getLanguage())
          .format(asr.getFormat())
          .sampleRate(asr.getSampleRate())
          .enableTurnDetection(asr.isEnableTurnDetection())
          .turnDetectionType(asr.getTurnDetectionType())
          .turnDetectionThreshold(asr.getTurnDetectionThreshold())
          .turnDetectionSilenceDurationMs(asr.getTurnDetectionSilenceDurationMs())
          .vadEnergyThreshold(asr.getVadEnergyThreshold())
          .vadMinSpeechMs(asr.getVadMinSpeechMs())
          .vadMaxSegmentMs(asr.getVadMaxSegmentMs())
          .build();
    } finally {
      rwLock.readLock().unlock();
    }
  }

  public TtsConfigDTO getTtsConfig() {
    rwLock.readLock().lock();
    try {
      VoiceInterviewProperties.OpenAiTtsConfig tts = voiceProperties.getTts();
      return TtsConfigDTO.builder()
          .protocol(tts.getProtocol())
          .provider("openai")
          .model(tts.getModel())
          .maskedApiKey(maskApiKey(tts.getApiKey()))
          .voice(tts.getVoice())
          .format("pcm")
          .sampleRate(24000)
          .speed(tts.getSpeed())
          .build();
    } finally {
      rwLock.readLock().unlock();
    }
  }

  /**
   * 用一句固定的探针文本真实调用当前协议的 TTS：OPENAI 可同时验证密钥、Base URL 与模型，
   * EDGE_TTS 免密钥，验证的是网络与音色。
   */
  public ProviderTestResult testTtsConfig() {
    rwLock.readLock().lock();
    try {
      return ttsService.testConnection();
    } finally {
      rwLock.readLock().unlock();
    }
  }

  /**
   * Edge 在线 TTS 的音色列表，供设置页在 EDGE_TTS 协议下选择。
   */
  public List<EdgeVoiceDTO> listEdgeTtsVoices() {
    return ttsService.listEdgeVoices();
  }

  public RealtimeConfigDTO getRealtimeConfig() {
    rwLock.readLock().lock();
    try {
      VoiceInterviewProperties.RealtimeConfig realtime = voiceProperties.getRealtime();
      return RealtimeConfigDTO.builder()
          .enabled(realtime.isEnabled())
          .baseUrl(realtime.getBaseUrl())
          .model(realtime.getModel())
          .maskedApiKey(maskApiKey(realtime.getApiKey()))
          .voice(realtime.getVoice())
          .transcriptionModel(realtime.getTranscriptionModel())
          .language(realtime.getLanguage())
          .turnDetectionType(realtime.getTurnDetectionType())
          .turnDetectionThreshold(realtime.getTurnDetectionThreshold())
          .turnDetectionSilenceDurationMs(realtime.getTurnDetectionSilenceDurationMs())
          .build();
    } finally {
      rwLock.readLock().unlock();
    }
  }

  public ProviderTestResult testProvider(String id) {
    rwLock.readLock().lock();
    try {
      ProviderRuntimeConfig config = isDatabaseBacked()
          ? getProviderRuntimeConfigOrThrow(id)
          : toRuntimeConfig(getLegacyProviderConfigOrThrow(id));
      return doTestProvider(config, id);
    } finally {
      rwLock.readLock().unlock();
    }
  }

  public ProviderTestResult testAsrConfig() {
    rwLock.readLock().lock();
    try {
      VoiceInterviewProperties.AsrConfig asr = voiceProperties.getAsr();
      if (asr.getProtocol() == AsrProtocol.HTTP_TRANSCRIPTION) {
        return testHttpTranscription(asr);
      }
      try {
        java.net.URI wsUri = java.net.URI.create(asr.getUrl());
        String host = wsUri.getHost();
        int port = wsUri.getPort() > 0 ? wsUri.getPort() : (wsUri.getScheme().equals("wss") ? 443 : 80);
        java.net.InetSocketAddress address = new java.net.InetSocketAddress(host, port);
        java.net.Socket socket = new java.net.Socket();
        socket.connect(address, 5000);
        socket.close();
        return ProviderTestResult.builder()
            .success(true)
            .message("ASR 服务网络端口可达: " + host + "；尚未验证 API Key、模型权限及语音识别能力")
            .model(asr.getModel())
            .build();
      } catch (Exception e) {
        return ProviderTestResult.builder()
            .success(false)
            .message("ASR 连接失败: " + e.getMessage())
            .model(asr.getModel())
            .build();
      }
    } finally {
      rwLock.readLock().unlock();
    }
  }

  /**
   * HTTP 整段转写协议用一段探针音频真实调用转写端点，可同时验证 URL、密钥与模型权限。
   */
  private ProviderTestResult testHttpTranscription(VoiceInterviewProperties.AsrConfig asr) {
    if (asr.getApiKey() == null || asr.getApiKey().isBlank()) {
      return ProviderTestResult.builder()
          .success(false)
          .message("尚未配置 ASR API Key")
          .model(asr.getModel())
          .build();
    }
    try {
      asrService.transcribe(HttpTranscriptionAsrService.buildProbeWav(asr.getSampleRate()));
      return ProviderTestResult.builder()
          .success(true)
          .message("转写接口可达，密钥与模型可用: " + asr.getModel())
          .model(asr.getModel())
          .build();
    } catch (Exception e) {
      // 连接测试由管理员主动触发且不含用户音频，与全双工连接测试一致，附带截断后的上游错误
      return ProviderTestResult.builder()
          .success(false)
          .message("ASR 转写测试失败: " + HttpTranscriptionAsrService.describeFailure(e)
              + " - " + abbreviate(e.getMessage()))
          .model(asr.getModel())
          .build();
    }
  }

  public ProviderTestResult testRealtimeConfig() {
    rwLock.readLock().lock();
    try {
      VoiceInterviewProperties.RealtimeConfig realtime = voiceProperties.getRealtime();
      if (realtimeClient == null) {
        return ProviderTestResult.builder()
            .success(false)
            .message("全双工语音客户端未初始化")
            .model(realtime != null ? realtime.getModel() : null)
            .build();
      }
      return realtimeClient.testConnection(realtime);
    } finally {
      rwLock.readLock().unlock();
    }
  }

  private LlmGlobalSettingEntity lockSettings() {
    return globalSettingRepository.lockSettings().orElseThrow(() ->
        new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED, "缺少全局模型配置"));
  }

  private void invalidateAfterCommit() {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      registry.reload();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCommit() {
        registry.reload();
      }
    });
  }

  // ===== Write operations (write lock) =====

  @Transactional
  public void createProvider(CreateProviderRequest request) {
    rwLock.writeLock().lock();
    try {
      if (!isDatabaseBacked()) {
        createProviderLegacy(request);
        return;
      }
      String providerId = requireNonBlank(request.id(), "id");
      if (providerRepository.existsById(providerId)) {
        throw new BusinessException(ErrorCode.PROVIDER_ALREADY_EXISTS,
            "Provider '" + request.id() + "' 已存在");
      }
      String baseUrl = requireNonBlank(request.baseUrl(), "baseUrl");
      String apiKey = requireNonBlank(request.apiKey(), "apiKey");
      String chatModel = trimOrNull(request.model());
      String embeddingModel = trimOrNull(request.embeddingModel());
      boolean embeddingPurpose = resolvePurpose(request.supportsEmbedding(), chatModel, embeddingModel);
      Integer embeddingDimensions = embeddingPurpose
          ? resolveEmbeddingDimensions(request.embeddingDimensions())
          : null;
      validateSinglePurpose(embeddingPurpose, chatModel, embeddingModel, embeddingDimensions);

      ApiKeyEncryptionService.EncryptedValue encrypted = encryptionService.encrypt(apiKey);
      providerRepository.save(LlmProviderEntity.builder()
          .id(providerId)
          .baseUrl(baseUrl)
          .apiKeyNonce(encrypted.nonce())
          .apiKeyCiphertext(encrypted.ciphertext())
          .model(embeddingPurpose ? null : chatModel)
          .embeddingModel(embeddingPurpose ? embeddingModel : null)
          .embeddingDimensions(embeddingDimensions)
          .supportsEmbedding(embeddingPurpose)
          .temperature(request.temperature())
          .enabled(true)
          .builtin(false)
          .build());
      invalidateAfterCommit();
      log.info("Created provider: id={}, baseUrl={}, model={}", providerId, baseUrl,
          embeddingPurpose ? embeddingModel : chatModel);
    } finally {
      rwLock.writeLock().unlock();
    }
  }

  @Transactional
  public void updateProvider(String id, UpdateProviderRequest request) {
    rwLock.writeLock().lock();
    try {
      if (!isDatabaseBacked()) {
        updateProviderLegacy(id, request);
        return;
      }
      LlmGlobalSettingEntity setting = lockSettings();
      LlmProviderEntity provider = getProviderEntityOrThrow(id);

      String trimmedBaseUrl = trimOrNull(request.baseUrl());
      if (request.baseUrl() != null && trimmedBaseUrl == null) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "baseUrl 不能为空字符串");
      }
      String trimmedApiKey = trimOrNull(request.apiKey());
      if (request.apiKey() != null && trimmedApiKey == null) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "apiKey 不能为空字符串");
      }

      // 用途未显式提交时：若本次改动了模型字段，则按改后的字段推断；否则沿用原用途。
      // model / embeddingModel 传空串表示清空（切换用途时需要）
      boolean embeddingPurpose = resolveUpdatePurpose(request, provider.isSupportsEmbedding());
      String chatModel = request.model() != null
          ? trimOrNull(request.model())
          : trimOrNull(provider.getModel());
      String embeddingModel = request.embeddingModel() != null
          ? trimOrNull(request.embeddingModel())
          : trimOrNull(provider.getEmbeddingModel());
      Integer embeddingDimensions = embeddingPurpose
          ? resolveEmbeddingDimensions(request.embeddingDimensions() != null
              ? request.embeddingDimensions() : provider.getEmbeddingDimensions())
          : null;
      validateSinglePurpose(embeddingPurpose, chatModel, embeddingModel, embeddingDimensions);

      boolean changesIndex = (trimmedBaseUrl != null && !trimmedBaseUrl.equals(provider.getBaseUrl()))
          || !Objects.equals(embeddingModel, trimOrNull(provider.getEmbeddingModel()))
          || !Objects.equals(embeddingDimensions, onlyForEmbedding(provider.isSupportsEmbedding(),
              resolveEmbeddingDimensions(provider.getEmbeddingDimensions())))
          || embeddingPurpose != provider.isSupportsEmbedding();
      boolean rebuildingTarget = id.equals(setting.getPendingEmbeddingProvider()) && !setting.isEmbeddingRebuildFailed();
      if (changesIndex && (rebuildingTarget
          || (id.equals(setting.getDefaultEmbeddingProviderId()) && globalSettingRepository.hasIndexedChunks()))) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "该向量配置正在使用，请新增 Provider 后通过重建切换模型");
      }
      if (trimmedBaseUrl != null) provider.setBaseUrl(trimmedBaseUrl);
      provider.setModel(chatModel);
      provider.setEmbeddingModel(embeddingModel);
      provider.setEmbeddingDimensions(embeddingDimensions);
      provider.setSupportsEmbedding(embeddingPurpose);
      if (changesIndex && id.equals(setting.getDefaultEmbeddingProviderId())) {
        validateIndexTarget(provider);
        globalSettingRepository.advanceEmbeddingEpoch();
      }
      if (request.temperature() != null) {
        provider.setTemperature(request.temperature());
      }
      if (trimmedApiKey != null) {
        ApiKeyEncryptionService.EncryptedValue encrypted = encryptionService.encrypt(trimmedApiKey);
        provider.setApiKeyNonce(encrypted.nonce());
        provider.setApiKeyCiphertext(encrypted.ciphertext());
      }

      providerRepository.save(provider);
      invalidateAfterCommit();
      log.info("Updated provider: id={}", id);
    } finally {
      rwLock.writeLock().unlock();
    }
  }

  @Transactional
  public void deleteProvider(String id) {
    rwLock.writeLock().lock();
    try {
      if (!isDatabaseBacked()) {
        deleteProviderLegacy(id);
        return;
      }
      LlmGlobalSettingEntity setting = lockSettings();
      if (id.equals(setting.getDefaultChatProviderId()) || id.equals(setting.getDefaultEmbeddingProviderId())
          || id.equals(setting.getPendingEmbeddingProvider())) {
        throw new BusinessException(ErrorCode.PROVIDER_DEFAULT_CANNOT_DELETE,
            "默认 Provider '" + id + "' 不可删除，请先切换默认 Provider");
      }
      getProviderEntityOrThrow(id);

      providerRepository.deleteById(id);
      invalidateAfterCommit();
      log.info("Deleted provider: id={}", id);
    } finally {
      rwLock.writeLock().unlock();
    }
  }

  @Transactional
  public void updateDefaultProvider(DefaultProviderDTO request) {
    rwLock.writeLock().lock();
    try {
      if (!isDatabaseBacked()) {
        updateDefaultProviderLegacy(request);
        return;
      }
      String providerId = trimOrNull(request.defaultProvider());
      if (providerId == null) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "defaultProvider 不能为空");
      }
      LlmProviderEntity provider = getProviderEntityOrThrow(providerId);
      if (trimOrNull(provider.getModel()) == null) {
        throw new BusinessException(ErrorCode.BAD_REQUEST,
            "Provider '" + providerId + "' 只配置了向量模型，不能作为默认聊天服务");
      }
      LlmGlobalSettingEntity setting = getGlobalSettingOrThrow();
      setting.setDefaultChatProviderId(providerId);
      globalSettingRepository.save(setting);
      invalidateAfterCommit();
      log.info("Updated default provider: {}", providerId);
    } finally {
      rwLock.writeLock().unlock();
    }
  }

  @Transactional
  public void updateDefaultEmbeddingProvider(DefaultProviderDTO request) {
    rwLock.writeLock().lock();
    try {
      String providerId = trimOrNull(request.defaultEmbeddingProvider());
      if (providerId == null) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "defaultEmbeddingProvider 不能为空");
      }
      LlmGlobalSettingEntity setting = lockSettings();
      LlmProviderEntity provider = getProviderEntityOrThrow(providerId);
      validateIndexTarget(provider);
      if (setting.getPendingEmbeddingProvider() != null && !setting.isEmbeddingRebuildFailed()) {
        if (providerId.equals(setting.getPendingEmbeddingProvider())) return;
        throw new BusinessException(ErrorCode.BAD_REQUEST, "已有向量索引重建任务正在运行");
      }
      if (providerId.equals(setting.getDefaultEmbeddingProviderId())) {
        setting.setPendingEmbeddingProvider(null);
      } else {
        setting.setPendingEmbeddingProvider(providerId);
      }
      setting.setEmbeddingRebuildFailed(false);
      globalSettingRepository.save(setting);
      invalidateAfterCommit();
      log.info("Requested embedding index switch: {}", providerId);
    } finally {
      rwLock.writeLock().unlock();
    }
  }

  public void updateAsrConfig(AsrConfigRequest request) {
    rwLock.writeLock().lock();
    try {
      VoiceInterviewProperties.AsrConfig asr = voiceProperties.getAsr();
      VoiceInterviewProperties.OpenAiTtsConfig tts = voiceProperties.getTts();
      VoiceInterviewProperties.RealtimeConfig realtime = voiceProperties.getRealtime();
      AsrProtocol previousProtocol = asr.getProtocol();
      if (request.protocol() != null) asr.setProtocol(request.protocol());
      if (request.url() != null) asr.setUrl(request.url());
      if (request.model() != null) asr.setModel(request.model());
      if (request.language() != null) asr.setLanguage(request.language());
      if (request.format() != null) asr.setFormat(request.format());
      if (request.sampleRate() != null) asr.setSampleRate(request.sampleRate());
      if (request.enableTurnDetection() != null) asr.setEnableTurnDetection(request.enableTurnDetection());
      if (request.turnDetectionType() != null) asr.setTurnDetectionType(request.turnDetectionType());
      if (request.turnDetectionThreshold() != null) asr.setTurnDetectionThreshold(request.turnDetectionThreshold());
      if (request.turnDetectionSilenceDurationMs() != null) asr.setTurnDetectionSilenceDurationMs(request.turnDetectionSilenceDurationMs());
      if (request.vadEnergyThreshold() != null) asr.setVadEnergyThreshold(request.vadEnergyThreshold());
      if (request.vadMinSpeechMs() != null) asr.setVadMinSpeechMs(request.vadMinSpeechMs());
      if (request.vadMaxSegmentMs() != null) asr.setVadMaxSegmentMs(request.vadMaxSegmentMs());
      if (request.apiKey() != null) {
        asr.setApiKey(request.apiKey());
        if (isHttpTranscription(asr)) {
          // HTTP 转写常与 TTS 不是同一家服务商，密钥独立保存，不扩散到 TTS / 全双工
          updateEnvValue(HTTP_ASR_API_KEY_ENV, request.apiKey());
        } else {
          tts.setApiKey(request.apiKey());
          if (realtime != null) realtime.setApiKey(request.apiKey());
          updateEnvValue(SHARED_AUDIO_API_KEY_ENV, request.apiKey());
        }
      } else if (previousProtocol == AsrProtocol.HTTP_TRANSCRIPTION && !isHttpTranscription(asr)) {
        // 从 HTTP 切回 WebSocket 且未填密钥：恢复与 TTS 共用的密钥，避免继续沿用 HTTP 的独立密钥
        asr.setApiKey(tts.getApiKey());
      }

      writeAsrConfigToYaml(asr);
      asrService.reload(voiceProperties);
      if (request.apiKey() != null && !isHttpTranscription(asr)) {
        ttsService.reload(voiceProperties);
      }
      log.info("Updated ASR config");
    } finally {
      rwLock.writeLock().unlock();
    }
  }

  public void updateTtsConfig(TtsConfigRequest request) {
    rwLock.writeLock().lock();
    try {
      VoiceInterviewProperties.AsrConfig asr = voiceProperties.getAsr();
      VoiceInterviewProperties.OpenAiTtsConfig tts = voiceProperties.getTts();
      VoiceInterviewProperties.RealtimeConfig realtime = voiceProperties.getRealtime();
      if (request.protocol() != null) tts.setProtocol(request.protocol());
      if (request.model() != null) tts.setModel(request.model());
      if (request.voice() != null) tts.setVoice(request.voice());
      if (request.speed() != null) tts.setSpeed(request.speed());
      if (request.apiKey() != null) {
        tts.setApiKey(request.apiKey());
        if (!isHttpTranscription(asr)) {
          asr.setApiKey(request.apiKey());
        }
        if (realtime != null) realtime.setApiKey(request.apiKey());
        updateEnvValue(SHARED_AUDIO_API_KEY_ENV, request.apiKey());
      }

      writeTtsConfigToYaml(tts);
      ttsService.reload(voiceProperties);
      if (request.apiKey() != null) {
        asrService.reload(voiceProperties);
      }
      log.info("Updated TTS config");
    } finally {
      rwLock.writeLock().unlock();
    }
  }

  public void updateRealtimeConfig(RealtimeConfigRequest request) {
    rwLock.writeLock().lock();
    try {
      VoiceInterviewProperties.RealtimeConfig realtime = voiceProperties.getRealtime();
      VoiceInterviewProperties.AsrConfig asr = voiceProperties.getAsr();
      VoiceInterviewProperties.OpenAiTtsConfig tts = voiceProperties.getTts();
      if (request.enabled() != null) realtime.setEnabled(request.enabled());
      if (request.baseUrl() != null) realtime.setBaseUrl(request.baseUrl());
      if (request.model() != null) realtime.setModel(request.model());
      if (request.voice() != null) realtime.setVoice(request.voice());
      if (request.transcriptionModel() != null) realtime.setTranscriptionModel(request.transcriptionModel());
      if (request.language() != null) realtime.setLanguage(request.language());
      if (request.turnDetectionType() != null) realtime.setTurnDetectionType(request.turnDetectionType());
      if (request.turnDetectionThreshold() != null) realtime.setTurnDetectionThreshold(request.turnDetectionThreshold());
      if (request.turnDetectionSilenceDurationMs() != null) {
        realtime.setTurnDetectionSilenceDurationMs(request.turnDetectionSilenceDurationMs());
      }
      if (request.apiKey() != null && !request.apiKey().isBlank()) {
        realtime.setApiKey(request.apiKey());
        if (!isHttpTranscription(asr)) {
          asr.setApiKey(request.apiKey());
        }
        tts.setApiKey(request.apiKey());
        updateEnvValue(SHARED_AUDIO_API_KEY_ENV, request.apiKey());
        asrService.reload(voiceProperties);
        ttsService.reload(voiceProperties);
      }

      writeRealtimeConfigToYaml(realtime);
      log.info("Updated realtime voice config");
    } finally {
      rwLock.writeLock().unlock();
    }
  }

  public void reloadProviders() {
    registry.reload();
    log.info("Manual provider reload triggered");
  }

  // ===== Internal helpers =====

  private boolean isDatabaseBacked() {
    return providerRepository != null && globalSettingRepository != null && encryptionService != null;
  }

  private Map<String, ProviderConfig> getLegacyProvidersOrThrow() {
    Map<String, ProviderConfig> providers = properties.getProviders();
    if (providers == null) {
      throw new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED,
          "Provider 配置未初始化");
    }
    return providers;
  }

  ProviderConfig getLegacyProviderConfigOrThrow(String id) {
    ProviderConfig config = getLegacyProvidersOrThrow().get(id);
    if (config == null) {
      throw new BusinessException(ErrorCode.PROVIDER_NOT_FOUND,
          "Provider '" + id + "' 不存在");
    }
    return config;
  }

  private void createProviderLegacy(CreateProviderRequest request) {
    Map<String, ProviderConfig> providers = getLegacyProvidersOrThrow();
    String providerId = requireNonBlank(request.id(), "id");
    if (providers.containsKey(providerId)) {
      throw new BusinessException(ErrorCode.PROVIDER_ALREADY_EXISTS,
          "Provider '" + request.id() + "' 已存在");
    }

    String chatModel = trimOrNull(request.model());
    String embeddingModel = trimOrNull(request.embeddingModel());
    boolean embeddingPurpose = resolvePurpose(request.supportsEmbedding(), chatModel, embeddingModel);
    Integer embeddingDimensions = embeddingPurpose
        ? resolveEmbeddingDimensions(request.embeddingDimensions())
        : null;
    validateSinglePurpose(embeddingPurpose, chatModel, embeddingModel, embeddingDimensions);

    ProviderConfig config = new ProviderConfig();
    config.setBaseUrl(request.baseUrl());
    config.setApiKey(request.apiKey());
    config.setModel(embeddingPurpose ? null : chatModel);
    config.setEmbeddingModel(embeddingPurpose ? embeddingModel : null);
    config.setEmbeddingDimensions(embeddingDimensions);
    config.setSupportsEmbedding(embeddingPurpose);
    config.setTemperature(request.temperature());
    providers.put(providerId, config);

    String envKey = toEnvKey(providerId);
    writeProviderToYaml(providerId, config, envKey);
    writeEnvValue(envKey, request.apiKey());
    registry.reload();
  }

  private void updateProviderLegacy(String id, UpdateProviderRequest request) {
    ProviderConfig config = getLegacyProviderConfigOrThrow(id);
    String trimmedBaseUrl = trimOrNull(request.baseUrl());
    if (request.baseUrl() != null && trimmedBaseUrl == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "baseUrl 不能为空字符串");
    }
    String trimmedApiKey = trimOrNull(request.apiKey());
    if (request.apiKey() != null && trimmedApiKey == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "apiKey 不能为空字符串");
    }

    boolean embeddingPurpose = resolveUpdatePurpose(request, legacyEmbeddingPurpose(config));
    String chatModel = request.model() != null ? trimOrNull(request.model()) : trimOrNull(config.getModel());
    String embeddingModel = request.embeddingModel() != null
        ? trimOrNull(request.embeddingModel())
        : trimOrNull(config.getEmbeddingModel());
    Integer embeddingDimensions = embeddingPurpose
        ? resolveEmbeddingDimensions(request.embeddingDimensions() != null
            ? request.embeddingDimensions() : config.getEmbeddingDimensions())
        : null;
    validateSinglePurpose(embeddingPurpose, chatModel, embeddingModel, embeddingDimensions);

    if (trimmedBaseUrl != null) config.setBaseUrl(trimmedBaseUrl);
    config.setModel(chatModel);
    config.setEmbeddingModel(embeddingModel);
    config.setEmbeddingDimensions(embeddingDimensions);
    config.setSupportsEmbedding(embeddingPurpose);
    if (request.temperature() != null) {
      config.setTemperature(request.temperature());
    }
    if (trimmedApiKey != null) {
      config.setApiKey(trimmedApiKey);
      updateEnvValue(toEnvKey(id), trimmedApiKey);
    }

    writeProviderToYaml(id, config, toEnvKey(id));
    registry.reload();
  }

  private void deleteProviderLegacy(String id) {
    if (id.equals(properties.getDefaultProvider())) {
      throw new BusinessException(ErrorCode.PROVIDER_DEFAULT_CANNOT_DELETE,
          "默认 Provider '" + id + "' 不可删除，请先切换默认 Provider");
    }
    getLegacyProviderConfigOrThrow(id);
    getLegacyProvidersOrThrow().remove(id);
    String envKey = toEnvKey(id);
    removeProviderFromYaml(id);
    removeFromEnv(envKey);
    registry.reload();
  }

  private void updateDefaultProviderLegacy(DefaultProviderDTO request) {
    String providerId = trimOrNull(request.defaultProvider());
    if (providerId == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "defaultProvider 不能为空");
    }
    ProviderConfig config = getLegacyProviderConfigOrThrow(providerId);
    if (trimOrNull(config.getModel()) == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST,
          "Provider '" + providerId + "' 只配置了向量模型，不能作为默认聊天服务");
    }
    properties.setDefaultProvider(providerId);
    writeDefaultProviderToYaml(providerId);
    registry.reload();
  }

  private boolean legacyEmbeddingPurpose(ProviderConfig config) {
    return Boolean.TRUE.equals(config.getSupportsEmbedding())
        || trimOrNull(config.getEmbeddingModel()) != null;
  }

  private ProviderRuntimeConfig toRuntimeConfig(ProviderConfig config) {
    return new ProviderRuntimeConfig(
        config.getBaseUrl(),
        config.getApiKey(),
        config.getModel(),
        config.getEmbeddingModel(),
        resolveEmbeddingDimensions(config.getEmbeddingDimensions()),
        legacyEmbeddingPurpose(config),
        config.getTemperature()
    );
  }

  LlmProviderEntity getProviderEntityOrThrow(String id) {
    return providerRepository.findById(id)
        .orElseThrow(() -> new BusinessException(ErrorCode.PROVIDER_NOT_FOUND,
            "Provider '" + id + "' 不存在"));
  }

  private LlmGlobalSettingEntity getGlobalSettingOrThrow() {
    return globalSettingRepository.findById(LlmGlobalSettingEntity.SINGLETON_ID)
        .orElseThrow(() -> new BusinessException(ErrorCode.PROVIDER_CONFIG_READ_FAILED,
            "默认 Provider 配置未初始化"));
  }

  private ProviderRuntimeConfig getProviderRuntimeConfigOrThrow(String id) {
    LlmProviderEntity provider = getProviderEntityOrThrow(id);
    return new ProviderRuntimeConfig(
        provider.getBaseUrl(),
        decryptApiKey(provider),
        provider.getModel(),
        provider.getEmbeddingModel(),
        resolveEmbeddingDimensions(provider.getEmbeddingDimensions()),
        provider.isSupportsEmbedding(),
        provider.getTemperature()
    );
  }

  private String decryptApiKey(LlmProviderEntity provider) {
    return encryptionService.decrypt(provider.getApiKeyNonce(), provider.getApiKeyCiphertext());
  }

  String maskApiKey(String apiKey) {
    if (apiKey == null || apiKey.length() <= 6) {
      return "***";
    }
    return apiKey.substring(0, 3) + "***" + apiKey.substring(apiKey.length() - 3);
  }

  private String abbreviate(String text) {
    if (text == null || text.isBlank()) {
      return "[no body]";
    }
    String normalized = text.replaceAll("\\s+", " ").trim();
    if (normalized.length() <= 200) {
      return normalized;
    }
    return normalized.substring(0, 200) + "...";
  }

  private List<String> buildConnectivityTestUrls(String baseUrl) {
    return buildCandidateUrls(baseUrl, "chat/completions");
  }

  private List<String> buildEmbeddingTestUrls(String baseUrl) {
    return buildCandidateUrls(baseUrl, "embeddings");
  }

  private List<String> buildCandidateUrls(String baseUrl, String endpoint) {
    String normalizedBaseUrl = ApiPathResolver.stripTrailingSlashes(baseUrl);
    LinkedHashSet<String> candidateUrls = new LinkedHashSet<>();

    candidateUrls.add(normalizedBaseUrl + "/" + endpoint);
    if (!ApiPathResolver.baseUrlContainsVersion(normalizedBaseUrl)) {
      candidateUrls.add(normalizedBaseUrl + "/v1/" + endpoint);
    }

    return List.copyOf(candidateUrls);
  }

  private Map<String, Object> buildConnectivityTestRequestBody(String model) {
    Map<String, Object> requestBody = new LinkedHashMap<>();
    requestBody.put("model", model);
    requestBody.put("messages", List.of(Map.of(
        "role", "user",
        "content", "Reply with OK only."
    )));
    requestBody.put("max_tokens", 1);
    return requestBody;
  }

  /**
   * 默认不带 dimensions：SiliconFlow 的 BAAI/bge-m3 等固定维度模型收到 dimensions 会直接返回 400
   * （code 20015 "The parameter is invalid"），只有 Qwen3-Embedding 等模型支持该参数。
   */
  private Map<String, Object> buildEmbeddingTestRequestBody(String model) {
    Map<String, Object> requestBody = new LinkedHashMap<>();
    requestBody.put("model", model);
    requestBody.put("input", List.of("向量模型连通性测试"));
    return requestBody;
  }

  private Map<String, Object> buildEmbeddingTestRequestBody(String model, Integer dimensions) {
    Map<String, Object> requestBody = buildEmbeddingTestRequestBody(model);
    if (dimensions != null) {
      requestBody.put("dimensions", dimensions);
    }
    return requestBody;
  }

  private String trimOrNull(String value) {
    if (value == null) {
      return null;
    }
    String normalized = value.trim();
    return normalized.isEmpty() ? null : normalized;
  }

  private String requireNonBlank(String value, String fieldName) {
    String normalized = trimOrNull(value);
    if (normalized == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, fieldName + " 不能为空");
    }
    return normalized;
  }

  private void validateIndexTarget(LlmProviderEntity provider) {
    if (!provider.isEnabled() || !provider.isSupportsEmbedding() || trimOrNull(provider.getEmbeddingModel()) == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "该 Provider 不支持 Embedding，不能作为默认向量服务");
    }
    if (!Integer.valueOf(INDEX_EMBEDDING_DIMENSIONS).equals(resolveEmbeddingDimensions(provider.getEmbeddingDimensions()))) {
      throw new BusinessException(ErrorCode.BAD_REQUEST, "当前知识库索引要求 " + INDEX_EMBEDDING_DIMENSIONS + " 维");
    }
  }

  // ===== 用途单选：一个 Provider 只承担聊天或向量一种功能 =====

  /** 创建时用途未显式给出，则按填写的向量模型推断。 */
  private boolean resolvePurpose(Boolean requested, String chatModel, String embeddingModel) {
    if (requested != null) {
      return requested;
    }
    return trimOrNull(embeddingModel) != null;
  }

  /** 更新时用途未显式给出：本次改动了模型字段则按改后的字段推断，否则沿用原用途。 */
  private boolean resolveUpdatePurpose(UpdateProviderRequest request, boolean currentPurpose) {
    if (request.supportsEmbedding() != null) {
      return request.supportsEmbedding();
    }
    if (request.model() == null && request.embeddingModel() == null) {
      return currentPurpose;
    }
    return trimOrNull(request.embeddingModel()) != null;
  }

  private void validateSinglePurpose(
      boolean embeddingPurpose,
      String chatModel,
      String embeddingModel,
      Integer embeddingDimensions) {
    String chat = trimOrNull(chatModel);
    String embedding = trimOrNull(embeddingModel);
    if (chat != null && embedding != null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST,
          "一个 Provider 只承担一种功能，不能同时配置聊天模型和向量模型；如需两者请分别新增 Provider");
    }
    if (embeddingPurpose) {
      if (embedding == null) {
        throw new BusinessException(ErrorCode.BAD_REQUEST,
            "向量用途的 Provider 必须填写 embeddingModel");
      }
      // 模型名和自定义别名不能证明能力；实际支持情况由 Embedding 接口确认。
      if (embeddingDimensions == null || embeddingDimensions <= 0) {
        throw new BusinessException(ErrorCode.BAD_REQUEST, "向量维度必须为正整数");
      }
    } else if (chat == null) {
      throw new BusinessException(ErrorCode.BAD_REQUEST,
          "聊天用途的 Provider 必须填写 model");
    }
  }

  private Integer onlyForEmbedding(boolean embeddingPurpose, Integer dimensions) {
    return embeddingPurpose ? dimensions : null;
  }

  private Integer resolveEmbeddingDimensions(Integer configuredDimensions) {
    if (configuredDimensions != null && configuredDimensions > 0) {
      return configuredDimensions;
    }
    return properties.getEmbeddingDimensions();
  }

  private String toEnvKey(String providerId) {
    // Provider ID 允许含斜杠等字符（如 BAAI/bge-m3），环境变量名只保留字母数字
    return "PROVIDER_" + providerId.toUpperCase().replaceAll("[^A-Z0-9]", "_") + "_API_KEY";
  }

  // ===== Provider test logic (called under read lock) =====

  /**
   * 按用途选择测试端点：聊天用途请求 chat/completions，向量用途请求 embeddings 并校验实际维度。
   * 向量模型不能走 chat/completions，否则服务商会返回 400「Model does not exist」。
   */
  private ProviderTestResult doTestProvider(ProviderRuntimeConfig config, String id) {
    boolean embeddingPurpose = config.supportsEmbedding() && trimOrNull(config.embeddingModel()) != null;
    String testModel = trimOrNull(embeddingPurpose ? config.embeddingModel() : config.model());
    if (testModel == null) {
      return ProviderTestResult.builder()
          .success(false)
          .message(embeddingPurpose ? "向量用途的 Provider 未配置向量模型" : "聊天用途的 Provider 未配置聊天模型")
          .model(null)
          .build();
    }
    try {
      HttpClientSettings settings = HttpClientSettings.defaults()
          .withConnectTimeout(Duration.ofSeconds(5))
          .withReadTimeout(Duration.ofSeconds(10))
          .withInetAddressFilter(
              InetAddressFilter.externalAddresses()
                  .or(InetAddressFilter.adapt(InetAddress::isLoopbackAddress))
                  .or("198.18.0.0/15"));

      RestClient restClient = RestClient.builder()
          .defaultHeader("Authorization", "Bearer " + config.apiKey())
          .requestFactory(ClientHttpRequestFactoryBuilder.jdk().build(settings))
          .build();

      List<String> candidateUrls = embeddingPurpose
          ? buildEmbeddingTestUrls(config.baseUrl())
          : buildConnectivityTestUrls(config.baseUrl());
      Map<String, Object> requestBody = embeddingPurpose
          ? buildEmbeddingTestRequestBody(testModel)
          : buildConnectivityTestRequestBody(testModel);
      String lastFailureMessage = "Unknown error";

      for (String targetUrl : candidateUrls) {
        try {
          ResponseEntity<String> response = restClient.post()
              .uri(URI.create(targetUrl))
              .body(requestBody)
              .retrieve()
              .toEntity(String.class);
          if (embeddingPurpose) {
            ProviderTestResult result = testEmbeddingResponse(
                restClient, id, targetUrl, testModel, config, response.getBody());
            if (result.success()) {
              log.info("Provider embedding test succeeded: providerId={}, baseUrl={}, targetUrl={}, model={}, dimensions={}",
                  id, config.baseUrl(), targetUrl, testModel, result.dimensions());
            }
            return result;
          }
          log.info("Provider connectivity test succeeded: providerId={}, baseUrl={}, targetUrl={}, model={}",
              id, config.baseUrl(), targetUrl, testModel);
          return ProviderTestResult.builder()
              .success(true)
              .message("连接成功")
              .model(testModel)
              .build();
        } catch (RestClientResponseException e) {
          String responseBody = abbreviate(e.getResponseBodyAsString());
          lastFailureMessage = describeUpstreamFailure(e, targetUrl, responseBody, embeddingPurpose);
          log.warn(
              "Provider connectivity test failed with response: providerId={}, baseUrl={}, targetUrl={}, model={}, status={}, body={}",
              id,
              config.baseUrl(),
              targetUrl,
              testModel,
              e.getStatusCode().value(),
              responseBody,
              e
          );
        } catch (Exception e) {
          lastFailureMessage = String.format(
              "%s on %s: %s",
              e.getClass().getSimpleName(),
              targetUrl,
              e.getMessage()
          );
          log.warn(
              "Provider connectivity test failed: providerId={}, baseUrl={}, targetUrl={}, model={}, error={}",
              id,
              config.baseUrl(),
              targetUrl,
              testModel,
              e.getMessage(),
              e
          );
        }
      }
      return ProviderTestResult.builder()
          .success(false)
          .message("连接失败: " + lastFailureMessage)
          .model(testModel)
          .build();
    } catch (Exception e) {
      log.warn("Provider connectivity test setup failed: providerId={}, baseUrl={}, model={}, error={}",
          id, config.baseUrl(), testModel, e.getMessage(), e);
      return ProviderTestResult.builder()
          .success(false)
          .message("连接失败: " + e.getMessage())
          .model(testModel)
          .build();
    }
  }

  private String describeUpstreamFailure(
      RestClientResponseException e, String targetUrl, String responseBody, boolean embeddingPurpose) {
    String failure = String.format("HTTP %s on %s, body=%s", e.getStatusCode().value(), targetUrl, responseBody);
    // 400/404 多为模型与服务类型不匹配：向量模型不能走 chat/completions，聊天模型不能走 embeddings
    HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
    if (status == HttpStatus.BAD_REQUEST || status == HttpStatus.NOT_FOUND) {
      String hint = embeddingPurpose
          ? "请确认该模型是向量模型，且服务商在 Base URL 下提供 /embeddings 接口"
          : "请确认模型 ID 正确且为聊天模型；若它是向量模型，请把用途改为「向量」后再测试";
      return failure + "。" + hint;
    }
    return failure;
  }

  /**
   * 先请求不带 dimensions 的向量接口；原生维度与配置不一致时，再带 dimensions 重试一次，
   * 与运行时 DimensionAwareEmbeddingModel 的策略保持一致。
   */
  private ProviderTestResult testEmbeddingResponse(
      RestClient restClient, String providerId, String targetUrl, String model,
      ProviderRuntimeConfig config, String responseBody) {
    int expectedDimensions = resolveEmbeddingDimensions(config.embeddingDimensions());
    int nativeDimensions = extractEmbeddingDimension(responseBody);
    if (nativeDimensions <= 0) {
      return ProviderTestResult.builder()
          .success(false)
          .message("向量接口已响应，但响应中没有 data[0].embedding，无法确认向量能力")
          .model(model)
          .build();
    }
    if (nativeDimensions == expectedDimensions) {
      return embeddingSuccessResult(model, nativeDimensions, false);
    }

    // 原生维度与配置不一致：尝试用 dimensions 参数让服务商输出配置维度
    ResponseEntity<String> sizedResponse;
    try {
      sizedResponse = restClient.post()
          .uri(URI.create(targetUrl))
          .body(buildEmbeddingTestRequestBody(model, expectedDimensions))
          .retrieve()
          .toEntity(String.class);
    } catch (RestClientResponseException e) {
      log.warn(
          "Provider embedding test failed with dimensions parameter: providerId={}, targetUrl={}, model={}, status={}, body={}",
          providerId, targetUrl, model, e.getStatusCode().value(),
          abbreviate(e.getResponseBodyAsString()), e);
      return ProviderTestResult.builder()
          .success(false)
          .message(String.format(
              "向量模型 %s 原生返回 %d 维，服务商不接受 dimensions 参数（HTTP %s），与配置的 %d 维不一致；当前知识库索引要求 %d 维，请更换输出 %d 维的向量模型",
              model, nativeDimensions, e.getStatusCode().value(), expectedDimensions,
              INDEX_EMBEDDING_DIMENSIONS, INDEX_EMBEDDING_DIMENSIONS))
          .model(model)
          .dimensions(nativeDimensions)
          .build();
    }
    int sizedDimensions = extractEmbeddingDimension(sizedResponse.getBody());
    if (sizedDimensions == expectedDimensions) {
      return embeddingSuccessResult(model, sizedDimensions, true);
    }
    return ProviderTestResult.builder()
        .success(false)
        .message(String.format(
            "向量模型 %s 返回 %d 维，与配置的 %d 维不一致，且服务商未按 dimensions 参数调整；当前知识库索引要求 %d 维，请更换输出 %d 维的向量模型",
            model, sizedDimensions, expectedDimensions,
            INDEX_EMBEDDING_DIMENSIONS, INDEX_EMBEDDING_DIMENSIONS))
        .model(model)
        .dimensions(sizedDimensions)
        .build();
  }

  private ProviderTestResult embeddingSuccessResult(String model, int dimensions, boolean resized) {
    String message = String.format("连接成功，向量模型 %s 可用（%d 维%s）",
        model, dimensions, resized ? "，已通过 dimensions 参数调整" : "");
    if (dimensions != INDEX_EMBEDDING_DIMENSIONS) {
      message += String.format("；注意：当前知识库索引要求 %d 维，该模型不能用于知识库向量化",
          INDEX_EMBEDDING_DIMENSIONS);
    }
    return ProviderTestResult.builder()
        .success(true)
        .message(message)
        .model(model)
        .dimensions(dimensions)
        .build();
  }

  static int extractEmbeddingDimension(String responseBody) {
    if (responseBody == null || responseBody.isBlank()) {
      return 0;
    }
    try {
      JsonNode embedding = JSON.readTree(responseBody).path("data").path(0).path("embedding");
      return embedding.isArray() ? embedding.size() : 0;
    } catch (JacksonException e) {
      log.warn("Embedding test response is not valid JSON: {}", e.getMessage());
      return 0;
    }
  }

  // ===== YAML text editing (preserves comments & formatting) =====

  private void writeProviderToYaml(String id, ProviderConfig config, String envKey) {
    mutateYamlText(ErrorCode.PROVIDER_CONFIG_WRITE_FAILED, "写入 YAML 配置失败", editor -> {
      LinkedHashMap<String, Object> values = new LinkedHashMap<>();
      values.put("base-url", config.getBaseUrl());
      values.put("api-key", "${" + envKey + "}");
      // 用途单选：聊天用途只有 model，向量用途只有 embedding-model
      if (config.getModel() != null) {
        values.put("model", config.getModel());
      }
      if (config.getEmbeddingModel() != null) {
        values.put("embedding-model", config.getEmbeddingModel());
      }
      if (config.getEmbeddingDimensions() != null) {
        values.put("embedding-dimensions", config.getEmbeddingDimensions());
      }
      if (Boolean.TRUE.equals(config.getSupportsEmbedding())) {
        values.put("supports-embedding", true);
      }
      if (config.getTemperature() != null) {
        values.put("temperature", config.getTemperature());
      }
      editor.setBlock(new String[]{"app", "ai", "providers"}, id, values);
    });
  }

  private void removeProviderFromYaml(String id) {
    mutateYamlText(ErrorCode.PROVIDER_CONFIG_WRITE_FAILED, "删除 YAML 配置失败", editor -> {
      editor.removeSection(new String[]{"app", "ai", "providers"}, id);
    });
  }

  private void writeDefaultProviderToYaml(String defaultProvider) {
    mutateYamlText(ErrorCode.PROVIDER_CONFIG_WRITE_FAILED, "写入默认 Provider 配置失败", editor -> {
      editor.setScalar(new String[]{"app", "ai", "default-provider"}, defaultProvider);
      editor.removeSection(new String[]{"app", "ai"}, "module-defaults");
    });
  }

  private void writeAsrConfigToYaml(VoiceInterviewProperties.AsrConfig asr) {
    mutateYamlText(ErrorCode.VOICE_CONFIG_WRITE_FAILED, "写入 ASR 配置失败", editor -> {
      LinkedHashMap<String, Object> values = new LinkedHashMap<>();
      values.put("protocol", asr.getProtocol());
      values.put("url", asr.getUrl());
      values.put("model", asr.getModel());
      // HTTP 转写的密钥独立存放，未设置时回退到共享密钥
      values.put("api-key", isHttpTranscription(asr)
          ? "${" + HTTP_ASR_API_KEY_ENV + ":${" + SHARED_AUDIO_API_KEY_ENV + ":}}"
          : "${" + SHARED_AUDIO_API_KEY_ENV + "}");
      values.put("language", asr.getLanguage());
      values.put("format", asr.getFormat());
      values.put("sample-rate", asr.getSampleRate());
      values.put("enable-turn-detection", asr.isEnableTurnDetection());
      values.put("turn-detection-type", asr.getTurnDetectionType());
      values.put("turn-detection-threshold", asr.getTurnDetectionThreshold());
      values.put("turn-detection-silence-duration-ms", asr.getTurnDetectionSilenceDurationMs());
      values.put("vad-energy-threshold", asr.getVadEnergyThreshold());
      values.put("vad-min-speech-ms", asr.getVadMinSpeechMs());
      values.put("vad-max-segment-ms", asr.getVadMaxSegmentMs());
      editor.setBlock(new String[]{"app", "voice-interview"}, "asr", values);
    });
  }

  private static boolean isHttpTranscription(VoiceInterviewProperties.AsrConfig asr) {
    return asr.getProtocol() == AsrProtocol.HTTP_TRANSCRIPTION;
  }

  private void writeTtsConfigToYaml(VoiceInterviewProperties.OpenAiTtsConfig tts) {
    mutateYamlText(ErrorCode.VOICE_CONFIG_WRITE_FAILED, "写入 TTS 配置失败", editor -> {
      LinkedHashMap<String, Object> values = new LinkedHashMap<>();
      values.put("protocol", tts.getProtocol());
      values.put("base-url", tts.getBaseUrl());
      values.put("model", tts.getModel());
      values.put("api-key", "${PROVIDER_OPENAI_AUDIO_API_KEY}");
      values.put("voice", tts.getVoice());
      values.put("speed", tts.getSpeed());
      editor.setBlock(new String[]{"app", "voice-interview"}, "tts", values);
    });
  }

  private void writeRealtimeConfigToYaml(VoiceInterviewProperties.RealtimeConfig realtime) {
    mutateYamlText(ErrorCode.VOICE_CONFIG_WRITE_FAILED, "写入全双工语音配置失败", editor -> {
      LinkedHashMap<String, Object> values = new LinkedHashMap<>();
      values.put("enabled", realtime.isEnabled());
      values.put("base-url", realtime.getBaseUrl());
      values.put("model", realtime.getModel());
      values.put("api-key", "${PROVIDER_OPENAI_AUDIO_API_KEY}");
      values.put("voice", realtime.getVoice());
      values.put("transcription-model", realtime.getTranscriptionModel());
      values.put("language", realtime.getLanguage());
      values.put("turn-detection-type", realtime.getTurnDetectionType());
      values.put("turn-detection-threshold", realtime.getTurnDetectionThreshold());
      values.put("turn-detection-silence-duration-ms", realtime.getTurnDetectionSilenceDurationMs());
      editor.setBlock(new String[]{"app", "voice-interview"}, "realtime", values);
    });
  }

  private void mutateYamlText(ErrorCode errorCode, String errorMessage, Consumer<YamlTextEditor> mutator) {
    if (yamlPath == null || yamlPath.isBlank()) {
      log.warn("YAML path not configured, skip writing");
      return;
    }
    try {
      Path path = Path.of(yamlPath);
      List<String> lines;
      if (Files.exists(path)) {
        lines = new ArrayList<>(Files.readAllLines(path, StandardCharsets.UTF_8));
      } else {
        lines = new ArrayList<>();
      }

      YamlTextEditor editor = new YamlTextEditor(lines);
      mutator.accept(editor);

      String content = String.join("\n", editor.getLines());
      if (!content.endsWith("\n")) {
        content += "\n";
      }
      Files.writeString(path, content, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new BusinessException(errorCode, errorMessage + ": " + e.getMessage());
    }
  }

  // ===== .env file operations =====

  private void writeEnvValue(String key, String value) {
    if (envPath == null || envPath.isBlank()) return;
    try {
      Path path = Path.of(envPath);
      if (!Files.exists(path)) {
        Files.writeString(path, key + "=" + value + "\n", StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return;
      }
      String content = Files.readString(path, StandardCharsets.UTF_8);
      if (content.contains(key + "=")) {
        content = content.replaceAll("(?m)^" + Pattern.quote(key) + "=.*",
            Matcher.quoteReplacement(key + "=" + value));
      } else {
        if (!content.endsWith("\n")) {
          content += "\n";
        }
        content += key + "=" + value + "\n";
      }
      Files.writeString(path, content, StandardCharsets.UTF_8);
    } catch (IOException e) {
      log.warn("写入 .env 失败: {}", e.getMessage());
    }
  }

  private void updateEnvValue(String key, String value) {
    writeEnvValue(key, value);
  }

  private void removeFromEnv(String key) {
    if (envPath == null || envPath.isBlank()) return;
    try {
      Path path = Path.of(envPath);
      if (!Files.exists(path)) return;
      String content = Files.readString(path, StandardCharsets.UTF_8);
      content = content.replaceAll("(?m)^" + Pattern.quote(key) + "=.*\\R?", "");
      Files.writeString(path, content, StandardCharsets.UTF_8);
    } catch (IOException e) {
      log.warn("删除 .env 条目失败: {}", e.getMessage());
    }
  }

  // ===== YamlTextEditor: text-based YAML editing that preserves comments & formatting =====

  static class YamlTextEditor {
    private final List<String> lines;

    YamlTextEditor(List<String> lines) {
      this.lines = new ArrayList<>(lines);
    }

    List<String> getLines() {
      return lines;
    }

    void setScalar(String[] path, String value) {
      int searchFrom = path.length > 1
          ? ensureParents(Arrays.copyOf(path, path.length - 1))
          : 0;
      int indent = (path.length - 1) * 2;
      String key = path[path.length - 1];
      String newLine = " ".repeat(indent) + key + ": " + value;

      int found = findKey(key, indent, searchFrom);
      if (found >= 0) {
        lines.set(found, newLine);
      } else {
        int parentIndent = indent >= 2 ? indent - 2 : -1;
        int insertPos = findSectionEnd(searchFrom, parentIndent);
        lines.add(insertPos, newLine);
      }
    }

    void setBlock(String[] parentPath, String blockKey, LinkedHashMap<String, Object> values) {
      int parentSearchFrom = ensureParents(parentPath);
      int blockIndent = parentPath.length * 2;
      int valueIndent = blockIndent + 2;

      int blockLine = findKey(blockKey, blockIndent, parentSearchFrom);
      if (blockLine < 0) {
        int parentEnd = parentPath.length >= 1 ? blockIndent - 2 : -1;
        int insertPos = findSectionEnd(parentSearchFrom, parentEnd);
        lines.add(insertPos, " ".repeat(blockIndent) + blockKey + ":");
        blockLine = insertPos;
      }

      int blockEnd = findSectionEnd(blockLine + 1, blockIndent);

      for (Map.Entry<String, Object> entry : values.entrySet()) {
        String valueLine = " ".repeat(valueIndent) + entry.getKey() + ": " + formatValue(entry.getValue());
        int existing = findKeyInRange(entry.getKey(), valueIndent, blockLine + 1, blockEnd);
        if (existing >= 0) {
          lines.set(existing, valueLine);
        } else {
          lines.add(blockEnd, valueLine);
          blockEnd++;
        }
      }
    }

    void removeSection(String[] parentPath, String sectionKey) {
      int parentSearchFrom = navigateTo(parentPath);
      if (parentSearchFrom < 0) return;

      int sectionIndent = parentPath.length * 2;
      int sectionLine = findKey(sectionKey, sectionIndent, parentSearchFrom);
      if (sectionLine < 0) return;

      int endLine = sectionLine + 1;
      while (endLine < lines.size()) {
        String line = lines.get(endLine);
        if (line.isBlank()) { endLine++; continue; }
        if (indentOf(line) <= sectionIndent) break;
        endLine++;
      }

      for (int i = endLine - 1; i >= sectionLine; i--) {
        lines.remove(i);
      }
    }

    private int ensureParents(String[] path) {
      int searchFrom = 0;
      for (int i = 0; i < path.length; i++) {
        int indent = i * 2;
        int found = findKey(path[i], indent, searchFrom);
        if (found < 0) {
          int parentIndent = i > 0 ? indent - 2 : -1;
          int insertPos = findSectionEnd(searchFrom, parentIndent);
          lines.add(insertPos, " ".repeat(indent) + path[i] + ":");
          searchFrom = insertPos + 1;
        } else {
          searchFrom = found + 1;
        }
      }
      return searchFrom;
    }

    private int navigateTo(String[] path) {
      int searchFrom = 0;
      for (int i = 0; i < path.length; i++) {
        int indent = i * 2;
        int found = findKey(path[i], indent, searchFrom);
        if (found < 0) return -1;
        searchFrom = found + 1;
      }
      return searchFrom;
    }

    private int findKey(String key, int indent, int searchFrom) {
      String prefix = " ".repeat(indent) + key + ":";
      for (int i = searchFrom; i < lines.size(); i++) {
        String line = lines.get(i);
        if (line.isBlank() || line.trim().startsWith("#")) continue;
        if (line.startsWith(prefix)) return i;
        if (indentOf(line) < indent) break;
      }
      return -1;
    }

    private int findKeyInRange(String key, int indent, int start, int end) {
      String prefix = " ".repeat(indent) + key + ":";
      for (int i = start; i < end && i < lines.size(); i++) {
        String line = lines.get(i);
        if (line.isBlank() || line.trim().startsWith("#")) continue;
        if (line.startsWith(prefix)) return i;
        if (indentOf(line) < indent) break;
      }
      return -1;
    }

    private int findSectionEnd(int searchFrom, int parentIndent) {
      for (int i = searchFrom; i < lines.size(); i++) {
        String line = lines.get(i);
        if (line.isBlank() || line.trim().startsWith("#")) continue;
        if (indentOf(line) <= parentIndent) return i;
      }
      return lines.size();
    }

    private int indentOf(String line) {
      int count = 0;
      while (count < line.length() && line.charAt(count) == ' ') count++;
      return count;
    }

    private String formatValue(Object value) {
      if (value instanceof Boolean b) return b.toString();
      if (value instanceof Number n) return n.toString();
      return value.toString();
    }
  }

  private record ProviderRuntimeConfig(
      String baseUrl,
      String apiKey,
      String model,
      String embeddingModel,
      Integer embeddingDimensions,
      boolean supportsEmbedding,
      Double temperature
  ) {
  }
}
