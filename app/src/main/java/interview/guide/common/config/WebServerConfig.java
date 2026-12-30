package interview.guide.common.config;

import org.springframework.boot.tomcat.TomcatConnectorCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class WebServerConfig {

  // Tomcat 11 默认拒绝路径中的 %2F（返回 400）。Provider ID 允许含斜杠（如 BAAI/bge-m3），前端以 %2F 编码，
  // 这里让容器把它解码成真实斜杠，再由 Controller 的多段捕获 /{*id} 还原 ID。
  // 不用 passthrough：那样 Servlet Path 会保留字面 %2F，被 Spring Security 7 的防火墙当作双重编码拒绝。
  @Bean
  TomcatConnectorCustomizer encodedSolidusDecoded() {
    return connector -> connector.setEncodedSolidusHandling("decode");
  }
}
