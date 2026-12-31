-- 用户自定义职位（自定义 JD 解析结果持久化，按用户隔离）
CREATE TABLE custom_positions (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES app_users (id),
    name VARCHAR(128) NOT NULL,
    jd_text TEXT NOT NULL,
    categories_json TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_custom_positions_user_created ON custom_positions (user_id, created_at DESC);

-- 面试会话记录所用的自定义职位（id + 名称快照，职位删除后历史仍可显示名称）
ALTER TABLE interview_sessions ADD COLUMN custom_position_id BIGINT;
ALTER TABLE interview_sessions ADD COLUMN custom_position_name VARCHAR(128);
