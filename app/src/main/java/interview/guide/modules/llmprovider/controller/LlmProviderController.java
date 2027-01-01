package interview.guide.modules.llmprovider.controller;

import interview.guide.common.annotation.RateLimit;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.result.Result;
import interview.guide.modules.llmprovider.dto.AsrConfigDTO;
import interview.guide.modules.llmprovider.dto.AsrConfigRequest;
import interview.guide.modules.llmprovider.dto.CreateProviderRequest;
import interview.guide.modules.llmprovider.dto.DefaultProviderDTO;
import interview.guide.modules.llmprovider.dto.DefaultProviderResponse;
import interview.guide.modules.llmprovider.dto.EdgeVoiceDTO;
import interview.guide.modules.llmprovider.dto.ProviderDTO;
import interview.guide.modules.llmprovider.dto.ProviderPresetResponse;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.RealtimeConfigDTO;
import interview.guide.modules.llmprovider.dto.RealtimeConfigRequest;
import interview.guide.modules.llmprovider.dto.TtsConfigDTO;
import interview.guide.modules.llmprovider.dto.TtsConfigRequest;
import interview.guide.modules.llmprovider.dto.UpdateProviderRequest;
import interview.guide.modules.llmprovider.service.LlmProviderConfigService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/llm-provider")
@RequiredArgsConstructor
@Slf4j
public class LlmProviderController {

  private final LlmProviderConfigService configService;

  @GetMapping("/catalog/presets")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 30)
  public Result<Map<String, ProviderPresetResponse>> getPresets() {
    return Result.success(configService.getPresets());
  }

  @GetMapping("/list")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 30)
  public Result<List<ProviderDTO>> listProviders() {
    return Result.success(configService.listProviders());
  }

  // Provider ID 允许含斜杠（如 BAAI/bge-m3）。前端以 %2F 编码，Tomcat 与反向代理都会把它解码成真实斜杠，
  // 路径因此变为多段，由 /{*id} 捕获剩余路径后还原出完整 ID。
  // 注意 /{*id} 必须位于模式末尾，因此测试连接改为 /{*target} 并要求以 /test 结尾。

  @GetMapping("/{*id}")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 30)
  public Result<ProviderDTO> getProvider(@PathVariable String id) {
    return Result.success(configService.getProvider(pathId(id)));
  }

  @PostMapping
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 5)
  public Result<Void> createProvider(@RequestBody @Valid CreateProviderRequest request) {
    configService.createProvider(request);
    return Result.success();
  }

  @PutMapping("/{*id}")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 5)
  public Result<Void> updateProvider(@PathVariable String id,
      @RequestBody UpdateProviderRequest request) {
    configService.updateProvider(pathId(id), request);
    return Result.success();
  }

  @DeleteMapping("/{*id}")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 5)
  public Result<Void> deleteProvider(@PathVariable String id) {
    configService.deleteProvider(pathId(id));
    return Result.success();
  }

  @PostMapping("/{*target}")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 10)
  public Result<ProviderTestResult> testProvider(@PathVariable String target) {
    String captured = pathId(target);
    if (!captured.endsWith("/test")) {
      throw new BusinessException(ErrorCode.NOT_FOUND, "API 接口不存在");
    }
    return Result.success(configService.testProvider(captured.substring(0, captured.length() - "/test".length())));
  }

  @PostMapping("/reload")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 5)
  public Result<Void> reloadProviders() {
    configService.reloadProviders();
    return Result.success();
  }

  @GetMapping("/default-provider")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 30)
  public Result<DefaultProviderResponse> getDefaultProvider() {
    return Result.success(configService.getDefaultProvider());
  }

  @PutMapping("/default-provider")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 5)
  public Result<Void> updateDefaultProvider(@RequestBody DefaultProviderDTO request) {
    configService.updateDefaultProvider(request);
    return Result.success();
  }

  @PutMapping("/default-embedding-provider")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 5)
  public Result<Void> updateDefaultEmbeddingProvider(@RequestBody DefaultProviderDTO request) {
    configService.updateDefaultEmbeddingProvider(request);
    return Result.success();
  }

  // ===== Voice ASR/TTS Config =====

  @GetMapping("/voice/asr")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 30)
  public Result<AsrConfigDTO> getAsrConfig() {
    return Result.success(configService.getAsrConfig());
  }

  @PutMapping("/voice/asr")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 5)
  public Result<Void> updateAsrConfig(@RequestBody AsrConfigRequest request) {
    configService.updateAsrConfig(request);
    return Result.success();
  }

  @GetMapping("/voice/tts")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 30)
  public Result<TtsConfigDTO> getTtsConfig() {
    return Result.success(configService.getTtsConfig());
  }

  @PutMapping("/voice/tts")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 5)
  public Result<Void> updateTtsConfig(@RequestBody TtsConfigRequest request) {
    configService.updateTtsConfig(request);
    return Result.success();
  }

  @PostMapping("/voice/tts/test")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 10)
  public Result<ProviderTestResult> testTtsConfig() {
    return Result.success(configService.testTtsConfig());
  }

  @GetMapping("/voice/tts/edge-voices")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 30)
  public Result<List<EdgeVoiceDTO>> listEdgeTtsVoices() {
    return Result.success(configService.listEdgeTtsVoices());
  }

  @PostMapping("/voice/asr/test")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 10)
  public Result<ProviderTestResult> testAsrConfig() {
    return Result.success(configService.testAsrConfig());
  }

  // ===== Voice Realtime (Full Duplex) Config =====

  @GetMapping("/voice/realtime")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 30)
  public Result<RealtimeConfigDTO> getRealtimeConfig() {
    return Result.success(configService.getRealtimeConfig());
  }

  @PutMapping("/voice/realtime")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 5)
  public Result<Void> updateRealtimeConfig(@RequestBody RealtimeConfigRequest request) {
    configService.updateRealtimeConfig(request);
    return Result.success();
  }

  @PostMapping("/voice/realtime/test")
  @RateLimit(dimension = RateLimit.Dimension.GLOBAL, count = 10)
  public Result<ProviderTestResult> testRealtimeConfig() {
    return Result.success(configService.testRealtimeConfig());
  }

  /** 多段捕获的变量可能带前导 /，仅去掉首尾分隔符，保留 ID 内部的斜杠。 */
  private static String pathId(String captured) {
    String id = captured == null ? "" : captured;
    while (id.startsWith("/")) {
      id = id.substring(1);
    }
    while (id.endsWith("/")) {
      id = id.substring(0, id.length() - 1);
    }
    return id;
  }
}
