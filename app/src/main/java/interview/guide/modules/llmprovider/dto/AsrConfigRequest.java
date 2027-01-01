package interview.guide.modules.llmprovider.dto;

import interview.guide.modules.voiceinterview.model.AsrProtocol;

public record AsrConfigRequest(
    AsrProtocol protocol,
    String url,
    String model,
    String apiKey,
    String language,
    String format,
    Integer sampleRate,
    Boolean enableTurnDetection,
    String turnDetectionType,
    Float turnDetectionThreshold,
    Integer turnDetectionSilenceDurationMs,
    Float vadEnergyThreshold,
    Integer vadMinSpeechMs,
    Integer vadMaxSegmentMs
) {}
