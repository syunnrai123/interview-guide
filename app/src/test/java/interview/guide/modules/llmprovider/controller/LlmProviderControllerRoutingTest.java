package interview.guide.modules.llmprovider.controller;

import interview.guide.common.exception.ErrorCode;
import interview.guide.common.exception.GlobalExceptionHandler;
import interview.guide.modules.llmprovider.dto.ProviderDTO;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.service.LlmProviderConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URI;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 前端会把含斜杠的 Provider ID（如 BAAI/bge-m3）编码为 %2F；反向代理可能把它解码回真实斜杠。
 * 两种形式都必须定位到同一条配置，而不是 404。
 */
@DisplayName("含斜杠的 Provider ID 路由")
class LlmProviderControllerRoutingTest {

  private static final String SLASH_ID = "BAAI/bge-m3";

  private LlmProviderConfigService configService;
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    configService = mock(LlmProviderConfigService.class);
    mvc = MockMvcBuilders.standaloneSetup(new LlmProviderController(configService))
        .setControllerAdvice(new GlobalExceptionHandler())
        .build();
  }

  @Test
  @DisplayName("编码后的 %2F 与未编码的多段路径都能定位到同一个 Provider")
  void resolvesSlashIdInEncodedAndPlainForms() throws Exception {
    when(configService.getProvider(SLASH_ID)).thenReturn(
        ProviderDTO.builder().id(SLASH_ID).supportsEmbedding(true).embeddingModel(SLASH_ID).build());

    for (URI uri : List.of(URI.create("/api/llm-provider/BAAI%2Fbge-m3"),
        URI.create("/api/llm-provider/BAAI/bge-m3"))) {
      mvc.perform(get(uri))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.id").value(SLASH_ID));
    }

    verify(configService, times(2)).getProvider(SLASH_ID);
  }

  @Test
  @DisplayName("更新、删除与测试连接同样支持含斜杠的 ID")
  void routesMutationsForSlashId() throws Exception {
    when(configService.testProvider(SLASH_ID)).thenReturn(ProviderTestResult.builder()
        .success(true).message("连接成功").model(SLASH_ID).dimensions(1024).build());

    mvc.perform(put(URI.create("/api/llm-provider/BAAI%2Fbge-m3"))
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isOk());
    mvc.perform(delete(URI.create("/api/llm-provider/BAAI/bge-m3")))
        .andExpect(status().isOk());
    mvc.perform(post(URI.create("/api/llm-provider/BAAI%2Fbge-m3/test")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.dimensions").value(1024));
    mvc.perform(post(URI.create("/api/llm-provider/BAAI/bge-m3/test")))
        .andExpect(status().isOk());

    verify(configService).updateProvider(eq(SLASH_ID), any());
    verify(configService).deleteProvider(SLASH_ID);
    verify(configService, times(2)).testProvider(SLASH_ID);
  }

  @Test
  @DisplayName("固定路由不会被多段捕获抢占")
  void literalRoutesStillWin() throws Exception {
    mvc.perform(post(URI.create("/api/llm-provider/reload")))
        .andExpect(status().isOk());
    mvc.perform(get(URI.create("/api/llm-provider/list")))
        .andExpect(status().isOk());
    mvc.perform(post(URI.create("/api/llm-provider/voice/asr/test")))
        .andExpect(status().isOk());
    mvc.perform(post(URI.create("/api/llm-provider/voice/realtime/test")))
        .andExpect(status().isOk());
    mvc.perform(get(URI.create("/api/llm-provider/voice/realtime")))
        .andExpect(status().isOk());
    mvc.perform(post(URI.create("/api/llm-provider/voice/tts/test")))
        .andExpect(status().isOk());
    mvc.perform(get(URI.create("/api/llm-provider/voice/tts/edge-voices")))
        .andExpect(status().isOk());

    verify(configService).reloadProviders();
    verify(configService).listProviders();
    verify(configService).testAsrConfig();
    verify(configService).testRealtimeConfig();
    verify(configService).getRealtimeConfig();
    verify(configService).testTtsConfig();
    verify(configService).listEdgeTtsVoices();
    verify(configService, times(0)).getProvider(any());
    verify(configService, times(0)).testProvider(any());
  }

  @Test
  @DisplayName("不以 /test 结尾的 POST 多段路径按接口不存在处理")
  void rejectsUnknownPostTarget() throws Exception {
    mvc.perform(post(URI.create("/api/llm-provider/unknown/action")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.getCode()));
  }

  @Test
  @DisplayName("单段 ID 的行为保持不变")
  void stillSupportsSingleSegmentId() throws Exception {
    when(configService.getProvider("dashscope")).thenReturn(ProviderDTO.builder().id("dashscope").build());

    mvc.perform(get("/api/llm-provider/dashscope"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.id").value("dashscope"));
    mvc.perform(post("/api/llm-provider/dashscope/test"))
        .andExpect(status().isOk());

    verify(configService).getProvider("dashscope");
    verify(configService).testProvider("dashscope");
  }
}
