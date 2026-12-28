-- V29: 支持单个 AI 配置绑定多个模型 ID（models JSONB 数组，model 保留为当前激活/默认模型）
ALTER TABLE user_ai_configs
    ADD COLUMN IF NOT EXISTS models JSONB NOT NULL DEFAULT '[]'::jsonb;

-- 回填存量配置，将当前单模型 model 同步写入 models 数组
UPDATE user_ai_configs
SET models = jsonb_build_array(btrim(model))
WHERE model IS NOT NULL
  AND btrim(model) <> ''
  AND (models IS NULL OR models = '[]'::jsonb);
