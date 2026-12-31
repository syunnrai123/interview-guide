package interview.guide.modules.voiceinterview.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 全双工语音临时凭证：浏览器使用 clientSecret 直接向 callsUrl POST SDP 建立 WebRTC 连接。
 * 长期 API Key 不会下发到浏览器。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RealtimeTokenDTO {
    /** 上游签发的短期 client secret（ek_...） */
    private String clientSecret;
    /** 临时凭证过期时间（epoch 秒） */
    private Long expiresAt;
    /** 全双工模型名 */
    private String model;
    /** 音色 */
    private String voice;
    /** WebRTC SDP 交换地址（POST application/sdp） */
    private String callsUrl;
}
