-- V28: 路由动态原型词表（支持管理员在后台审阅澄清/拒答等线上样本后一键采纳并热生效）
CREATE TABLE IF NOT EXISTS router_prototypes (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    target VARCHAR(32) NOT NULL,
    utterance TEXT NOT NULL,
    normalized_utterance TEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    source_inbox_id UUID REFERENCES eval_badcase_inbox(id) ON DELETE SET NULL,
    note VARCHAR(500),
    created_by UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_router_prototypes_target_norm UNIQUE (target, normalized_utterance)
);

CREATE INDEX IF NOT EXISTS idx_router_prototypes_enabled_target
    ON router_prototypes(enabled, target);
