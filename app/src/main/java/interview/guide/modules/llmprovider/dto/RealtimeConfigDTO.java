package interview.guide.modules.llmprovider.dto;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class RealtimeConfigDTO {
  private boolean enabled;
  private String baseUrl;
  private String model;
  private String maskedApiKey;
  private String voice;
  private String transcriptionModel;
  private String language;
  private String turnDetectionType;
  private float turnDetectionThreshold;
  private int turnDetectionSilenceDurationMs;
}
