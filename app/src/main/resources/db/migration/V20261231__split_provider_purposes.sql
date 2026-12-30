-- 一个 Provider 只承担一种功能：向量用途的 Provider 不再需要聊天模型，model 放宽为可空
ALTER TABLE llm_provider_config ALTER COLUMN model DROP NOT NULL;

-- 用途标志与实际配置对齐：声明支持向量却没有向量模型的记录只能是聊天用途
UPDATE llm_provider_config
SET supports_embedding = false, updated_at = CURRENT_TIMESTAMP
WHERE supports_embedding AND coalesce(embedding_model, '') = ''
  AND model IS NOT NULL AND model <> '';

-- 存量同时配置了聊天模型与向量模型的记录拆成两条：原记录保留聊天模型，
-- 向量模型迁到 {id}-embedding。目标 ID 已存在或超长（列宽 64）时不拆，避免覆盖用户自建配置。
INSERT INTO llm_provider_config
  (id, api_key_ciphertext, api_key_nonce, base_url, builtin, created_at,
   embedding_dimensions, embedding_model, enabled, model, supports_embedding, temperature, updated_at)
SELECT p.id || '-embedding', p.api_key_ciphertext, p.api_key_nonce, p.base_url, p.builtin, p.created_at,
       p.embedding_dimensions, p.embedding_model, p.enabled, NULL, true, p.temperature, CURRENT_TIMESTAMP
FROM llm_provider_config p
WHERE p.model IS NOT NULL AND p.model <> ''
  AND coalesce(p.embedding_model, '') <> ''
  AND length(p.id) <= 54
  AND NOT EXISTS (SELECT 1 FROM llm_provider_config e WHERE e.id = p.id || '-embedding');

-- 以下仅匹配本次拆出来的副本（密文与原记录相同），不会把用户自建的 {id}-embedding 当作拆分结果。
-- 已有向量索引的身份 embedding_profile 同步指向新记录，否则后续切换向量服务时
-- 会因 provider 不一致被判定为“模型已变”，触发无谓的全量重建。
UPDATE vector_store v
SET metadata = jsonb_set(coalesce(v.metadata::jsonb, '{}'), '{embedding_profile,provider}', to_jsonb(e.id))::json
FROM llm_provider_config p
JOIN llm_provider_config e
  ON e.id = p.id || '-embedding' AND e.model IS NULL
 AND e.api_key_ciphertext = p.api_key_ciphertext AND e.api_key_nonce = p.api_key_nonce
WHERE p.model IS NOT NULL AND p.model <> ''
  AND coalesce(p.embedding_model, '') <> ''
  AND v.metadata::jsonb -> 'embedding_profile' ->> 'provider' = p.id
  AND v.metadata::jsonb -> 'embedding_profile' ->> 'model' = e.embedding_model;

UPDATE embedding_index_copy c
SET profile = jsonb_set(c.profile, '{provider}', to_jsonb(e.id))
FROM llm_provider_config p
JOIN llm_provider_config e
  ON e.id = p.id || '-embedding' AND e.model IS NULL
 AND e.api_key_ciphertext = p.api_key_ciphertext AND e.api_key_nonce = p.api_key_nonce
WHERE p.model IS NOT NULL AND p.model <> ''
  AND coalesce(p.embedding_model, '') <> ''
  AND c.profile ->> 'provider' = p.id
  AND c.profile ->> 'model' = e.embedding_model
  AND NOT EXISTS (
    SELECT 1 FROM embedding_index_copy x
    WHERE x.chunk_id = c.chunk_id AND x.profile = jsonb_set(c.profile, '{provider}', to_jsonb(e.id)));

-- 默认 / 进行中的向量服务指向新记录
UPDATE llm_global_setting s
SET default_embedding_provider_id = e.id, updated_at = CURRENT_TIMESTAMP
FROM llm_provider_config p
JOIN llm_provider_config e
  ON e.id = p.id || '-embedding' AND e.model IS NULL
 AND e.api_key_ciphertext = p.api_key_ciphertext AND e.api_key_nonce = p.api_key_nonce
WHERE s.id = 1 AND s.default_embedding_provider_id = p.id
  AND p.model IS NOT NULL AND p.model <> ''
  AND coalesce(p.embedding_model, '') <> '';

UPDATE llm_global_setting s
SET pending_embedding_provider = e.id
FROM llm_provider_config p
JOIN llm_provider_config e
  ON e.id = p.id || '-embedding' AND e.model IS NULL
 AND e.api_key_ciphertext = p.api_key_ciphertext AND e.api_key_nonce = p.api_key_nonce
WHERE s.id = 1 AND s.pending_embedding_provider = p.id
  AND p.model IS NOT NULL AND p.model <> ''
  AND coalesce(p.embedding_model, '') <> '';

-- 原记录只保留聊天模型
UPDATE llm_provider_config p
SET embedding_model = NULL, embedding_dimensions = NULL, supports_embedding = false, updated_at = CURRENT_TIMESTAMP
FROM llm_provider_config e
WHERE p.model IS NOT NULL AND p.model <> ''
  AND coalesce(p.embedding_model, '') <> ''
  AND e.id = p.id || '-embedding' AND e.model IS NULL
  AND e.api_key_ciphertext = p.api_key_ciphertext AND e.api_key_nonce = p.api_key_nonce;
