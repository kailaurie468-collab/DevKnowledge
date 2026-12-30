-- =============================================================================
-- V32: 平台赞助 AI 通道与用户托管赠送 Token 额度账本（方案 2）
-- 1. platform_ai_channels: 管理员维护的平台赞助上游通道（API Key 经 AES-256-GCM 加密存库，绝不下发普通用户）
-- 2. user_token_grants: 用户赠送 Token 额度账本（记录总额度、已用额度、状态、有效期与来源）
-- 3. 关联扩展 user_ai_configs / user_envelopes / lucky_wheel_prizes / lucky_wheel_spins
-- =============================================================================

CREATE TABLE IF NOT EXISTS platform_ai_channels (
    id                UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    name              VARCHAR(100) NOT NULL,
    provider          VARCHAR(64)  NOT NULL,
    base_url          VARCHAR(512) NOT NULL,
    encrypted_api_key TEXT         NOT NULL,
    default_model     VARCHAR(128) NOT NULL,
    models            JSONB        NOT NULL DEFAULT '[]'::jsonb,
    max_tokens        INT          NOT NULL DEFAULT 8192,
    enabled           BOOLEAN      NOT NULL DEFAULT TRUE,
    is_default        BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_platform_ai_channels_enabled_default
    ON platform_ai_channels (enabled, is_default DESC, updated_at DESC);

CREATE TABLE IF NOT EXISTS user_token_grants (
    id             UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id        UUID         NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    channel_id     UUID         NOT NULL REFERENCES platform_ai_channels(id) ON DELETE RESTRICT,
    name           VARCHAR(120) NOT NULL,
    total_tokens   BIGINT       NOT NULL,
    used_tokens    BIGINT       NOT NULL DEFAULT 0,
    status         VARCHAR(24)  NOT NULL DEFAULT 'ACTIVE',
    source         VARCHAR(32)  NOT NULL DEFAULT 'ADMIN_GIFT',
    source_ref_id  UUID,
    allowed_models JSONB,
    expires_at     TIMESTAMPTZ,
    granted_by     UUID         REFERENCES users(id) ON DELETE SET NULL,
    note           VARCHAR(500),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_user_token_grants_user_status
    ON user_token_grants (user_id, status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_user_token_grants_channel
    ON user_token_grants (channel_id);

CREATE INDEX IF NOT EXISTS idx_user_token_grants_status_created
    ON user_token_grants (status, created_at DESC);

ALTER TABLE user_ai_configs
    ADD COLUMN IF NOT EXISTS source_type VARCHAR(24) NOT NULL DEFAULT 'USER',
    ADD COLUMN IF NOT EXISTS grant_id    UUID REFERENCES user_token_grants(id) ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS idx_user_ai_configs_grant_id
    ON user_ai_configs (grant_id)
    WHERE grant_id IS NOT NULL;

ALTER TABLE user_envelopes
    ADD COLUMN IF NOT EXISTS grant_id UUID REFERENCES user_token_grants(id) ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS idx_user_envelopes_grant_id
    ON user_envelopes (grant_id)
    WHERE grant_id IS NOT NULL;

ALTER TABLE lucky_wheel_prizes
    ADD COLUMN IF NOT EXISTS channel_id UUID REFERENCES platform_ai_channels(id) ON DELETE SET NULL;

ALTER TABLE lucky_wheel_spins
    ADD COLUMN IF NOT EXISTS grant_id UUID REFERENCES user_token_grants(id) ON DELETE SET NULL;
