-- V30: 多轮对话会话支持独立绑定 AI 配置与模型 ID（不影响设置页全局默认与 Demo 生成默认模型）
ALTER TABLE demo_sessions
    ADD COLUMN IF NOT EXISTS ai_config_id UUID NULL REFERENCES user_ai_configs(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS ai_model VARCHAR(128) NULL;

CREATE INDEX IF NOT EXISTS idx_demo_sessions_ai_config
    ON demo_sessions(ai_config_id)
    WHERE ai_config_id IS NOT NULL;
