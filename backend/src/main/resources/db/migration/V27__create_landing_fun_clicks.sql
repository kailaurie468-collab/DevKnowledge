-- V27: 独立技术展示页「确实好玩」全站总计数与每日每人限点 1 次
CREATE TABLE IF NOT EXISTS landing_fun_clicks (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_key VARCHAR(128) NOT NULL,
    click_date DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_landing_fun_clicks_actor_date UNIQUE (actor_key, click_date)
);

CREATE INDEX IF NOT EXISTS idx_landing_fun_clicks_date
    ON landing_fun_clicks(click_date DESC);
