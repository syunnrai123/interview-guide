package interview.guide.modules.llmprovider.controller;

import interview.guide.common.config.SecurityConfig;
import interview.guide.common.config.WebServerConfig;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.exception.GlobalExceptionHandler;
import interview.guide.modules.auth.model.AccountPrincipal;
import interview.guide.modules.auth.model.AccountRole;
import interview.guide.modules.auth.model.UserAccountEntity;
import interview.guide.modules.auth.service.AccountService;
import interview.guide.modules.llmprovider.dto.ProviderDTO;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.service.LlmProviderConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 真实 Tomcat + Spring Security 链路上的含斜杠 Provider ID。
 *
 * <p>Tomcat 11 默认对路径中的 %2F 返回 400，Spring Security 的 StrictHttpFirewall 默认也会拒绝它；
 * 这两层放行后，前端 encodeURIComponent 得到的地址才能到达 Controller。
 */
// 不要在这里设置 logging.level.*：Spring Boot 的日志级别不会随测试上下文关闭而恢复，会泄漏到同一 JVM 的后续测试
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    classes = SlashIdRoutingIntegrationTest.Config.class,
    properties = "app.auth.enabled=false")
@DisplayName("真实服务器链路上的含斜杠 Provider ID")
class SlashIdRoutingIntegrationTest {

  private static final String SLASH_ID = "BAAI/bge-m3";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort
  private int port;

  @Autowired
  private LlmProviderConfigService configService;

  @Autowired
  private AccountService accountService;

  @BeforeEach
  void setUp() {
    // 上下文在多个测试间复用，Mock 也随之共享，先清掉上一个测试留下的调用记录
    reset(configService, accountService);
    // 单人模式下每个请求都由该过滤器补一个主体
    UserAccountEntity admin = new UserAccountEntity();
    admin.setId(1L);
    admin.setUsername("admin");
    admin.setRole(AccountRole.ADMIN);
    admin.setEnabled(true);
    when(accountService.getSingleUserPrincipal()).thenReturn(new AccountPrincipal(admin));
  }

  @Test
  @DisplayName("前端编码的 %2F 与反代解码后的真实斜杠都能读取到同一条配置")
  void encodedAndPlainSlashBothReachProvider() throws Exception {
    when(configService.getProvider(SLASH_ID)).thenReturn(
        ProviderDTO.builder().id(SLASH_ID).supportsEmbedding(true).embeddingModel(SLASH_ID).build());

    HttpResponse<String> encoded = send("GET", "/api/llm-provider/BAAI%2Fbge-m3");
    HttpResponse<String> plain = send("GET", "/api/llm-provider/BAAI/bge-m3");

    assertThat(encoded.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(encoded.body()).path("data").path("id").asString()).isEqualTo(SLASH_ID);
    assertThat(plain.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(plain.body()).path("data").path("id").asString()).isEqualTo(SLASH_ID);
    verify(configService, never()).getProvider("BAAI");
  }

  @Test
  @DisplayName("保存后的更新、删除与测试连接同样可达")
  void mutationsAndTestReachSlashIdProvider() throws Exception {
    when(configService.testProvider(SLASH_ID)).thenReturn(ProviderTestResult.builder()
        .success(true).message("连接成功").model(SLASH_ID).dimensions(1024).build());

    HttpResponse<String> update = send("PUT", "/api/llm-provider/BAAI%2Fbge-m3");
    HttpResponse<String> test = send("POST", "/api/llm-provider/BAAI%2Fbge-m3/test");
    HttpResponse<String> remove = send("DELETE", "/api/llm-provider/BAAI%2Fbge-m3");

    assertThat(update.statusCode()).isEqualTo(200);
    assertThat(test.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(test.body()).path("data").path("dimensions").asInt()).isEqualTo(1024);
    assertThat(remove.statusCode()).isEqualTo(200);
    verify(configService).updateProvider(eq(SLASH_ID), any());
    verify(configService).testProvider(SLASH_ID);
    verify(configService).deleteProvider(SLASH_ID);
  }

  @Test
  @DisplayName("固定路由不被多段捕获抢占，未知 POST 路径按接口不存在处理")
  void literalRoutesStillWin() throws Exception {
    HttpResponse<String> reload = send("POST", "/api/llm-provider/reload");
    HttpResponse<String> unknown = send("POST", "/api/llm-provider/unknown/action");

    assertThat(reload.statusCode()).isEqualTo(200);
    verify(configService).reloadProviders();
    assertThat(unknown.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(unknown.body()).path("code").asInt()).isEqualTo(ErrorCode.NOT_FOUND.getCode());
    verify(configService, never()).testProvider(any());
  }

  private HttpResponse<String> send(String method, String rawPath) throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + rawPath))
        .header("Content-Type", "application/json");
    if ("GET".equals(method)) {
      request.GET();
    } else {
      request.method(method, HttpRequest.BodyPublishers.ofString("{}"));
    }
    return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  @Configuration(proxyBeanMethods = false)
  @ImportAutoConfiguration({
      TomcatServletWebServerAutoConfiguration.class,
      DispatcherServletAutoConfiguration.class,
      WebMvcAutoConfiguration.class,
      HttpMessageConvertersAutoConfiguration.class,
      JacksonAutoConfiguration.class,
      SecurityAutoConfiguration.class,
      SecurityFilterAutoConfiguration.class,
      ServletWebSecurityAutoConfiguration.class})
  @Import({LlmProviderController.class, GlobalExceptionHandler.class, SecurityConfig.class, WebServerConfig.class})
  static class Config {

    @Bean
    LlmProviderConfigService llmProviderConfigService() {
      return mock(LlmProviderConfigService.class);
    }

    @Bean
    AccountService accountService() {
      return mock(AccountService.class);
    }
  }
}
