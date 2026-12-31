-- 语音面试模式：PIPELINE=现有 ASR→LLM→TTS 半双工；FULL_DUPLEX=OpenAI Realtime 全双工（浏览器 WebRTC 直连）
ALTER TABLE voice_interview_sessions
  ADD COLUMN interview_mode VARCHAR(32) DEFAULT 'PIPELINE';

UPDATE voice_interview_sessions
SET interview_mode = 'PIPELINE'
WHERE interview_mode IS NULL;

ALTER TABLE voice_interview_sessions
  ALTER COLUMN interview_mode SET NOT NULL;

ALTER TABLE voice_interview_sessions
  ADD CONSTRAINT voice_interview_sessions_interview_mode_check
    CHECK (interview_mode IN ('PIPELINE', 'FULL_DUPLEX'));
