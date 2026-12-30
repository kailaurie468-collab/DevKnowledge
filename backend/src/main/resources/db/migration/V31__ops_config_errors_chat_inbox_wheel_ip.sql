-- V31__ops_config_errors_chat_inbox_wheel_ip.sql
-- 统一迁移：热路径性能索引、动态运行配置中心、错误归档、站内双向客服聊天与信封收件箱、新人幸运大转盘、用户客户端 IP

-- ============================================================
-- 1. 热路径性能索引补齐 & 清理冗余英文分词 GIN 索引
-- ============================================================
CREATE INDEX IF NOT EXISTS idx_wiki_relations_user_id
    ON wiki_relations (user_id);

CREATE INDEX IF NOT EXISTS idx_demos_user_created
    ON demos (user_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_wiki_entities_user_page_path
    ON wiki_entities (user_id, page_path);

CREATE INDEX IF NOT EXISTS idx_kb_documents_kb_status_created
    ON kb_documents (kb_id, status, created_at DESC);

DROP INDEX IF EXISTS idx_kb_documents_content;

-- ============================================================
-- 2. 动态运行配置中心（runtime_configs）
-- ============================================================
CREATE TABLE IF NOT EXISTS runtime_configs (
    config_key   VARCHAR(128) PRIMARY KEY,
    category     VARCHAR(32) NOT NULL,
    value_type   VARCHAR(16) NOT NULL,
    config_value TEXT,
    is_secret    BOOLEAN NOT NULL DEFAULT FALSE,
    description  VARCHAR(500),
    updated_by   UUID REFERENCES users(id) ON DELETE SET NULL,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_runtime_configs_category
    ON runtime_configs (category);

-- 幂等初始化默认配置项（已有项不覆盖）
INSERT INTO runtime_configs (config_key, category, value_type, config_value, is_secret, description)
VALUES
    ('redis.enabled', 'redis', 'BOOLEAN', 'false', FALSE, '是否启用 Redis L2 缓存与分布式锁（支持后台热切换）'),
    ('redis.host', 'redis', 'STRING', '127.0.0.1', FALSE, 'Redis 服务主机地址'),
    ('redis.port', 'redis', 'INT', '6379', FALSE, 'Redis 服务端口'),
    ('redis.password', 'redis', 'STRING', NULL, TRUE, 'Redis 认证密码（AES-256-GCM 密文存储）'),
    ('redis.database', 'redis', 'INT', '0', FALSE, 'Redis 逻辑库编号'),
    ('redis.timeout_ms', 'redis', 'INT', '2000', FALSE, 'Redis 命令超时时间（毫秒）'),
    ('security.trust_forwarded_headers', 'security', 'BOOLEAN', 'true', FALSE, '是否信任反向代理透传的客户端 IP 请求头'),
    ('security.outbound_allow_fake_ip', 'security', 'BOOLEAN', 'false', FALSE, '出站 URL 校验是否放行本地代理 Fake-IP 网段（198.18.0.0/15）'),
    ('security.outbound_allowed_hosts', 'security', 'STRING', '', FALSE, '出站 URL 额外白名单主机（逗号分隔）'),
    ('ai.stream_idle_timeout_seconds', 'ai', 'INT', '45', FALSE, 'AI 流式输出空闲超时时间（秒）'),
    ('router.fast_model', 'router', 'STRING', '', FALSE, '意图路由 L3 快速模型覆盖名（留空使用默认）'),
    ('router.llm_timeout_ms', 'router', 'INT', '8000', FALSE, '意图路由与查询改写 LLM 超时时间（毫秒）'),
    ('rag.bm25_weight', 'rag', 'DOUBLE', '1.0', FALSE, '混合检索 RRF 中 BM25 通道权重'),
    ('rag.vector_weight', 'rag', 'DOUBLE', '1.0', FALSE, '混合检索 RRF 中向量通道权重'),
    ('observability.trace_retention_days', 'observability', 'INT', '14', FALSE, '请求链路追踪保留天数'),
    ('eval.weak_signal_capture_enabled', 'observability', 'BOOLEAN', 'true', FALSE, '是否自动采集线上弱信号进入评测收件箱'),
    ('feature.support_chat.enabled', 'feature', 'BOOLEAN', 'true', FALSE, '是否开启站内开发者实时聊天入口'),
    ('feature.inbox.enabled', 'feature', 'BOOLEAN', 'true', FALSE, '是否开启开发者信封收件箱'),
    ('feature.lucky_wheel.enabled', 'feature', 'BOOLEAN', 'true', FALSE, '是否开启新人幸运大转盘活动'),
    ('lucky_wheel.only_new_users', 'feature', 'BOOLEAN', 'false', FALSE, '是否仅限新注册用户参与幸运大转盘'),
    ('lucky_wheel.max_spins_per_ip_per_day', 'feature', 'INT', '10', FALSE, '单个 IP 每日允许的最大抽奖次数')
ON CONFLICT (config_key) DO NOTHING;

-- ============================================================
-- 3. 后台最近错误归档与筛选（ALTER error_reports）
-- ============================================================
ALTER TABLE error_reports
    ADD COLUMN IF NOT EXISTS archived BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS archived_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS archived_by UUID REFERENCES users(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS archive_note VARCHAR(500);

CREATE INDEX IF NOT EXISTS idx_error_reports_archived_created
    ON error_reports (archived, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_error_reports_source_archived_created
    ON error_reports (source, archived, created_at DESC);

-- ============================================================
-- 4. 站内双向实时聊天 & 开发者信封收件箱
-- ============================================================
CREATE TABLE IF NOT EXISTS support_chat_threads (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id              UUID UNIQUE NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    status               VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    last_message_at      TIMESTAMPTZ,
    last_message_preview VARCHAR(200),
    user_unread_count    INT NOT NULL DEFAULT 0,
    admin_unread_count   INT NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_support_chat_threads_last_msg
    ON support_chat_threads (last_message_at DESC NULLS LAST);

CREATE TABLE IF NOT EXISTS support_chat_messages (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    thread_id   UUID NOT NULL REFERENCES support_chat_threads(id) ON DELETE CASCADE,
    sender_id   UUID REFERENCES users(id) ON DELETE SET NULL,
    sender_role VARCHAR(16) NOT NULL,
    content     TEXT NOT NULL,
    read_at     TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_support_chat_messages_thread_created
    ON support_chat_messages (thread_id, created_at DESC);

CREATE TABLE IF NOT EXISTS user_envelopes (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    recipient_user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    sender_user_id    UUID REFERENCES users(id) ON DELETE SET NULL,
    sender_name       VARCHAR(100) NOT NULL DEFAULT '开发者',
    category          VARCHAR(32) NOT NULL DEFAULT 'DEVELOPER',
    title             VARCHAR(200) NOT NULL,
    body              TEXT NOT NULL,
    encrypted_payload TEXT,
    payload_preview   VARCHAR(255),
    is_read           BOOLEAN NOT NULL DEFAULT FALSE,
    read_at           TIMESTAMPTZ,
    claimed_at        TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_user_envelopes_recipient_read_created
    ON user_envelopes (recipient_user_id, is_read, created_at DESC);

-- ============================================================
-- 5. 新人幸运大转盘（奖品配置 / 独立 Key 池 / 抽奖审计记录）
-- ============================================================
CREATE TABLE IF NOT EXISTS lucky_wheel_prizes (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name              VARCHAR(100) NOT NULL,
    prize_type        VARCHAR(32) NOT NULL,
    description       VARCHAR(500),
    weight            INT NOT NULL DEFAULT 10,
    total_stock       INT NOT NULL DEFAULT -1,
    remaining_stock   INT NOT NULL DEFAULT -1,
    provider          VARCHAR(64),
    base_url          VARCHAR(512),
    model_name        VARCHAR(128),
    encrypted_api_key TEXT,
    token_amount      BIGINT NOT NULL DEFAULT 0,
    enabled           BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order        INT NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS lucky_wheel_key_pool (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    prize_id          UUID NOT NULL REFERENCES lucky_wheel_prizes(id) ON DELETE CASCADE,
    encrypted_api_key TEXT NOT NULL,
    key_mask          VARCHAR(64) NOT NULL,
    status            VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
    assigned_user_id  UUID REFERENCES users(id) ON DELETE SET NULL,
    assigned_at       TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_lucky_wheel_key_pool_prize_status
    ON lucky_wheel_key_pool (prize_id, status);

CREATE TABLE IF NOT EXISTS lucky_wheel_spins (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id            UUID UNIQUE NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    prize_id           UUID REFERENCES lucky_wheel_prizes(id) ON DELETE SET NULL,
    prize_name         VARCHAR(100) NOT NULL,
    prize_type         VARCHAR(32) NOT NULL,
    token_amount       BIGINT NOT NULL DEFAULT 0,
    fulfillment_status VARCHAR(24) NOT NULL DEFAULT 'NONE',
    key_pool_id        UUID REFERENCES lucky_wheel_key_pool(id) ON DELETE SET NULL,
    envelope_id        UUID REFERENCES user_envelopes(id) ON DELETE SET NULL,
    fulfilled_at       TIMESTAMPTZ,
    fulfilled_by       UUID REFERENCES users(id) ON DELETE SET NULL,
    client_ip          VARCHAR(64),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_lucky_wheel_spins_ip_created
    ON lucky_wheel_spins (client_ip, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_lucky_wheel_spins_fulfillment
    ON lucky_wheel_spins (fulfillment_status, created_at DESC);

-- 仅当奖品表为空时初始化默认 7 档奖项，避免覆盖管理员后续自定义配置
INSERT INTO lucky_wheel_prizes (name, prize_type, description, weight, token_amount, sort_order)
SELECT v.name, v.prize_type, v.description, v.weight, v.token_amount, v.sort_order
FROM (
    VALUES
        ('谢谢参与', 'THANKS', '感谢参与，祝你使用愉快', 30::INT, 0::BIGINT, 1::INT),
        ('100K 体验额度', 'API_KEY', '100K Token 体验 API Key 额度', 28::INT, 100000::BIGINT, 2::INT),
        ('200K 标准额度', 'API_KEY', '200K Token 标准 API Key 额度', 20::INT, 200000::BIGINT, 3::INT),
        ('1M 进阶额度', 'API_KEY', '1M Token 进阶 API Key 额度', 12::INT, 1000000::BIGINT, 4::INT),
        ('5M 高能额度', 'API_KEY', '5M Token 高能 API Key 额度', 6::INT, 5000000::BIGINT, 5::INT),
        ('10M 旗舰额度', 'API_KEY', '10M Token 旗舰 API Key 额度', 3::INT, 10000000::BIGINT, 6::INT),
        ('1 亿锦鲤大奖', 'API_KEY', '1 亿 Token 超级锦鲤 API Key 额度', 1::INT, 100000000::BIGINT, 7::INT)
) AS v(name, prize_type, description, weight, token_amount, sort_order)
WHERE NOT EXISTS (SELECT 1 FROM lucky_wheel_prizes);

-- ============================================================
-- 6. 后台用户列表客户端 IP 记录（ALTER users）
-- ============================================================
ALTER TABLE users
    ADD COLUMN IF NOT EXISTS register_ip VARCHAR(64),
    ADD COLUMN IF NOT EXISTS last_login_ip VARCHAR(64),
    ADD COLUMN IF NOT EXISTS last_login_at TIMESTAMPTZ;
