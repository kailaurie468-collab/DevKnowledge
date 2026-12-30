-- =============================================================================
-- V34: 开发者信封双侧独立软删标记与活跃列表部分索引
-- 用户删除自己收件箱的已读信封不影响后台发件审计；
-- 管理员清理后台已读发件记录不影响用户收件箱及已发放/未领取的额度或密钥；
-- 当双方均已删除时由服务层在同事务内立即物理清理，避免表膨胀。
-- =============================================================================

ALTER TABLE user_envelopes
    ADD COLUMN IF NOT EXISTS user_deleted_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS admin_deleted_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_user_envelopes_recipient_active_created
    ON user_envelopes (recipient_user_id, created_at DESC)
    WHERE user_deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_user_envelopes_admin_active_created
    ON user_envelopes (created_at DESC)
    WHERE admin_deleted_at IS NULL;
