package interview.guide.modules.voiceinterview.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import interview.guide.common.log.ErrorLogSanitizer;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * OpenAI Realtime 兼容协议的流式 ASR 服务（WebSocket）。
 *
 * 通过 {@code session.update} 配置服务端 VAD，用 {@code input_audio_buffer.append}
 * 推送 Base64 编码的 PCM 音频；从 {@code conversation.item.input_audio_transcription.completed}
 * 等事件中提取定稿与实时字幕，事件解析对主流 OpenAI Realtime 兼容服务保持宽容。
 *
 * 多会话管理、重连与缺 Key 保护逻辑与原 DashScope 实现保持一致。
 */
@Slf4j
@Service
public class RealtimeAsrService {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    // Runtime configuration values (loaded from VoiceInterviewProperties; setters kept for tests)
    private String url;

    private String model;

    private String apiKey;

    private String language;

    private String format;

    private Integer sampleRate;

    private Boolean enableTurnDetection;

    private String turnDetectionType;

    private Float turnDetectionThreshold;

    private Integer turnDetectionSilenceDurationMs;

    private final OkHttpClient httpClient;

    // 存在两个构造器（包私有版本供测试注入），必须显式标注 Spring 容器使用哪个
    @Autowired
    public RealtimeAsrService(VoiceInterviewProperties voiceInterviewProperties) {
        this(voiceInterviewProperties, defaultHttpClient(voiceInterviewProperties));
    }

    RealtimeAsrService(VoiceInterviewProperties voiceInterviewProperties, OkHttpClient httpClient) {
        applyAsrConfig(voiceInterviewProperties.getAsr());
        this.httpClient = httpClient;
    }

    private static OkHttpClient defaultHttpClient(VoiceInterviewProperties voiceInterviewProperties) {
        int connectTimeout = Math.max(5, voiceInterviewProperties.getTtsConnectTimeoutSeconds());
        return new OkHttpClient.Builder()
            .connectTimeout(connectTimeout, TimeUnit.SECONDS)
            // WebSocket 长连接不能设读超时，空闲保活交给 ping/pong
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build();
    }

    public void reload(VoiceInterviewProperties voiceInterviewProperties) {
        applyAsrConfig(voiceInterviewProperties.getAsr());
        log.info("RealtimeAsrService reloaded: model={}, url={}", model, url);
    }

    private void applyAsrConfig(VoiceInterviewProperties.AsrConfig asr) {
        this.url = asr.getUrl();
        this.model = asr.getModel();
        this.apiKey = asr.getApiKey();
        this.language = asr.getLanguage();
        this.format = asr.getFormat();
        this.sampleRate = asr.getSampleRate();
        this.enableTurnDetection = asr.isEnableTurnDetection();
        this.turnDetectionType = asr.getTurnDetectionType();
        this.turnDetectionThreshold = asr.getTurnDetectionThreshold();
        this.turnDetectionSilenceDurationMs = asr.getTurnDetectionSilenceDurationMs();
    }

    /**
     * Active ASR sessions map.
     * Key: session ID (user-provided identifier)
     * Value: AsrSession containing the WebSocket connection and callbacks
     */
    private final Map<String, AsrSession> sessions = new ConcurrentHashMap<>();

    /** 防止同一 interview sessionId 上并发 stop/start；并在重连时与 {@link #sessionLocks} 配合 */
    private final ConcurrentHashMap<String, Object> sessionLocks = new ConcurrentHashMap<>();

    private Object lockForSession(String sessionId) {
        return sessionLocks.computeIfAbsent(sessionId, k -> new Object());
    }

