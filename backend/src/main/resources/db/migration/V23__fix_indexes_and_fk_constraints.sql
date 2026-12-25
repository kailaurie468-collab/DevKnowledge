-- V23__fix_indexes_and_fk_constraints.sql
-- Phase 0 / P0-T12: 修复外键级联删除冲突并补充高频查询索引（PG 16 幂等可执行）

-- 1. 允许 embedding_usage.config_id 为空，并将外键改为 ON DELETE SET NULL
--    避免删除已产生用量记录的 Embedding 配置时触发外键约束冲突
ALTER TABLE embedding_usage
    ALTER COLUMN config_id DROP NOT NULL;

DO $$
DECLARE
    fk_name text;
BEGIN
    FOR fk_name IN
        SELECT con.conname
        FROM pg_constraint con
        JOIN pg_class rel ON rel.oid = con.conrelid
        JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
        JOIN pg_attribute att ON att.attrelid = rel.oid AND att.attnum = ANY(con.conkey)
        WHERE nsp.nspname = current_schema()
          AND rel.relname = 'embedding_usage'
          AND con.contype = 'f'
          AND array_length(con.conkey, 1) = 1
          AND att.attname = 'config_id'
    LOOP
        EXECUTE format('ALTER TABLE %I.%I DROP CONSTRAINT %I',
            current_schema(), 'embedding_usage', fk_name);
    END LOOP;
END $$;

ALTER TABLE embedding_usage
    ADD CONSTRAINT fk_embedding_usage_config_id
    FOREIGN KEY (config_id) REFERENCES user_embedding_configs(id) ON DELETE SET NULL;

-- 2. 补充用户维度链路追踪与反馈查询索引，消除管理后台聚合/筛选全表扫描
CREATE INDEX IF NOT EXISTS idx_request_traces_user_created
    ON request_traces(user_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_user_feedback_user_id
    ON user_feedback(user_id);
