package interview.guide.modules.voiceinterview.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("OpenAI Realtime 客户端")
class OpenAiRealtimeClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuthorization = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();

    private void startServer(int status, String responseBody) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", (HttpExchange exchange) -> {
            lastMethod.set(exchange.getRequestMethod());
            lastPath.set(exchange.getRequestURI().getPath());
            lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    private VoiceInterviewProperties.RealtimeConfig config() {
        VoiceInterviewProperties properties = new VoiceInterviewProperties();
        var config = properties.getRealtime();
        config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        config.setModel("gpt-realtime");
        config.setApiKey("sk-server-secret");
        config.setVoice("alloy");
        config.setTranscriptionModel("gpt-4o-transcribe");
        config.setLanguage("zh");
        config.setTurnDetectionType("server_vad");
        config.setTurnDetectionThreshold(0.6f);
        config.setTurnDetectionPrefixPaddingMs(300);
        config.setTurnDetectionSilenceDurationMs(700);
        return config;
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Nested
    @DisplayName("签发临时凭证")
    class CreateClientSecret {

        @Test
        @DisplayName("向 /v1/realtime/client_secrets 发送完整会话配置并解析临时凭证")
        void postsSessionConfigAndParsesSecret() throws Exception {
            startServer(200, """
                {"value":"ek_test_123","expires_at":1760000000,
                 "session":{"type":"realtime","model":"gpt-realtime"}}
                """);
            var config = config();
            var client = new OpenAiRealtimeClient();

            var secret = client.createClientSecret(config, "你是面试官");

            assertThat(lastMethod.get()).isEqualTo("POST");
            assertThat(lastPath.get()).isEqualTo("/v1/realtime/client_secrets");
            assertThat(lastAuthorization.get()).isEqualTo("Bearer sk-server-secret");
            assertThat(secret.value()).isEqualTo("ek_test_123");
            assertThat(secret.expiresAt()).isEqualTo(1760000000L);

            JsonNode body = MAPPER.readTree(lastBody.get());
            JsonNode session = body.path("session");
            assertThat(session.path("type").asText()).isEqualTo("realtime");
            assertThat(session.path("model").asText()).isEqualTo("gpt-realtime");
            assertThat(session.path("instructions").asText()).isEqualTo("你是面试官");
            assertThat(session.path("output_modalities").get(0).asText()).isEqualTo("audio");

            JsonNode input = session.path("audio").path("input");
            assertThat(input.path("transcription").path("model").asText())
                .isEqualTo("gpt-4o-transcribe");
            assertThat(input.path("transcription").path("language").asText()).isEqualTo("zh");
            JsonNode turnDetection = input.path("turn_detection");
            assertThat(turnDetection.path("type").asText()).isEqualTo("server_vad");
            assertThat(turnDetection.path("threshold").asDouble()).isEqualTo(0.6);
            assertThat(turnDetection.path("prefix_padding_ms").asInt()).isEqualTo(300);
            assertThat(turnDetection.path("silence_duration_ms").asInt()).isEqualTo(700);
            assertThat(turnDetection.path("create_response").asBoolean()).isTrue();
            assertThat(turnDetection.path("interrupt_response").asBoolean()).isTrue();

            assertThat(session.path("audio").path("output").path("voice").asText())
                .isEqualTo("alloy");
        }

        @Test
        @DisplayName("baseUrl 已带 /v1 时不重复拼接 /v1")
        void doesNotDuplicateV1Prefix() throws Exception {
            startServer(200, "{\"value\":\"ek_v1\",\"expires_at\":1}");
            var config = config();
            config.setBaseUrl(config.getBaseUrl() + "/v1");
            var client = new OpenAiRealtimeClient();

            var secret = client.createClientSecret(config, "instr");

            assertThat(secret.value()).isEqualTo("ek_v1");
            assertThat(lastPath.get()).isEqualTo("/v1/realtime/client_secrets");
        }

        @Test
        @DisplayName("上游返回错误时抛出业务异常且不泄露 API Key")
        void throwsBusinessExceptionOnUpstreamError() throws Exception {
            startServer(401, "{\"error\":{\"message\":\"Incorrect API key\"}}");
            var client = new OpenAiRealtimeClient();

            assertThatThrownBy(() -> client.createClientSecret(config(), "instr"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> {
                    BusinessException biz = (BusinessException) error;
                    assertThat(biz.getCode()).isEqualTo(ErrorCode.VOICE_REALTIME_TOKEN_FAILED.getCode());
                    assertThat(biz.getMessage()).contains("HTTP 401");
                    assertThat(biz.getMessage()).contains("Incorrect API key");
                    assertThat(biz.getMessage()).doesNotContain("sk-server-secret");
                });
        }

        @Test
        @DisplayName("上游未返回 value 时抛出业务异常")
        void throwsWhenValueMissing() throws Exception {
            startServer(200, "{\"expires_at\":1}");
            var client = new OpenAiRealtimeClient();

            assertThatThrownBy(() -> client.createClientSecret(config(), "instr"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                    .isEqualTo(ErrorCode.VOICE_REALTIME_TOKEN_FAILED.getCode()));
        }
    }

    @Nested
    @DisplayName("连接测试")
    class TestConnection {

        @Test
        @DisplayName("成功签发临时凭证时返回成功与模型信息")
        void returnsSuccessWhenUpstreamIssuesSecret() throws Exception {
            startServer(200, "{\"value\":\"ek_ok\",\"expires_at\":123}");
            var result = new OpenAiRealtimeClient().testConnection(config());

            assertThat(result.success()).isTrue();
            assertThat(result.model()).isEqualTo("gpt-realtime");
            assertThat(result.message()).contains("连接成功");
            JsonNode body = MAPPER.readTree(lastBody.get());
            assertThat(body.path("session").path("type").asText()).isEqualTo("realtime");
            assertThat(body.path("session").path("audio").path("output").path("voice").asText())
                .isEqualTo("alloy");
        }

        @Test
        @DisplayName("未配置 API Key 时直接返回失败且不发起请求")
        void failsWithoutApiKey() {
            var config = new VoiceInterviewProperties().getRealtime();
            config.setApiKey("");

            ProviderTestResult result = new OpenAiRealtimeClient().testConnection(config);

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("尚未配置全双工语音 API Key");
            assertThat(server).isNull();
        }

        @Test
        @DisplayName("上游返回 401 时返回失败并包含状态码")
        void failsWhenUpstreamRejectsKey() throws IOException {
            startServer(401, "{\"error\":{\"message\":\"invalid key\"}}");

            ProviderTestResult result = new OpenAiRealtimeClient().testConnection(config());

            assertThat(result.success()).isFalse();
            assertThat(result.message()).contains("HTTP 401");
        }
    }

    @Test
    @DisplayName("v1Base 规范化 baseUrl")
    void normalizesV1Base() {
        assertThat(OpenAiRealtimeClient.v1Base("https://api.openai.com"))
            .isEqualTo("https://api.openai.com/v1");
        assertThat(OpenAiRealtimeClient.v1Base("https://api.openai.com/"))
            .isEqualTo("https://api.openai.com/v1");
        assertThat(OpenAiRealtimeClient.v1Base("https://api.openai.com/v1/"))
            .isEqualTo("https://api.openai.com/v1");
        assertThat(OpenAiRealtimeClient.v1Base(null))
            .isEqualTo("https://api.openai.com/v1");
        assertThat(OpenAiRealtimeClient.v1Base("  "))
            .isEqualTo("https://api.openai.com/v1");
    }

    @Test
    @DisplayName("buildSessionConfig 在未配置转写模型时不发送 transcription")
    void omitsTranscriptionWhenNotConfigured() {
        VoiceInterviewProperties properties = new VoiceInterviewProperties();
        var config = properties.getRealtime();
        config.setTranscriptionModel("");

        Map<String, Object> session = OpenAiRealtimeClient.buildSessionConfig(config, "instr");

        @SuppressWarnings("unchecked")
        Map<String, Object> audio = (Map<String, Object>) session.get("audio");
        @SuppressWarnings("unchecked")
        Map<String, Object> input = (Map<String, Object>) audio.get("input");
        assertThat(input).doesNotContainKey("transcription");
    }
}
