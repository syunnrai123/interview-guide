-- 面试会话按用户隔离
ALTER TABLE interview_sessions ADD COLUMN user_id BIGINT;
UPDATE interview_sessions SET user_id = 1;
ALTER TABLE interview_sessions ALTER COLUMN user_id SET NOT NULL;
ALTER TABLE interview_sessions ADD CONSTRAINT fk_interview_sessions_user
  FOREIGN KEY (user_id) REFERENCES app_users (id);

-- 知识库按用户隔离：文件去重从全局唯一改为用户内唯一
ALTER TABLE knowledge_bases ADD COLUMN user_id BIGINT;
UPDATE knowledge_bases SET user_id = 1;
ALTER TABLE knowledge_bases ALTER COLUMN user_id SET NOT NULL;
ALTER TABLE knowledge_bases ADD CONSTRAINT fk_knowledge_bases_user
  FOREIGN KEY (user_id) REFERENCES app_users (id);
ALTER TABLE knowledge_bases DROP CONSTRAINT idx_kb_hash;
ALTER TABLE knowledge_bases ADD CONSTRAINT uk_knowledge_bases_user_file_hash UNIQUE (user_id, file_hash);

-- RAG 对话会话按用户隔离
ALTER TABLE rag_chat_sessions ADD COLUMN user_id BIGINT;
UPDATE rag_chat_sessions SET user_id = 1;
ALTER TABLE rag_chat_sessions ALTER COLUMN user_id SET NOT NULL;
ALTER TABLE rag_chat_sessions ADD CONSTRAINT fk_rag_chat_sessions_user
  FOREIGN KEY (user_id) REFERENCES app_users (id);

-- 面试排期按用户隔离
ALTER TABLE interview_schedule ADD COLUMN user_id BIGINT;
UPDATE interview_schedule SET user_id = 1;
ALTER TABLE interview_schedule ALTER COLUMN user_id SET NOT NULL;
ALTER TABLE interview_schedule ADD CONSTRAINT fk_interview_schedule_user
  FOREIGN KEY (user_id) REFERENCES app_users (id);
