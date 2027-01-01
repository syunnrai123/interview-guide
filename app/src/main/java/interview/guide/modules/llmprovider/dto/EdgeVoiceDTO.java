package interview.guide.modules.llmprovider.dto;

import java.util.List;

/** Edge 在线 TTS 的音色；shortName 形如 zh-CN-XiaoxiaoNeural，personalityTags 为风格标签。 */
public record EdgeVoiceDTO(
    String shortName,
    String friendlyName,
    String gender,
    String locale,
    String status,
    List<String> personalityTags
) {}
