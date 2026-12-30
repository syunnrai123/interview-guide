package interview.guide.modules.llmprovider.dto;

public record TtsConfigRequest(
    String model,
    String apiKey,
    String voice,
    Float speed
) {}
