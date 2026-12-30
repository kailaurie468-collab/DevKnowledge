-- =============================================================================
-- V33: 托管 Token 额度与安全默认基线加固
-- 1. 修正 V31 种子行 security.trust_forwarded_headers 默认值（未人工修改时重置为 false，防客户端伪造 XFF 绕过限流）
-- 2. 为 user_ai_configs 补齐 (user_id, grant_id) 部分唯一索引，防并发双击重复挂载同一托管额度
-- 3. 为 user_token_grants 补齐 (user_id, source, source_ref_id) 部分唯一索引，保障广播与活动来源发奖幂等防重
-- =============================================================================

UPDATE runtime_configs
SET config_value = 'false',
    updated_at = NOW()
WHERE config_key = 'security.trust_forwarded_headers'
  AND updated_by IS NULL
  AND config_value = 'true';

CREATE UNIQUE INDEX IF NOT EXISTS idx_user_ai_configs_user_grant
    ON user_ai_configs (user_id, grant_id)
    WHERE grant_id IS NOT NULL;

CREATE UNIQUE INDEX IF NOT EXISTS idx_user_token_grants_user_source_ref
    ON user_token_grants (user_id, source, source_ref_id)
    WHERE source_ref_id IS NOT NULL;
