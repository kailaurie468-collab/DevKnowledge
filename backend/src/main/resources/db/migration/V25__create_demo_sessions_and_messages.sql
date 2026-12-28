-- V25__create_demo_sessions_and_messages.sql
-- Phase 2 / P2-T02:
-- 1) 新建多轮对话会话表 demo_sessions 与历史消息表 demo_messages（全量 IF NOT EXISTS 幂等）
-- 2) 为 demos 表补充 session_id / message_id 外键关联（ON DELETE SET NULL + 索引）
-- 3) 为 error_reports 补充 idx_error_reports_request_id 查询索引

-- 1. 多轮对话会话表
CREATE TABLE IF NOT EXISTS demo_sessions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    title VARCHAR(300) NOT NULL DEFAULT '新对话',
    status VARCHAR(32) NOT NULL DEFAULT 'active',
    language VARCHAR(50),
    framework_id UUID REFERENCES frameworks(id) ON DELETE SET NULL,
    kb_id UUID REFERENCES knowledge_bases(id) ON DELETE SET NULL,
    skill_id UUID REFERENCES skills(id) ON DELETE SET NULL,
    top_k INT NOT NULL DEFAULT 5,
    retrieval_source VARCHAR(20) NOT NULL DEFAULT 'auto',
    cag_mode BOOLEAN NOT NULL DEFAULT FALSE,
    latest_checkpoint_id UUID,
    thread_metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    message_count INT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_demo_sessions_user_updated
    ON demo_sessions (user_id, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_demo_sessions_user_status
    ON demo_sessions (user_id, status);

-- 2. 多轮对话消息表（content 仅存用户原始提问或助手回答，绝不存入 <reference_data>）
CREATE TABLE IF NOT EXISTS demo_messages (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id UUID NOT NULL REFERENCES demo_sessions(id) ON DELETE CASCADE,
    role VARCHAR(20) NOT NULL,
    content TEXT NOT NULL,
    rewritten_query TEXT,
    content_type VARCHAR(20) NOT NULL DEFAULT 'markdown',
    sources JSONB NOT NULL DEFAULT '[]'::jsonb,
    tool_trajectory JSONB NOT NULL DEFAULT '[]'::jsonb,
    route_info JSONB NOT NULL DEFAULT '{}'::jsonb,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_demo_messages_session_created
    ON demo_messages (session_id, created_at ASC);

-- 3. demos 表新增可选会话与消息关联字段（保留单轮 /demos 兼容，级联删除会话/消息时自动置空）
ALTER TABLE demos
    ADD COLUMN IF NOT EXISTS session_id UUID;

ALTER TABLE demos
    ADD COLUMN IF NOT EXISTS message_id UUID;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint con
        JOIN pg_class rel ON rel.oid = con.conrelid
        JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
        WHERE nsp.nspname = current_schema()
          AND rel.relname = 'demos'
          AND con.conname = 'fk_demos_session_id'
    ) THEN
        ALTER TABLE demos
            ADD CONSTRAINT fk_demos_session_id
            FOREIGN KEY (session_id) REFERENCES demo_sessions(id) ON DELETE SET NULL;
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint con
        JOIN pg_class rel ON rel.oid = con.conrelid
        JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
        WHERE nsp.nspname = current_schema()
          AND rel.relname = 'demos'
          AND con.conname = 'fk_demos_message_id'
    ) THEN
        ALTER TABLE demos
            ADD CONSTRAINT fk_demos_message_id
            FOREIGN KEY (message_id) REFERENCES demo_messages(id) ON DELETE SET NULL;
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_demos_session_id
    ON demos (session_id);

CREATE INDEX IF NOT EXISTS idx_demos_message_id
    ON demos (message_id);

-- 4. 顺补 error_reports 按 request_id 关联排查索引
CREATE INDEX IF NOT EXISTS idx_error_reports_request_id
    ON error_reports (request_id);
