-- V24__create_llm_usage_and_eval_inbox.sql
-- Phase 1 / P1-T01:
-- 1) 统一全模块 LLM Token 账单表 llm_usage（覆盖 demo / wiki / skills / router）
-- 2) 线上 Bad Case 脱敏收件箱表 eval_badcase_inbox（供后续数据飞轮与评测沉淀使用）
-- 3) 摘除 V3 knowledge_links 的 english 分词触发器并启用 pg_trgm 模糊索引（供 P1-T05 统一中文+代码分词使用）

-- 1. LLM 用量统计表
CREATE TABLE IF NOT EXISTS llm_usage (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    module VARCHAR(32) NOT NULL,
    provider VARCHAR(64),
    model_name VARCHAR(128),
    prompt_tokens INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    total_tokens INT NOT NULL DEFAULT 0,
    cached_tokens INT NOT NULL DEFAULT 0,
    estimated BOOLEAN NOT NULL DEFAULT FALSE,
    request_id VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_llm_usage_user_created
    ON llm_usage (user_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_llm_usage_module_created
    ON llm_usage (module, created_at DESC);

-- 2. 线上 Bad Case 脱敏评测收件箱表
CREATE TABLE IF NOT EXISTS eval_badcase_inbox (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kb_id UUID,
    demo_id UUID,
    request_id VARCHAR(64),
    source_type VARCHAR(48) NOT NULL,
    anonymized_query TEXT NOT NULL,
    anonymized_answer TEXT,
    kb_scope_json JSONB DEFAULT '{}'::jsonb,
    retrieved_chunks_json JSONB DEFAULT '[]'::jsonb,
    tool_trajectory_json JSONB DEFAULT '[]'::jsonb,
    metrics_json JSONB DEFAULT '{}'::jsonb,
    user_reason VARCHAR(128),
    attribution_tag VARCHAR(64),
    expected_sources_json JSONB DEFAULT '[]'::jsonb,
    reference_answer TEXT,
    consent_for_eval BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(24) NOT NULL DEFAULT 'pending',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_eval_inbox_status_created
    ON eval_badcase_inbox (status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_eval_inbox_user_kb
    ON eval_badcase_inbox (user_id, kb_id);

-- 3. 清理 V3 knowledge_links 的 english 分词触发器并启用 pg_trgm 模糊检索索引
DROP TRIGGER IF EXISTS trg_knowledge_links_search_vector ON knowledge_links;
DROP FUNCTION IF EXISTS knowledge_links_search_vector_trigger();

CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE INDEX IF NOT EXISTS idx_knowledge_links_title_trgm
    ON knowledge_links USING gin (title gin_trgm_ops);

CREATE INDEX IF NOT EXISTS idx_knowledge_links_desc_trgm
    ON knowledge_links USING gin (description gin_trgm_ops);
