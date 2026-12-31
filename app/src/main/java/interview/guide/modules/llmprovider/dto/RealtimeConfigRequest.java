package interview.guide.modules.llmprovider.dto;

public record RealtimeConfigRequest(
    Boolean enabled,
    String baseUrl,
    String model,
    String apiKey,
    String voice,
    String transcriptionModel,
    String language,
    String turnDetectionType,
    Float turnDetectionThreshold,
    Integer turnDetectionSilenceDurationMs
) {}
