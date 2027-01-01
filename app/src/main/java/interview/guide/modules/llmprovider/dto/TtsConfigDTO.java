package interview.guide.modules.llmprovider.dto;

import interview.guide.modules.voiceinterview.model.TtsProtocol;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class TtsConfigDTO {
  private TtsProtocol protocol;
  private String provider;
  private String model;
  private String maskedApiKey;
  private String voice;
  private String format;
  private int sampleRate;
  private float speed;
}
