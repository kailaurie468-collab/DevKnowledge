-- V26__upgrade_chunks_hierarchy_and_wiki_vectors.sql
-- Phase 2 / P2-T03 + P2-T04:
-- 1) knowledge_bases 增 version_hash；kb_documents 增 toc_tree / total_tokens
-- 2) 新建 kb_sections 父章节物理表，kb_chunks 增 section_id / heading_path / token_count / metadata 与索引
-- 3) 新建 kb_term_df 知识库词频表（供 PG 原生双通道锚定词低 DF 补强）
-- 4) wiki_entities 升级为 PG 单主结构（normalized_name / compiled_content / version_tag / status / stale / tsv / embedding）与幂等去重回填
-- 5) 新建 wiki_entity_sources 实体-文档血缘表并安全回填真实存在于 kb_documents 的记录
-- 6) 新建 semantic_cache 语义检索缓存表（仅缓存检索精排结果）
-- 7) rag_metrics 增 max_rerank_score

CREATE EXTENSION IF NOT EXISTS vector;

-- ============================================================
-- 1. knowledge_bases 增 version_hash
-- ============================================================
ALTER TABLE knowledge_bases
    ADD COLUMN IF NOT EXISTS version_hash VARCHAR(64) NOT NULL DEFAULT 'v0';

-- ============================================================
-- 2. kb_documents 增 toc_tree / total_tokens
-- ============================================================
ALTER TABLE kb_documents
    ADD COLUMN IF NOT EXISTS toc_tree JSONB NOT NULL DEFAULT '[]'::jsonb;

ALTER TABLE kb_documents
    ADD COLUMN IF NOT EXISTS total_tokens INT NOT NULL DEFAULT 0;

-- ============================================================
-- 3. 新建父章节表 kb_sections
-- ============================================================
CREATE TABLE IF NOT EXISTS kb_sections (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    kb_id UUID NOT NULL REFERENCES knowledge_bases(id) ON DELETE CASCADE,
    doc_id UUID NOT NULL REFERENCES kb_documents(id) ON DELETE CASCADE,
    node_id VARCHAR(64) NOT NULL,
    parent_node_id VARCHAR(64),
    heading_level SMALLINT DEFAULT 1,
    title TEXT NOT NULL,
    heading_path TEXT NOT NULL,
    section_order INT DEFAULT 0,
    token_count INT DEFAULT 0,
    has_code BOOLEAN DEFAULT FALSE,
    content TEXT NOT NULL,
    created_at TIMESTAMPTZ DEFAULT NOW(),
    CONSTRAINT uq_kb_sections_doc_node UNIQUE (doc_id, node_id)
);

CREATE INDEX IF NOT EXISTS idx_kb_sections_kb_doc_order
    ON kb_sections (kb_id, doc_id, section_order);

-- ============================================================
-- 4. kb_chunks 扩展父子关联与结构化元数据（保持 section_id 可空兼容存量切片）
-- ============================================================
ALTER TABLE kb_chunks
    ADD COLUMN IF NOT EXISTS section_id UUID;

ALTER TABLE kb_chunks
    ADD COLUMN IF NOT EXISTS heading_path TEXT;

ALTER TABLE kb_chunks
    ADD COLUMN IF NOT EXISTS token_count INT;

ALTER TABLE kb_chunks
    ADD COLUMN IF NOT EXISTS metadata JSONB NOT NULL DEFAULT '{}'::jsonb;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint con
        JOIN pg_class rel ON rel.oid = con.conrelid
        JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
        WHERE nsp.nspname = current_schema()
          AND rel.relname = 'kb_chunks'
          AND con.conname = 'fk_kb_chunks_section_id'
    ) THEN
        ALTER TABLE kb_chunks
            ADD CONSTRAINT fk_kb_chunks_section_id
            FOREIGN KEY (section_id) REFERENCES kb_sections(id) ON DELETE SET NULL;
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_kb_chunks_section_id
    ON kb_chunks (section_id);

CREATE INDEX IF NOT EXISTS idx_kb_chunks_metadata_gin
    ON kb_chunks USING gin (metadata jsonb_path_ops);

-- ============================================================
-- 5. 新建知识库词频表 kb_term_df
-- ============================================================
CREATE TABLE IF NOT EXISTS kb_term_df (
    kb_id UUID NOT NULL REFERENCES knowledge_bases(id) ON DELETE CASCADE,
    term TEXT NOT NULL,
    df INT NOT NULL DEFAULT 0,
    PRIMARY KEY (kb_id, term)
);

-- ============================================================
-- 6. wiki_entities 升级为 PG 单主存储并安全回填存量数据
-- ============================================================
ALTER TABLE wiki_entities
    ADD COLUMN IF NOT EXISTS normalized_name VARCHAR(255);

ALTER TABLE wiki_entities
    ADD COLUMN IF NOT EXISTS compiled_content TEXT;

ALTER TABLE wiki_entities
    ADD COLUMN IF NOT EXISTS version_tag VARCHAR(64);

ALTER TABLE wiki_entities
    ADD COLUMN IF NOT EXISTS status VARCHAR(32) NOT NULL DEFAULT 'active';

