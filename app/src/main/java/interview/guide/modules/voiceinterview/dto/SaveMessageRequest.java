package interview.guide.modules.voiceinterview.dto;

/**
 * 全双工模式下一轮对话的文本落库请求。
 * 由浏览器在 Realtime 事件流结束后提交，结构与半双工 saveMessage(sessionId, userText, aiText) 一致。
 */
public record SaveMessageRequest(
    String userText,
    String aiText
) {}
