package interview.guide.modules.voiceinterview.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI Realtime 兼容协议客户端：只负责服务端调用 /v1/realtime/client_secrets 签发临时凭证，
 * 以及设置页的连接测试。浏览器拿到临时凭证后通过 WebRTC 直连上游。
 */
@Slf4j
@Component
public class OpenAiRealtimeClient {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String DEFAULT_BASE_URL = "https://api.openai.com";
    private static final int MAX_ERROR_LENGTH = 300;

    public record ClientSecret(String value, Long expiresAt) {}

    /**
     * 为会话签发一个带配置的 Realtime 临时凭证。
     */
    public ClientSecret createClientSecret(VoiceInterviewProperties.RealtimeConfig config, String instructions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("session", buildSessionConfig(config, instructions));
        String responseBody = postClientSecrets(config, body);
        return parseClientSecret(responseBody);
    }

    /**
     * 设置页“测试连接”：只探测 client_secrets 能否成功签发凭证（验证 Key、模型与端点可达性）。
     */
    public ProviderTestResult testConnection(VoiceInterviewProperties.RealtimeConfig config) {
        String model = config != null ? config.getModel() : null;
        if (config == null || isBlank(config.getApiKey())) {
            return ProviderTestResult.builder()
                .success(false)
                .message("尚未配置全双工语音 API Key")
                .model(model)
                .build();
        }
        if (isBlank(model)) {
            return ProviderTestResult.builder()
                .success(false)
                .message("尚未配置全双工语音模型")
                .model(model)
                .build();
        }
        try {
            Map<String, Object> session = new LinkedHashMap<>();
            session.put("type", "realtime");
            session.put("model", model);
            if (!isBlank(config.getVoice())) {
                session.put("audio", Map.of("output", Map.of("voice", config.getVoice())));
            }
            Map<String, Object> body = Map.of("session", session);
            String responseBody = postClientSecrets(config, body);
            ClientSecret secret = parseClientSecret(responseBody);
            if (secret.value() == null || secret.value().isBlank()) {
                return ProviderTestResult.builder()
                    .success(false)
                    .message("上游未返回全双工语音临时凭证")
                    .model(model)
                    .build();
            }
            return ProviderTestResult.builder()
                .success(true)
                .message("连接成功，全双工模型 " + model + " 可用（已签发临时凭证）")
                .model(model)
                .build();
        } catch (BusinessException e) {
            return ProviderTestResult.builder()
                .success(false)
                .message(e.getMessage())
                .model(model)
                .build();
        } catch (Exception e) {
            log.warn("Realtime connection test failed: model={}, error={}", model, e.getMessage());
            return ProviderTestResult.builder()
                .success(false)
                .message("连接失败: " + e.getMessage())
                .model(model)
                .build();
        }
    }

    /**
     * 构造 client_secrets 请求中的 session 配置（GA Realtime 会话结构）。
     */
    static Map<String, Object> buildSessionConfig(
            VoiceInterviewProperties.RealtimeConfig config, String instructions) {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("type", "realtime");
        if (!isBlank(config.getModel())) {
            session.put("model", config.getModel());
        }
        if (!isBlank(instructions)) {
            session.put("instructions", instructions);
        }
        session.put("output_modalities", List.of("audio"));

        Map<String, Object> input = new LinkedHashMap<>();
        if (!isBlank(config.getTranscriptionModel())) {
            Map<String, Object> transcription = new LinkedHashMap<>();
            transcription.put("model", config.getTranscriptionModel());
            if (!isBlank(config.getLanguage())) {
                transcription.put("language", config.getLanguage());
            }
            input.put("transcription", transcription);
        }

        Map<String, Object> turnDetection = new LinkedHashMap<>();
        turnDetection.put("type", isBlank(config.getTurnDetectionType())
            ? "server_vad" : config.getTurnDetectionType());
        turnDetection.put("threshold", config.getTurnDetectionThreshold());
        turnDetection.put("prefix_padding_ms", config.getTurnDetectionPrefixPaddingMs());
        turnDetection.put("silence_duration_ms", config.getTurnDetectionSilenceDurationMs());
        // 服务端 VAD 检测到用户开口时自动打断当前回答，实现全双工 barge-in
        turnDetection.put("create_response", true);
        turnDetection.put("interrupt_response", true);
        input.put("turn_detection", turnDetection);
        session.put("audio", Map.of(
            "input", input,
            "output", buildOutputConfig(config)));
        return session;
    }

