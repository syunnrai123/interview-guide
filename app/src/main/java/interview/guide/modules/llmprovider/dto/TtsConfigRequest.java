package interview.guide.modules.llmprovider.dto;

import interview.guide.modules.voiceinterview.model.TtsProtocol;

public record TtsConfigRequest(
    TtsProtocol protocol,
    String model,
    String apiKey,
    String voice,
    Float speed
) {}