ALTER TABLE wiki_entities
    ADD COLUMN IF NOT EXISTS stale BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE wiki_entities
    ADD COLUMN IF NOT EXISTS tsv tsvector;

ALTER TABLE wiki_entities
    ADD COLUMN IF NOT EXISTS embedding vector(1024);

-- 幂等去重回填 normalized_name：
-- 按 (user_id, lower(btrim(name))) 分组，仅最新行获得标准 normalized_name，
-- 历史重复旧行拼接 #<shortId> 并标记 stale = TRUE，避免部分唯一索引冲突。
WITH ranked_entities AS (
    SELECT id,
           lower(btrim(name)) AS base_norm,
           ROW_NUMBER() OVER (
               PARTITION BY user_id, lower(btrim(name))
               ORDER BY (normalized_name IS NOT NULL) DESC,
                        COALESCE(updated_at, created_at) DESC NULLS LAST,
                        id DESC
           ) AS rn
    FROM wiki_entities
    WHERE name IS NOT NULL AND btrim(name) <> ''
)
UPDATE wiki_entities AS we
SET normalized_name = CASE
        WHEN r.rn = 1 THEN left(r.base_norm, 255)
        ELSE left(r.base_norm, 240) || '#' || left(replace(we.id::text, '-', ''), 8)
    END,
    stale = CASE
        WHEN r.rn > 1 THEN TRUE
        ELSE we.stale
    END
FROM ranked_entities AS r
WHERE we.id = r.id
  AND we.normalized_name IS NULL;

-- 安全回填 compiled_content（标题 + 描述兜底）
UPDATE wiki_entities
SET compiled_content = CONCAT(
        '# ', COALESCE(NULLIF(btrim(name), ''), 'Untitled'),
        CASE
            WHEN NULLIF(btrim(description), '') IS NOT NULL
            THEN E'\n\n' || btrim(description)
            ELSE ''
        END
    )
WHERE compiled_content IS NULL;

-- 为存量无 tsv 行补齐基础 simple tsvector，确保升级后立即可词法检索
UPDATE wiki_entities
SET tsv = to_tsvector('simple', COALESCE(name, '') || ' ' || COALESCE(description, ''))
WHERE tsv IS NULL;

CREATE UNIQUE INDEX IF NOT EXISTS idx_wiki_entities_user_normalized_name
    ON wiki_entities (user_id, normalized_name)
    WHERE normalized_name IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_wiki_entities_tsv
    ON wiki_entities USING gin (tsv);

CREATE INDEX IF NOT EXISTS idx_wiki_entities_embedding
    ON wiki_entities USING hnsw (embedding vector_cosine_ops);

-- ============================================================
-- 7. 新建 Wiki 实体-知识库文档血缘表 wiki_entity_sources 并安全回填
-- ============================================================
CREATE TABLE IF NOT EXISTS wiki_entity_sources (
    entity_id UUID NOT NULL REFERENCES wiki_entities(id) ON DELETE CASCADE,
    kb_doc_id UUID NOT NULL REFERENCES kb_documents(id) ON DELETE CASCADE,
    section_id UUID REFERENCES kb_sections(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ DEFAULT NOW(),
    PRIMARY KEY (entity_id, kb_doc_id)
);

CREATE INDEX IF NOT EXISTS idx_wiki_entity_sources_kb_doc_id
    ON wiki_entity_sources (kb_doc_id);

-- 仅回填真实存在于 kb_documents 的 doc_id，避免旧 wiki_documents ID 触发外键约束错误
INSERT INTO wiki_entity_sources (entity_id, kb_doc_id, created_at)
SELECT we.id, we.doc_id, COALESCE(we.created_at, NOW())
FROM wiki_entities AS we
JOIN kb_documents AS kd ON kd.id = we.doc_id
WHERE we.doc_id IS NOT NULL
ON CONFLICT (entity_id, kb_doc_id) DO NOTHING;

-- ============================================================
-- 8. 新建语义检索缓存表 semantic_cache（仅缓存检索精排结果）
-- ============================================================
CREATE TABLE IF NOT EXISTS semantic_cache (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kb_id UUID NOT NULL REFERENCES knowledge_bases(id) ON DELETE CASCADE,
    kb_version_hash VARCHAR(64) NOT NULL,
    embedding_model VARCHAR(100) NOT NULL,
    retrieval_mode VARCHAR(32) NOT NULL,
    top_k INT NOT NULL DEFAULT 5,
    query_text TEXT NOT NULL,
    query_embedding vector(1024) NOT NULL,
    response_payload JSONB NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_semantic_cache_lookup
    ON semantic_cache (user_id, kb_id, kb_version_hash, embedding_model);

CREATE INDEX IF NOT EXISTS idx_semantic_cache_expires_at
    ON semantic_cache (expires_at);

CREATE INDEX IF NOT EXISTS idx_semantic_cache_query_embedding
    ON semantic_cache USING hnsw (query_embedding vector_cosine_ops);

-- ============================================================
-- 9. rag_metrics 增 max_rerank_score
-- ============================================================
ALTER TABLE rag_metrics
    ADD COLUMN IF NOT EXISTS max_rerank_score DOUBLE PRECISION;