    private static Map<String, Object> buildOutputConfig(VoiceInterviewProperties.RealtimeConfig config) {
        Map<String, Object> output = new LinkedHashMap<>();
        if (!isBlank(config.getVoice())) {
            output.put("voice", config.getVoice());
        }
        return output;
    }

    private String postClientSecrets(
            VoiceInterviewProperties.RealtimeConfig config, Map<String, Object> requestBody) {
        if (config == null || isBlank(config.getApiKey())) {
            throw new BusinessException(ErrorCode.VOICE_REALTIME_CONFIG_INVALID, "尚未配置全双工语音 API Key");
        }
        String targetUrl = v1Base(config.getBaseUrl()) + "/realtime/client_secrets";
        try {
            HttpClientSettings settings = HttpClientSettings.defaults()
                .withConnectTimeout(Duration.ofSeconds(5))
                .withReadTimeout(Duration.ofSeconds(20))
                .withInetAddressFilter(
                    InetAddressFilter.externalAddresses()
                        .or(InetAddressFilter.adapt(InetAddress::isLoopbackAddress))
                        .or("198.18.0.0/15"));
            RestClient restClient = RestClient.builder()
                .defaultHeader("Authorization", "Bearer " + config.getApiKey())
                .requestFactory(ClientHttpRequestFactoryBuilder.jdk().build(settings))
                .build();
            String json = OBJECT_MAPPER.writeValueAsString(requestBody);
            ResponseEntity<String> response = restClient.post()
                .uri(URI.create(targetUrl))
                .contentType(MediaType.APPLICATION_JSON)
                .body(json)
                .retrieve()
                .toEntity(String.class);
            return response.getBody();
        } catch (RestClientResponseException e) {
            String responseBody = abbreviate(e.getResponseBodyAsString());
            log.warn("Realtime client_secrets failed: url={}, model={}, status={}, body={}",
                targetUrl, config.getModel(), e.getStatusCode().value(), responseBody);
            throw new BusinessException(ErrorCode.VOICE_REALTIME_TOKEN_FAILED,
                String.format("获取全双工语音凭证失败: HTTP %d %s", e.getStatusCode().value(), responseBody));
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Realtime client_secrets failed: url={}, model={}, error={}",
                targetUrl, config.getModel(), e.getMessage());
            throw new BusinessException(ErrorCode.VOICE_REALTIME_TOKEN_FAILED,
                "获取全双工语音凭证失败: " + e.getMessage());
        }
    }

    private ClientSecret parseClientSecret(String responseBody) {
        try {
            JsonNode root = OBJECT_MAPPER.readTree(responseBody == null ? "{}" : responseBody);
            String value = root.path("value").asText("");
            if (value.isBlank()) {
                throw new BusinessException(ErrorCode.VOICE_REALTIME_TOKEN_FAILED,
                    "上游未返回全双工语音临时凭证");
            }
            Long expiresAt = root.hasNonNull("expires_at") ? root.get("expires_at").asLong() : null;
            return new ClientSecret(value, expiresAt);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.VOICE_REALTIME_TOKEN_FAILED,
                "解析全双工语音临时凭证失败: " + e.getMessage());
        }
    }

    /**
     * 规范化 OpenAI API base：兼容配置为 https://api.openai.com 或 https://api.openai.com/v1。
     */
    public static String v1Base(String baseUrl) {
        String sanitized = baseUrl == null ? "" : baseUrl.trim();
        while (sanitized.endsWith("/")) {
            sanitized = sanitized.substring(0, sanitized.length() - 1);
        }
        if (sanitized.isBlank()) {
            sanitized = DEFAULT_BASE_URL;
        }
        return sanitized.endsWith("/v1") ? sanitized : sanitized + "/v1";
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String normalized = text.replaceAll("\\s+", " ").trim();
        return normalized.length() <= MAX_ERROR_LENGTH
            ? normalized : normalized.substring(0, MAX_ERROR_LENGTH) + "...";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
