-- ============================================================
-- DevKnowledge V22 等价完整冷启动基线脚本（全新空库专用）
-- ============================================================
-- 说明：
-- 1. 等价于按顺序执行 V1 至 V22 后的最终表结构、索引、触发器与种子数据，
--    同时跳过 V18 对非标准扩展 zhparser 的强依赖（V19 已回退至 Java Jieba + simple）。
-- 2. 仅适用于全新空白 PostgreSQL 16 + pgvector 数据库初始化。
--    禁止在已存在 flyway_schema_history 的老库上重复执行！
-- 3. 执行完毕后，在后端配置 FLYWAY_BASELINE_ON_MIGRATE=true 与 FLYWAY_BASELINE_VERSION=22，
--    Flyway 将自动建立基线记录并平滑承接后续 V23+ 增量迁移。
-- ============================================================

-- 0. 启用标准 pgvector 扩展
CREATE EXTENSION IF NOT EXISTS vector;

-- ============================================================
-- 1. 用户表（V1）
-- ============================================================
CREATE TABLE IF NOT EXISTS users (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email VARCHAR(255) UNIQUE NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    display_name VARCHAR(100),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_users_email ON users (email);

-- ============================================================
-- 2. 用户 AI 服务商配置表（V2 + V6）
-- ============================================================
CREATE TABLE IF NOT EXISTS user_ai_configs (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name VARCHAR(100) NOT NULL DEFAULT '',
    provider VARCHAR(50) NOT NULL,
    api_key VARCHAR(500) NOT NULL,
    base_url VARCHAR(500) NOT NULL,
    model VARCHAR(100) NOT NULL,
    max_tokens INTEGER NOT NULL DEFAULT 4096,
    is_active BOOLEAN NOT NULL DEFAULT false,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_user_ai_configs_user_id ON user_ai_configs (user_id);
CREATE UNIQUE INDEX IF NOT EXISTS idx_user_ai_configs_active
    ON user_ai_configs (user_id) WHERE is_active = true;

-- ============================================================
-- 3. 框架表与知识链接表（V3）
-- ============================================================
CREATE TABLE IF NOT EXISTS frameworks (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name VARCHAR(100) NOT NULL UNIQUE,
    slug VARCHAR(100) NOT NULL UNIQUE,
    base_url VARCHAR(500) NOT NULL,
    icon_url VARCHAR(500),
    description TEXT,
    category VARCHAR(50) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_frameworks_slug ON frameworks (slug);

CREATE TABLE IF NOT EXISTS knowledge_links (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    framework_id UUID NOT NULL REFERENCES frameworks(id) ON DELETE CASCADE,
    title VARCHAR(300) NOT NULL,
    url VARCHAR(1000) NOT NULL,
    anchor VARCHAR(200),
    description TEXT,
    tags TEXT[] NOT NULL DEFAULT '{}',
    popularity_score INTEGER NOT NULL DEFAULT 0,
    search_vector tsvector,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_knowledge_links_framework_id ON knowledge_links (framework_id);
CREATE INDEX IF NOT EXISTS idx_knowledge_links_search ON knowledge_links USING GIN (search_vector);

CREATE OR REPLACE FUNCTION knowledge_links_search_vector_trigger() RETURNS trigger AS $$
BEGIN
    NEW.search_vector := to_tsvector('english',
        coalesce(NEW.title, '') || ' ' ||
        coalesce(NEW.description, '') || ' ' ||
        array_to_string(NEW.tags, ' ')
    );
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_knowledge_links_search_vector ON knowledge_links;
CREATE TRIGGER trg_knowledge_links_search_vector
    BEFORE INSERT OR UPDATE ON knowledge_links
    FOR EACH ROW EXECUTE FUNCTION knowledge_links_search_vector_trigger();

-- ============================================================
-- 4. Demo 生成记录表（V5）
-- ============================================================
CREATE TABLE IF NOT EXISTS demos (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    title VARCHAR(300) NOT NULL,
    prompt TEXT NOT NULL,
    framework_id UUID REFERENCES frameworks(id),
    code_content TEXT NOT NULL,
    explanation TEXT NOT NULL,
    language VARCHAR(50) NOT NULL,
    tags TEXT[] NOT NULL DEFAULT '{}',
    tokens_used INTEGER,
    model_version VARCHAR(100),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_demos_user_id ON demos (user_id);
CREATE INDEX IF NOT EXISTS idx_demos_created_at ON demos (created_at DESC);

-- ============================================================
-- 5. 知识库与 RAG 向量/词法检索表（V7 + V8 + V11 + V12 + V15 + V16 + V17 + V19）
-- ============================================================
CREATE TABLE IF NOT EXISTS knowledge_bases (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    name VARCHAR(100) NOT NULL,
    description TEXT,
    embedding_model VARCHAR(100) NOT NULL DEFAULT 'text-embedding-3-small',
    sort_order INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_knowledge_bases_user_sort
    ON knowledge_bases(user_id, sort_order);

CREATE TABLE IF NOT EXISTS kb_documents (
    id UUID PRIMARY KEY,
    kb_id UUID NOT NULL REFERENCES knowledge_bases(id) ON DELETE CASCADE,
    filename VARCHAR(255) NOT NULL,
    file_type VARCHAR(20) NOT NULL,
    file_size BIGINT NOT NULL,
    content TEXT,
    content_tsv TSVECTOR,
    status VARCHAR(20) DEFAULT 'processing',
    error_message TEXT,
    warning_message TEXT,
    chunk_count INT DEFAULT 0,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_kb_documents_kb_id ON kb_documents(kb_id);
CREATE INDEX IF NOT EXISTS idx_kb_documents_content
    ON kb_documents USING GIN(to_tsvector('english', content));

CREATE TABLE IF NOT EXISTS user_embedding_configs (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    name VARCHAR(100),
    api_key TEXT NOT NULL,
    base_url VARCHAR(500) DEFAULT 'https://api.openai.com/v1',
    model_name VARCHAR(100) DEFAULT 'text-embedding-3-small',
    is_active BOOLEAN DEFAULT true,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_user_embedding_configs_active
    ON user_embedding_configs(user_id) WHERE is_active = true;

CREATE TABLE IF NOT EXISTS embedding_usage (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    config_id UUID NOT NULL REFERENCES user_embedding_configs(id),
    prompt_tokens INT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_embedding_usage_user_date
    ON embedding_usage(user_id, created_at);

CREATE TABLE IF NOT EXISTS kb_chunks (
    id UUID PRIMARY KEY,
    kb_id UUID NOT NULL REFERENCES knowledge_bases(id) ON DELETE CASCADE,
    doc_id UUID NOT NULL REFERENCES kb_documents(id) ON DELETE CASCADE,
    chunk_index INT NOT NULL,
    content TEXT NOT NULL,
    embedding vector(1024),
    tsv tsvector,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_kb_chunks_kb_id ON kb_chunks(kb_id);
CREATE INDEX IF NOT EXISTS idx_kb_chunks_doc_id ON kb_chunks(doc_id);
CREATE INDEX IF NOT EXISTS idx_kb_chunks_embedding ON kb_chunks
    USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_kb_chunks_tsv ON kb_chunks USING GIN(tsv);

-- ============================================================
-- 6. RAG 指标表（V9 + V22）
-- ============================================================
CREATE TABLE IF NOT EXISTS rag_metrics (
    id              UUID PRIMARY KEY,
    demo_id         UUID UNIQUE REFERENCES demos(id) ON DELETE CASCADE,
    user_id         UUID NOT NULL REFERENCES users(id),
    kb_id           UUID NOT NULL,
    rag_used        BOOLEAN NOT NULL DEFAULT false,
    top_k           INT,
    chunk_count     INT,
    avg_similarity  DOUBLE PRECISION,
    max_similarity  DOUBLE PRECISION,
    min_similarity  DOUBLE PRECISION,
    retrieval_ms    INT,
    tool_call_count INT DEFAULT 0,
    bm25_count      INT,
    vector_count    INT,
    merged_count    INT,
    rerank_used     BOOLEAN NOT NULL DEFAULT false,
    created_at      TIMESTAMP NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_rag_metrics_user_created
    ON rag_metrics(user_id, created_at DESC);

-- ============================================================
-- 7. Wiki 知识图谱表（V10）
-- ============================================================
CREATE TABLE IF NOT EXISTS wiki_documents (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL,
    filename    VARCHAR(255) NOT NULL,
    file_type   VARCHAR(20) NOT NULL,
    file_size   BIGINT NOT NULL,
    content     TEXT,
    status      VARCHAR(20) DEFAULT 'processing',
    error_msg   TEXT,
    source_type VARCHAR(20) DEFAULT 'upload',
    created_at  TIMESTAMPTZ DEFAULT now()
);

CREATE TABLE IF NOT EXISTS wiki_entities (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL,
    name        VARCHAR(200) NOT NULL,
    type        VARCHAR(50) NOT NULL,
    description TEXT,
    page_path   VARCHAR(500),
    doc_id      UUID,
    created_at  TIMESTAMPTZ DEFAULT now(),
    updated_at  TIMESTAMPTZ DEFAULT now()
);

CREATE TABLE IF NOT EXISTS wiki_relations (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL,
    source_id   UUID NOT NULL,
    target_id   UUID NOT NULL,
    relation    VARCHAR(100) NOT NULL,
    description TEXT,
    strength    DOUBLE PRECISION DEFAULT 1.0,
    created_at  TIMESTAMPTZ DEFAULT now()
);

CREATE TABLE IF NOT EXISTS wiki_index (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL,
    page_path   VARCHAR(500) NOT NULL,
    title       VARCHAR(300) NOT NULL,
    category    VARCHAR(50) NOT NULL,
    tags        TEXT[] DEFAULT '{}',
    summary     TEXT,
    doc_ids     UUID[] DEFAULT '{}',
    updated_at  TIMESTAMPTZ DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_wiki_documents_user ON wiki_documents(user_id);
CREATE INDEX IF NOT EXISTS idx_wiki_documents_status ON wiki_documents(user_id, status);
CREATE INDEX IF NOT EXISTS idx_wiki_entities_user ON wiki_entities(user_id);
CREATE INDEX IF NOT EXISTS idx_wiki_entities_type ON wiki_entities(user_id, type);
CREATE INDEX IF NOT EXISTS idx_wiki_entities_doc ON wiki_entities(doc_id);
CREATE INDEX IF NOT EXISTS idx_wiki_relations_source ON wiki_relations(source_id);
CREATE INDEX IF NOT EXISTS idx_wiki_relations_target ON wiki_relations(target_id);
CREATE INDEX IF NOT EXISTS idx_wiki_index_user ON wiki_index(user_id);
CREATE INDEX IF NOT EXISTS idx_wiki_index_category ON wiki_index(user_id, category);

-- ============================================================
-- 8. Reranker 配置表（V13）
-- ============================================================
CREATE TABLE IF NOT EXISTS user_reranker_configs (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    name VARCHAR(100),
    api_key TEXT NOT NULL,
    base_url VARCHAR(500) DEFAULT 'https://api.siliconflow.cn/v1',
    model VARCHAR(100) DEFAULT 'Qwen/Qwen3-Reranker-0.6B',
    is_active BOOLEAN DEFAULT true,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_user_reranker_configs_active
    ON user_reranker_configs(user_id) WHERE is_active = true;

-- ============================================================
-- 9. Skills 模块核心表（V14）
-- ============================================================
CREATE TABLE IF NOT EXISTS skills (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name                VARCHAR(200) NOT NULL,
    description         TEXT,
    category            VARCHAR(50),
    framework_id        UUID REFERENCES frameworks(id),
    trigger_description TEXT,
    exported_content    TEXT,
    version             INTEGER NOT NULL DEFAULT 1,
    is_public           BOOLEAN NOT NULL DEFAULT false,
    is_deleted          BOOLEAN NOT NULL DEFAULT false,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_skills_user_id ON skills(user_id);
CREATE INDEX IF NOT EXISTS idx_skills_user_category ON skills(user_id, category);
CREATE INDEX IF NOT EXISTS idx_skills_user_updated ON skills(user_id, updated_at DESC);

CREATE TABLE IF NOT EXISTS skill_steps (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    skill_id        UUID NOT NULL REFERENCES skills(id) ON DELETE CASCADE,
    step_order      INTEGER NOT NULL,
    title           VARCHAR(300) NOT NULL,
    description     TEXT,
    step_type       VARCHAR(20) NOT NULL DEFAULT 'action',
    code_template   TEXT,
    expected_output TEXT,
    notes           TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_skill_steps_skill_id ON skill_steps(skill_id, step_order);

CREATE TABLE IF NOT EXISTS skill_suggestions (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name                VARCHAR(200) NOT NULL,
    description         TEXT,
    trigger_description TEXT,
    category            VARCHAR(50),
    suggested_steps     JSONB NOT NULL DEFAULT '[]',
    source_summary      TEXT,
    status              VARCHAR(20) NOT NULL DEFAULT 'pending',
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_skill_suggestions_user ON skill_suggestions(user_id, status);

CREATE TABLE IF NOT EXISTS user_activities (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id      UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    type         VARCHAR(30) NOT NULL,
    framework    VARCHAR(50),
    keywords     TEXT[] DEFAULT '{}',
    language     VARCHAR(50),
    result_count INTEGER,
    metadata     JSONB,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_user_activities_user_time ON user_activities(user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_user_activities_type ON user_activities(user_id, type);

-- ============================================================
-- 10. 请求观测、错误上报与用户反馈表（V20 + V21）
-- ============================================================
CREATE TABLE IF NOT EXISTS request_traces (
    id              UUID PRIMARY KEY,
    request_id      VARCHAR(64) UNIQUE NOT NULL,
    user_id         UUID REFERENCES users(id) ON DELETE SET NULL,
    method          VARCHAR(16) NOT NULL,
    path            VARCHAR(512) NOT NULL,
    status_code     INT,
    outcome         VARCHAR(16) NOT NULL,
    total_ms        BIGINT NOT NULL DEFAULT 0,
    first_event_ms  BIGINT,
    first_text_ms   BIGINT,
    error_code      VARCHAR(128),
    error_summary   VARCHAR(2000),
    user_agent      VARCHAR(512),
    client_version  VARCHAR(128),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_request_traces_created_at ON request_traces(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_request_traces_path_created ON request_traces(path, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_request_traces_outcome_created ON request_traces(outcome, created_at DESC);

CREATE TABLE IF NOT EXISTS request_spans (
    id              UUID PRIMARY KEY,
    request_id      VARCHAR(64) NOT NULL,
    stage           VARCHAR(64) NOT NULL,
    status          VARCHAR(16) NOT NULL,
    duration_ms     BIGINT NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_request_spans_request_id ON request_spans(request_id);
CREATE INDEX IF NOT EXISTS idx_request_spans_stage_created ON request_spans(stage, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_request_spans_created_at ON request_spans(created_at DESC);

CREATE TABLE IF NOT EXISTS error_reports (
    id              UUID PRIMARY KEY,
    request_id      VARCHAR(64),
    user_id         UUID REFERENCES users(id) ON DELETE SET NULL,
    source          VARCHAR(16) NOT NULL,
    stage           VARCHAR(64),
    error_type      VARCHAR(128),
    error_summary   VARCHAR(2000) NOT NULL,
    error_detail    TEXT,
    method          VARCHAR(16),
    path            VARCHAR(512),
    page            VARCHAR(512),
    app_version     VARCHAR(128),
    user_agent      VARCHAR(512),
    environment     VARCHAR(64),
    duration_ms     BIGINT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_error_reports_created_at ON error_reports(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_error_reports_source_created ON error_reports(source, created_at DESC);

CREATE TABLE IF NOT EXISTS user_feedback (
    id              UUID PRIMARY KEY,
    request_id      VARCHAR(64),
    user_id         UUID REFERENCES users(id) ON DELETE SET NULL,
    feedback_type   VARCHAR(64) NOT NULL,
    content         TEXT NOT NULL,
    contact         VARCHAR(255),
    page            VARCHAR(512),
    status          VARCHAR(16) NOT NULL DEFAULT 'NEW',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_user_feedback_created_at ON user_feedback(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_user_feedback_status_created ON user_feedback(status, created_at DESC);

-- ============================================================
-- 11. 种子数据：框架与知识链接（等价 V4）
-- ============================================================
INSERT INTO frameworks (id, name, slug, base_url, icon_url, description, category) VALUES
    ('a0000000-0000-0000-0000-000000000001', 'React',          'react',          'https://react.dev',                   NULL, '用于构建用户界面的 JavaScript 库',             'frontend'),
    ('a0000000-0000-0000-0000-000000000002', 'Vue.js',         'vue',            'https://vuejs.org',                   NULL, '渐进式 JavaScript 框架',                     'frontend'),
    ('a0000000-0000-0000-0000-000000000003', 'Spring Boot',    'spring-boot',    'https://docs.spring.io/spring-boot',  NULL, 'Java 企业级应用开发框架',                     'backend'),
    ('a0000000-0000-0000-0000-000000000004', 'Android',        'android',        'https://developer.android.com',       NULL, 'Google 移动操作系统开发平台',                   'mobile'),
    ('a0000000-0000-0000-0000-000000000005', 'Next.js',        'nextjs',         'https://nextjs.org/docs',             NULL, 'React 全栈框架，支持 SSR/SSG',                'frontend')
ON CONFLICT (id) DO NOTHING;

INSERT INTO knowledge_links (id, framework_id, title, url, anchor, description, tags, popularity_score) VALUES
    ('b0000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000001',
     'useState', 'https://react.dev/reference/react/useState', NULL,
     '在函数组件中添加状态', ARRAY['hooks', 'state', 'react'], 95),
    ('b0000000-0000-0000-0000-000000000002', 'a0000000-0000-0000-0000-000000000001',
     'useEffect', 'https://react.dev/reference/react/useEffect', NULL,
     '在函数组件中执行副作用', ARRAY['hooks', 'effect', 'lifecycle', 'side-effect'], 98),
    ('b0000000-0000-0000-0000-000000000003', 'a0000000-0000-0000-0000-000000000001',
     'useRef', 'https://react.dev/reference/react/useRef', NULL,
     '引用 DOM 元素或保存不触发重渲染的值', ARRAY['hooks', 'ref', 'dom'], 80),
    ('b0000000-0000-0000-0000-000000000004', 'a0000000-0000-0000-0000-000000000001',
     'useContext', 'https://react.dev/reference/react/useContext', NULL,
     '在组件树中传递数据而无需逐层传递 props', ARRAY['hooks', 'context', 'state-management'], 85),
    ('b0000000-0000-0000-0000-000000000005', 'a0000000-0000-0000-0000-000000000001',
     'useMemo', 'https://react.dev/reference/react/useMemo', NULL,
     '缓存计算结果，避免每次渲染重复计算', ARRAY['hooks', 'memo', 'performance'], 75),
    ('b0000000-0000-0000-0000-000000000006', 'a0000000-0000-0000-0000-000000000001',
     'useCallback', 'https://react.dev/reference/react/useCallback', NULL,
     '缓存函数定义，避免子组件不必要的重渲染', ARRAY['hooks', 'callback', 'performance'], 72),
    ('b0000000-0000-0000-0000-000000000007', 'a0000000-0000-0000-0000-000000000001',
     '自定义 Hook', 'https://react.dev/learn/reusing-logic-with-custom-hooks', NULL,
     '将组件逻辑提取为可复用的函数', ARRAY['hooks', 'custom', 'reusable'], 88),
    ('b0000000-0000-0000-0000-000000000008', 'a0000000-0000-0000-0000-000000000001',
     '表单管理', 'https://react.dev/reference/react-dom/components/form', NULL,
     '使用 form 元素构建交互式表单', ARRAY['form', 'state', 'validation', 'input'], 82),
    ('b0000000-0000-0000-0000-000000000009', 'a0000000-0000-0000-0000-000000000001',
     'Context 传递数据', 'https://react.dev/learn/passing-data-deeply-with-context', NULL,
     '跨组件共享状态的官方方案', ARRAY['context', 'state-management', 'global-state'], 86),
    ('b0000000-0000-0000-0000-000000000010', 'a0000000-0000-0000-0000-000000000001',
     'memo 性能优化', 'https://react.dev/reference/react/memo', NULL,
     '跳过不必要的组件重渲染', ARRAY['performance', 'memo', 'optimization'], 90),
    ('b0000000-0000-0000-0000-000000000030', 'a0000000-0000-0000-0000-000000000001',
     'useReducer', 'https://react.dev/reference/react/useReducer', NULL,
     '使用 reducer 管理复杂状态逻辑', ARRAY['hooks', 'reducer', 'state', 'dispatch'], 78),
    ('b0000000-0000-0000-0000-000000000031', 'a0000000-0000-0000-0000-000000000001',
     'useLayoutEffect', 'https://react.dev/reference/react/useLayoutEffect', NULL,
     '在浏览器绘制前同步执行副作用', ARRAY['hooks', 'effect', 'layout', 'dom'], 65),
    ('b0000000-0000-0000-0000-000000000032', 'a0000000-0000-0000-0000-000000000001',
     'useImperativeHandle', 'https://react.dev/reference/react/useImperativeHandle', NULL,
     '自定义暴露给父组件的 ref 方法', ARRAY['hooks', 'ref', 'imperative'], 55),
    ('b0000000-0000-0000-0000-000000000033', 'a0000000-0000-0000-0000-000000000001',
     'useDeferredValue', 'https://react.dev/reference/react/useDeferredValue', NULL,
     '延迟更新 UI 的非关键部分', ARRAY['hooks', 'performance', 'concurrent'], 60),
    ('b0000000-0000-0000-0000-000000000034', 'a0000000-0000-0000-0000-000000000001',
     'useTransition', 'https://react.dev/reference/react/useTransition', NULL,
     '将状态更新标记为非阻塞过渡', ARRAY['hooks', 'transition', 'concurrent'], 62),
    ('b0000000-0000-0000-0000-000000000035', 'a0000000-0000-0000-0000-000000000001',
     'useId', 'https://react.dev/reference/react/useId', NULL,
     '生成唯一 ID 用于无障碍属性', ARRAY['hooks', 'id', 'accessibility'], 50),
    ('b0000000-0000-0000-0000-000000000011', 'a0000000-0000-0000-0000-000000000002',
     '组合式 API', 'https://vuejs.org/guide/extras/composition-api-faq.html', NULL,
     '使用 setup() 函数组织组件逻辑', ARRAY['composition-api', 'setup', 'hooks'], 90),
    ('b0000000-0000-0000-0000-000000000012', 'a0000000-0000-0000-0000-000000000002',
     '响应式基础', 'https://vuejs.org/guide/essentials/reactivity-fundamentals.html', NULL,
     'ref() 和 reactive() 的使用', ARRAY['reactivity', 'ref', 'reactive'], 92),
    ('b0000000-0000-0000-0000-000000000013', 'a0000000-0000-0000-0000-000000000002',
     '侦听器', 'https://vuejs.org/guide/essentials/watchers.html', NULL,
     'watch() 和 watchEffect() 响应数据变化', ARRAY['watch', 'watcher', 'effect'], 80),
    ('b0000000-0000-0000-0000-000000000014', 'a0000000-0000-0000-0000-000000000002',
     'Vue Router', 'https://router.vuejs.org/', NULL,
     'Vue.js 官方路由管理器', ARRAY['router', 'navigation', 'spa'], 88),
    ('b0000000-0000-0000-0000-000000000015', 'a0000000-0000-0000-0000-000000000002',
     'Pinia 状态管理', 'https://pinia.vuejs.org/', NULL,
     'Vue 官方推荐的状态管理库', ARRAY['state-management', 'pinia', 'store'], 85),
    ('b0000000-0000-0000-0000-000000000036', 'a0000000-0000-0000-0000-000000000002',
     'computed 计算属性', 'https://vuejs.org/guide/essentials/computed.html', NULL,
     '基于响应式依赖缓存计算结果', ARRAY['computed', 'reactivity', 'cache'], 82),
    ('b0000000-0000-0000-0000-000000000037', 'a0000000-0000-0000-0000-000000000002',
     '组件 Props', 'https://vuejs.org/guide/components/props.html', NULL,
     '父组件向子组件传递数据', ARRAY['props', 'component', 'data-flow'], 80),
    ('b0000000-0000-0000-0000-000000000016', 'a0000000-0000-0000-0000-000000000003',
     '快速入门', 'https://docs.spring.io/spring-boot/docs/current/reference/html/getting-started.html', 'getting-started',
     'Spring Boot 项目创建和基础配置', ARRAY['quickstart', 'getting-started', 'config'], 95),
    ('b0000000-0000-0000-0000-000000000017', 'a0000000-0000-0000-0000-000000000003',
     'Web 开发', 'https://docs.spring.io/spring-boot/docs/current/reference/html/web.html', 'web.servlet.spring-web',
     'RESTful API、Servlet 容器配置', ARRAY['web', 'rest', 'api', 'servlet'], 90),
    ('b0000000-0000-0000-0000-000000000018', 'a0000000-0000-0000-0000-000000000003',
     '数据访问', 'https://docs.spring.io/spring-boot/docs/current/reference/html/data.html', 'data.sql',
     'JPA、JDBC、Flyway 数据库集成', ARRAY['data', 'jpa', 'jdbc', 'flyway', 'database'], 88),
    ('b0000000-0000-0000-0000-000000000019', 'a0000000-0000-0000-0000-000000000003',
     'Spring Security', 'https://docs.spring.io/spring-boot/docs/current/reference/html/web.html', 'web.security',
     '认证授权、JWT、OAuth2 集成', ARRAY['security', 'jwt', 'oauth', 'authentication'], 92),
    ('b0000000-0000-0000-0000-000000000020', 'a0000000-0000-0000-0000-000000000003',
     '配置文件', 'https://docs.spring.io/spring-boot/docs/current/reference/html/application-properties.html', NULL,
     'application.yml 配置详解', ARRAY['config', 'properties', 'yaml', 'profile'], 85),
    ('b0000000-0000-0000-0000-000000000021', 'a0000000-0000-0000-0000-000000000004',
     'Jetpack Compose', 'https://developer.android.com/jetpack/compose', NULL,
     '声明式 UI 框架', ARRAY['compose', 'ui', 'declarative'], 95),
    ('b0000000-0000-0000-0000-000000000022', 'a0000000-0000-0000-0000-000000000004',
     'Activity 生命周期', 'https://developer.android.com/guide/components/activities/activity-lifecycle', NULL,
     'Activity 各阶段回调详解', ARRAY['activity', 'lifecycle', 'state'], 88),
    ('b0000000-0000-0000-0000-000000000023', 'a0000000-0000-0000-0000-000000000004',
     'Room 数据库', 'https://developer.android.com/training/data-storage/room', NULL,
     'SQLite 抽象层，编译时验证 SQL', ARRAY['database', 'room', 'sqlite', 'persistence'], 82),
    ('b0000000-0000-0000-0000-000000000024', 'a0000000-0000-0000-0000-000000000004',
     'MVVM 架构', 'https://developer.android.com/topic/architecture', NULL,
     'Model-View-ViewModel 架构模式', ARRAY['architecture', 'mvvm', 'viewmodel', 'livedata'], 90),
    ('b0000000-0000-0000-0000-000000000025', 'a0000000-0000-0000-0000-000000000005',
     'App Router', 'https://nextjs.org/docs/app', NULL,
     '基于文件系统的路由，支持 RSC', ARRAY['router', 'app', 'rsc'], 95),
    ('b0000000-0000-0000-0000-000000000026', 'a0000000-0000-0000-0000-000000000005',
     '数据获取', 'https://nextjs.org/docs/app/building-your-application/data-fetching', NULL,
     'Server Components 中的数据获取策略', ARRAY['data-fetching', 'server', 'cache'], 88),
    ('b0000000-0000-0000-0000-000000000027', 'a0000000-0000-0000-0000-000000000005',
     'API Routes', 'https://nextjs.org/docs/app/building-your-application/routing/route-handlers', NULL,
     '在 Next.js 中创建 API 端点', ARRAY['api', 'route', 'handler', 'backend'], 85),
    ('b0000000-0000-0000-0000-000000000028', 'a0000000-0000-0000-0000-000000000005',
     '中间件', 'https://nextjs.org/docs/app/building-your-application/routing/middleware', NULL,
     '请求拦截和重定向', ARRAY['middleware', 'redirect', 'auth'], 78)
ON CONFLICT (id) DO NOTHING;
