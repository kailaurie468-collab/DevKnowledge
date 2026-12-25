# 新环境数据库冷启动基线说明（V22 等价）

## 背景与原因

已提交的 Flyway 迁移脚本 V18__optimize_bm25_tsvector.sql 依赖非标准 PostgreSQL 扩展 zhparser（需手工编译 C 扩展 scws/zhparser），尽管 V19 已回退至 Java Jieba 分词配合 PostgreSQL 内置 simple 配置，但受 Flyway 校验和不可篡改约束，V1 至 V22 历史脚本不能直接修改。

因此本目录提供与 V1 至 V22 最终结构完全等价的冷启动初始化脚本 V22__baseline_schema.sql（跳过 zhparser 依赖，仅依赖标准 pgvector 扩展），用于全新空库一键建表，再由 Flyway baseline-on-migrate 建立版本 22 基线并无缝承接后续 V23 及之后的全部迁移。

## 方式一：使用根目录 docker-compose.yml 一键启动（推荐）

1. 在项目根目录复制环境变量模板并填入本地随机密钥与密码：

```bash
cp .env.example .env
# 编辑 .env：设置 DB_PASSWORD、JWT_SECRET、AES_MASTER_KEY，并将 FLYWAY_BASELINE_ON_MIGRATE=true
```

2. 启动标准 PostgreSQL 16 + pgvector 容器（全新空卷首次启动会自动执行 V22__baseline_schema.sql）：

```bash
docker compose up -d
docker compose ps
```

3. 启动后端服务：

```bash
cd backend && mvn spring-boot:run
```

Flyway 检测到非空业务库且尚无 flyway_schema_history 表时，会在 baseline-on-migrate=true 与 baseline-version=22 配置下自动写入版本 22 基线记录，跳过 V1 至 V22（含 V18 zhparser），并正常执行 V23+ 增量迁移。

## 方式二：手动初始化已有 PostgreSQL 16 + pgvector 实例

1. 创建空库并导入 V22 基线脚本：

```bash
createdb -U postgres devknowledge
psql -U postgres -d devknowledge -f backend/src/main/resources/db/baseline/V22__baseline_schema.sql
```

2. 在 .env 或启动环境变量中设置 FLYWAY_BASELINE_ON_MIGRATE=true 与 FLYWAY_BASELINE_VERSION=22 后启动后端即可。

## 老环境升级注意事项

- 已有 flyway_schema_history 表的存量数据库，保持默认 FLYWAY_BASELINE_ON_MIGRATE=false 即可，切勿在存量库重复执行 V22__baseline_schema.sql。
- 生产与开发环境均已强制开启 spring.flyway.clean-disabled=true，严禁在任何默认配置中启用自动清库。