    /**
     * Initialize the ASR service.
     * This method is automatically called by Spring after the service is constructed
     * and all configuration values have been loaded from VoiceInterviewProperties.
     */
    @PostConstruct
    public void init() {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            log.info("OpenAI 兼容 ASR 尚未配置 API Key");
            return;
        }
        log.info("RealtimeAsrService initialized with model: {}, url: {}", model, url);
    }

    /**
     * Start a new transcription session.
     *
     * This method opens a WebSocket connection to the OpenAI Realtime compatible service
     * and sends a {@code session.update} to enable server-side VAD transcription.
     * When speech is detected and transcribed, the {@code onFinal} callback is invoked
     * with the transcribed text; partial transcripts are forwarded via {@code onPartial}.
     *
     * @param sessionId Unique identifier for this session
     * @param onFinal Callback when a sentence/segment is finalized
     * @param onError Callback invoked when errors occur
     * @throws IllegalStateException if session already exists or service not initialized
     */
    public void startTranscription(String sessionId, Consumer<String> onFinal, Consumer<Throwable> onError) {
        startTranscription(sessionId, onFinal, null, onError);
    }

    /**
     * Same as {@link #startTranscription(String, Consumer, Consumer)} but forwards partial transcripts
     * for live subtitles when the endpoint provides them.
     *
     * @param onPartial May be null if partials are not needed
     */
    public void startTranscription(
            String sessionId,
            Consumer<String> onFinal,
            Consumer<String> onPartial,
            Consumer<Throwable> onError) {
        startTranscription(sessionId, onFinal, onPartial, null, onError);
    }

    public void startTranscription(
            String sessionId,
            Consumer<String> onFinal,
            Consumer<String> onPartial,
            Runnable onReady,
            Consumer<Throwable> onError) {
        synchronized (lockForSession(sessionId)) {
            startTranscriptionLocked(sessionId, onFinal, onPartial, onReady, onError);
        }
    }

    /**
     * 停止旧连接并重新建立（用于 ASR WebSocket 被服务端关闭后恢复识别）。
     */
    public void restartTranscription(
            String sessionId,
            Consumer<String> onFinal,
            Consumer<String> onPartial,
            Consumer<Throwable> onError) {
        restartTranscription(sessionId, onFinal, onPartial, null, onError);
    }

    public void restartTranscription(
            String sessionId,
            Consumer<String> onFinal,
            Consumer<String> onPartial,
            Runnable onReady,
            Consumer<Throwable> onError) {
        synchronized (lockForSession(sessionId)) {
            log.info("[Session: {}] Restarting realtime ASR (stop + start)", sessionId);
            stopTranscription(sessionId);
            if (reportMissingKey(onError)) return;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            startTranscriptionLocked(sessionId, onFinal, onPartial, onReady, onError);

            if (!sessions.containsKey(sessionId)) return;

            // Verify reconnection succeeded
            for (int attempt = 0; attempt < 10; attempt++) {
                try {
                    Thread.sleep(100);
                    AsrSession newSession = sessions.get(sessionId);
                    if (newSession != null && newSession.isReady()) {
                        log.info("[Session: {}] ASR reconnection verified successfully", sessionId);
                        return;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.warn("[Session: {}] ASR reconnection verification interrupted", sessionId);
                    return;
                }
            }

            log.warn("[Session: {}] ASR reconnection may not be fully ready after 1 second", sessionId);
        }
    }

    public static final class MissingApiKeyException extends IllegalStateException {
        public MissingApiKeyException() {
            super("请先配置 ASR API Key");
        }
    }

    private boolean reportMissingKey(Consumer<Throwable> onError) {
        if (apiKey != null && !apiKey.isBlank()) return false;
        onError.accept(new MissingApiKeyException());
        return true;
    }

    private void startTranscriptionLocked(
            String sessionId,
            Consumer<String> onFinal,
            Consumer<String> onPartial,
            Runnable onReady,
            Consumer<Throwable> onError) {
        if (reportMissingKey(onError)) {
            return;
        }
        if (sessions.containsKey(sessionId)) {
            throw new IllegalStateException("Session already exists: " + sessionId);
        }

        AsrSession asrSession = new AsrSession(onFinal, onPartial, onReady, onError);
        // Store session in map BEFORE connecting to ensure hasActiveSession() returns true
        sessions.put(sessionId, asrSession);

        try {
            WebSocketListener listener = new SessionWebSocketListener(sessionId, asrSession);
            Request request = buildRequest();
            WebSocket webSocket = httpClient.newWebSocket(request, listener);
            asrSession.bind(webSocket);
        } catch (Exception e) {
            String errorMsg = "Failed to create transcription session: " + sessionId;
            log.error(errorMsg, e);
            sessions.compute(sessionId, (id, existing) -> existing == asrSession ? null : existing);
            onError.accept(new IllegalStateException(errorMsg, e));
            throw new IllegalStateException(errorMsg, e);
        }
    }

    private Request buildRequest() {
        String endpoint = url;
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalStateException("ASR WebSocket endpoint is not configured");
        }
        // OpenAI Realtime 协议通过 query 参数指定模型；端点已有 query 时用 & 追加
        endpoint += (endpoint.contains("?") ? "&" : "?") + "model=" + model;
        return new Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer " + apiKey)
            .header("OpenAI-Beta", "realtime=v1")
            .build();
    }

    /**
     * Send audio data to the ASR service for transcription.
     *
     * The audio data is Base64-encoded and sent as an
     * {@code input_audio_buffer.append} client event. With server-side VAD
     * enabled, the service automatically detects speech segments and emits
     * transcription results when silence is detected.
     *
     * @param sessionId Session identifier
     * @param audioData Raw PCM audio bytes
     * @throws IllegalStateException if session does not exist
     */
    public void sendAudio(String sessionId, byte[] audioData) {
        AsrSession session = sessions.get(sessionId);
        if (session == null) {
            throw new IllegalStateException("No active session found: " + sessionId);
        }

        try {
            if (!session.awaitReady(1200)) {
                throw new IllegalStateException("ASR session not ready: " + sessionId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ASR session ready wait interrupted: " + sessionId, e);
        }

        try {
            String audioBase64 = Base64.getEncoder().encodeToString(audioData);
            ObjectNode event = OBJECT_MAPPER.createObjectNode();
            event.put("type", "input_audio_buffer.append");
            event.put("audio", audioBase64);
            if (!session.send(OBJECT_MAPPER.writeValueAsString(event))) {
                throw new IllegalStateException("ASR WebSocket is closed: " + sessionId);
            }
            log.trace("[Session: {}] Sent {} bytes of audio data", sessionId, audioData.length);
        } catch (IllegalStateException e) {
            // 抛出以便 WebSocket 层执行 restartTranscription；不在此重复 onError 避免用户先看到红条再恢复
            throw e;
        } catch (Exception e) {
            log.error("[Session: {}] appendAudio failed (upstream may reconnect)", sessionId, e);
            throw new IllegalStateException("ASR append failed: " + sessionId, e);
        }
    }

    /**
     * Stop transcription and close the session.
     *
     * @param sessionId Session identifier
     */
    public void stopTranscription(String sessionId) {
        synchronized (lockForSession(sessionId)) {
            AsrSession session = sessions.remove(sessionId);
            // Clean up the session lock to prevent memory leak
            sessionLocks.remove(sessionId);
            if (session == null) {
                log.warn("[Session: {}] Attempted to stop non-existent session", sessionId);
                return;
            }

            session.close();
            log.info("[Session: {}] Transcription session stopped", sessionId);
        }
    }

    /**
     * Check if a session with the given ID is currently active.
     *
     * @param sessionId Session identifier
     * @return true if session exists and is active, false otherwise
     */
    public boolean hasActiveSession(String sessionId) {
        return sessions.containsKey(sessionId);
    }

    public boolean isReady(String sessionId) {
        AsrSession session = sessions.get(sessionId);
        return session != null && session.isReady();
    }

    /**
     * Destroy the service and cleanup all active sessions.
     * This method is called automatically when the Spring container shuts down.
     */
    @PreDestroy
    public void destroy() {
        log.info("Destroying RealtimeAsrService with {} active sessions", sessions.size());

        // Stop all active sessions
        sessions.keySet().forEach(sessionId -> {
            try {
                stopTranscription(sessionId);
            } catch (Exception e) {
                log.error("[Session: {}] Error during cleanup", sessionId, e);
            }
        });

        sessions.clear();
        log.info("RealtimeAsrService destroyed successfully");
    }

    private final class SessionWebSocketListener extends WebSocketListener {
        private final String sessionId;
        private final AsrSession asrSession;

        private SessionWebSocketListener(String sessionId, AsrSession asrSession) {
            this.sessionId = sessionId;
            this.asrSession = asrSession;
        }

        @Override
        public void onOpen(WebSocket webSocket, Response response) {
            log.debug("[Session: {}] WebSocket connection established", sessionId);
            try {
                String payload = OBJECT_MAPPER.writeValueAsString(buildSessionUpdate());
                if (!asrSession.send(payload)) {
                    asrSession.onError().accept(
                        new IllegalStateException("ASR WebSocket closed while configuring session"));
                }
            } catch (Exception e) {
                log.error("[Session: {}] Failed to send session.update", sessionId, e);
                asrSession.onError().accept(e);
            }
        }

        @Override
        public void onMessage(WebSocket webSocket, String text) {
            try {
                JsonNode message = OBJECT_MAPPER.readTree(text);
                handleServerEvent(sessionId, message, asrSession);
            } catch (Exception e) {
                log.error("[Session: {}] Error processing server event: {}", sessionId,
                    ErrorLogSanitizer.summarize(e), ErrorLogSanitizer.forLogging(e));
                asrSession.onError().accept(e);
            }
        }

        @Override
        public void onFailure(WebSocket webSocket, Throwable t, Response response) {
            String status = response == null
                ? "no HTTP response"
                : "HTTP " + response.code() + " " + response.message();
            log.warn("[Session: {}] Realtime ASR WebSocket failed - {}", sessionId, status);
            // 仅移除与本次连接对应的会话，避免重连后旧 onFailure 误删新连接
            sessions.compute(sessionId, (id, existing) -> {
                if (existing != null && existing == asrSession) {
                    return null;
                }
                return existing;
            });
            if (!asrSession.markFailed()) {
                asrSession.onError().accept(
                    new IllegalStateException("ASR WebSocket failed: " + status, t));
            }
        }

        @Override
        public void onClosed(WebSocket webSocket, int code, String reason) {
            log.warn("[Session: {}] Realtime ASR WebSocket closed - code: {}, reason: {}",
                sessionId, code, reason);
            sessions.compute(sessionId, (id, existing) -> {
                if (existing != null && existing == asrSession) {
                    return null;
                }
                return existing;
            });
        }
    }

    /**
     * Build the {@code session.update} client event that enables transcription
     * with server-side VAD. Uses the full realtime session layout, which the
     * OpenAI Realtime API and compatible endpoints accept.
     */
    private ObjectNode buildSessionUpdate() {
        ObjectNode session = OBJECT_MAPPER.createObjectNode();
        ArrayNode modalities = session.putArray("modalities");
        modalities.add("text");

        session.put("input_audio_format", format);
        ObjectNode transcription = session.putObject("input_audio_transcription");
        if (model != null && !model.isBlank()) {
            transcription.put("model", model);
        }
        if (language != null && !language.isBlank()) {
            transcription.put("language", language);
        }

        ObjectNode turnDetection = session.putObject("turn_detection");
        if (enableTurnDetection != null && enableTurnDetection) {
            turnDetection.put("type", turnDetectionType);
            if (turnDetectionThreshold != null) {
                turnDetection.put("threshold", turnDetectionThreshold);
            }
            turnDetection.put("prefix_padding_ms", 300);
            if (turnDetectionSilenceDurationMs != null) {
                turnDetection.put("silence_duration_ms", turnDetectionSilenceDurationMs);
            }
        } else {
            turnDetection.set("type", null);
        }

        ObjectNode event = OBJECT_MAPPER.createObjectNode();
        event.put("type", "session.update");
        event.set("session", session);
        return event;
    }

    /**
     * Handle server events from the OpenAI Realtime compatible service.
     *
     * This method processes various event types:
     * - session.created: Session successfully created
     * - session.updated: Session configuration updated (marks session ready)
     * - conversation.item.input_audio_transcription.completed: Final transcription result
     * - conversation.item.input_audio_transcription.text / .delta: Partial transcription (live subtitles)
     * - error: Error occurred
     */
    private void handleServerEvent(String sessionId, JsonNode message, AsrSession asrSession) {
        try {
            String eventType = message.path("type").asText("");

            log.trace("[Session: {}] Received event: {}", sessionId, eventType);

            switch (eventType) {
                case "session.created":
                    log.debug("[Session: {}] Session created on server", sessionId);
                    break;

                case "session.updated":
                    log.debug("[Session: {}] Session configuration updated", sessionId);
                    if (!asrSession.isReady()) {
                        asrSession.markReady();
                        log.info("[Session: {}] Transcription session started successfully", sessionId);
                    }
                    break;

                case "conversation.item.input_audio_transcription.completed": {
                    // Final transcription result
                    String transcript = message.path("transcript").asText("");
                    String detectedLanguage = message.path("language").asText("unknown");

                    log.debug("[Session: {}] Transcription completed - language: {}, textLength: {}",
                        sessionId, detectedLanguage, transcript.length());

                    asrSession.onFinal().accept(transcript);
                    break;
                }

                case "conversation.item.input_audio_transcription.text":
                case "conversation.item.input_audio_transcription.delta":
                    dispatchPartialTranscript(sessionId, message, asrSession.onPartial());
                    break;

                case "input_audio_buffer.speech_started":
                case "input_audio_buffer.speech_stopped":
                    log.trace("[Session: {}] VAD state change: {}", sessionId, eventType);
                    break;

                case "error": {
                    JsonNode errorObj = message.path("error");
                    String errorType = errorObj.path("type").asText("unknown");
                    String errorCode = errorObj.path("code").asText("unknown");
                    String errorMessage = errorObj.path("message").asText("Unknown error");

                    String fullErrorMessage = String.format("ASR Error [%s/%s]: %s",
                        errorType, errorCode, ErrorLogSanitizer.summarize(errorMessage));
                    log.error("[Session: {}] {}", sessionId, fullErrorMessage);

                    asrSession.onError().accept(new IllegalStateException(fullErrorMessage));
                    break;
                }

                case "session.finished":
                    log.debug("[Session: {}] Session finished on server", sessionId);
                    break;

                case "conversation.item.input_audio_transcription.failed":
                    log.error("[Session: {}] ASR transcription failed (single utterance)", sessionId);
                    break;

                default:
                    if (!eventType.isEmpty() && eventType.contains("transcription")) {
                        log.debug("[Session: {}] Unhandled transcription-related event: type={}",
                            sessionId, eventType);
                    } else {
                        log.trace("[Session: {}] Unhandled event type: {}", sessionId, eventType);
                    }
            }

        } catch (Exception e) {
            log.error("[Session: {}] Error processing server event: {}", sessionId,
                ErrorLogSanitizer.summarize(e), ErrorLogSanitizer.forLogging(e));
            asrSession.onError().accept(e);
        }
    }

    /**
     * Forward partial / streaming ASR text for real-time UI (VAD alone does not imply visible STT).
     */
    private void dispatchPartialTranscript(String sessionId, JsonNode message, Consumer<String> onPartial) {
        if (onPartial == null) {
            log.trace("[Session: {}] Partial transcription received (no consumer)", sessionId);
            return;
        }
        String text = extractTranscriptPayload(message);
        if (text != null && !text.isBlank()) {
            onPartial.accept(text);
        } else {
            log.trace("[Session: {}] Partial ASR event without extractable text", sessionId);
        }
    }

    /**
     * Extract displayable text from realtime JSON events.
     * <p>
     * Covers the confirmed {@code transcript} field, the preview {@code text} +
     * {@code stash} pair used by OpenAI-compatible endpoints, raw {@code delta}
     * payloads and item-based transcripts.
     * </p>
     */
    static String extractTranscriptPayload(JsonNode message) {
        if (message.hasNonNull("transcript") && message.get("transcript").isTextual()) {
            return message.get("transcript").asText();
        }
        if (message.has("text") || message.has("stash")) {
            String prefix = message.path("text").asText("");
            String suffix = message.path("stash").asText("");
            String combined = prefix + suffix;
            if (!combined.isBlank()) {
                return combined;
            }
        }
        JsonNode delta = message.get("delta");
        if (delta != null && !delta.isMissingNode() && !delta.isNull()) {
            if (delta.isTextual()) {
                return delta.asText();
            }
            if (delta.isObject()) {
                String nested = delta.path("text").asText("");
                if (!nested.isBlank()) {
                    return nested;
                }
                nested = delta.path("transcript").asText("");
                if (!nested.isBlank()) {
                    return nested;
                }
            }
        }
        JsonNode item = message.get("item");
        if (item != null && item.isObject()) {
            String nested = item.path("transcript").asText("");
            if (!nested.isBlank()) {
                return nested;
            }
        }
        return null;
    }

    /**
     * Internal class to hold session data.
     */
    private static class AsrSession {
        private volatile WebSocket webSocket;
        private final Consumer<String> onFinal;
        private final Consumer<String> onPartial;
        private final Runnable onReady;
        private final Consumer<Throwable> onError;
        private final java.util.concurrent.CountDownLatch readyLatch = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.atomic.AtomicBoolean failureNotified =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicBoolean readySignaled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        AsrSession(
                Consumer<String> onFinal,
                Consumer<String> onPartial,
                Runnable onReady,
                Consumer<Throwable> onError) {
            this.onFinal = onFinal;
            this.onPartial = onPartial;
            this.onReady = onReady;
            this.onError = onError;
        }

        void bind(WebSocket webSocket) {
            this.webSocket = webSocket;
        }

        boolean send(String payload) {
            WebSocket socket = this.webSocket;
            return socket != null && socket.send(payload);
        }

        void close() {
            WebSocket socket = this.webSocket;
            if (socket != null) {
                try {
                    socket.close(1000, "session ended");
                } catch (Exception e) {
                    log.debug("Connection already closed: {}", e.getMessage());
                }
            }
        }

        Consumer<String> onFinal() {
            return onFinal;
        }

        Consumer<String> onPartial() {
            return onPartial;
        }

        Consumer<Throwable> onError() {
            return onError;
        }

        void markReady() {
            readyLatch.countDown();
            if (onReady != null && readySignaled.compareAndSet(false, true)) {
                onReady.run();
            }
        }

        /**
         * @return true 表示应向 onError 上报：仅当会话尚未就绪且为首次失败；
         * 就绪后的断线由上层 restartTranscription 机制处理，不重复通知
         */
        boolean markFailed() {
            return failureNotified.compareAndSet(false, true) && readyLatch.getCount() != 0;
        }

        boolean isReady() {
            return readyLatch.getCount() == 0;
        }

        boolean awaitReady(long timeoutMs) throws InterruptedException {
            return readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }

    // Setter methods for configuration (used by tests)

    public void setUrl(String url) {
        this.url = url;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public void setLanguage(String language) {
        this.language = language;
    }

    public void setFormat(String format) {
        this.format = format;
    }

    public void setSampleRate(Integer sampleRate) {
        this.sampleRate = sampleRate;
    }

    public void setEnableTurnDetection(Boolean enableTurnDetection) {
        this.enableTurnDetection = enableTurnDetection;
    }

    public void setTurnDetectionType(String turnDetectionType) {
        this.turnDetectionType = turnDetectionType;
    }

    public void setTurnDetectionThreshold(Float turnDetectionThreshold) {
        this.turnDetectionThreshold = turnDetectionThreshold;
    }

    public void setTurnDetectionSilenceDurationMs(Integer turnDetectionSilenceDurationMs) {
        this.turnDetectionSilenceDurationMs = turnDetectionSilenceDurationMs;
    }
}
