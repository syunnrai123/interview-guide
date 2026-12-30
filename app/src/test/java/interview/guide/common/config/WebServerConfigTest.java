package interview.guide.common.config;

import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Tomcat 对编码斜杠的处理")
class WebServerConfigTest {

  @Test
  @DisplayName("Tomcat 11 默认拒绝 %2F，定制后改为解码成真实斜杠交给多段捕获处理")
  void customizerSwitchesEncodedSolidusToDecoded() {
    Connector connector = new Connector();
    assertThat(connector.getEncodedSolidusHandling()).isEqualTo("reject");

    new WebServerConfig().encodedSolidusDecoded().customize(connector);

    assertThat(connector.getEncodedSolidusHandling()).isEqualTo("decode");
  }
}
