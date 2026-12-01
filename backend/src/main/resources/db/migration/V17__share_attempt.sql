-- 分享密码防爆破：同一分享 15 分钟内错 5 次就锁
CREATE TABLE IF NOT EXISTS drv_share_attempt (
    id         BIGSERIAL PRIMARY KEY,
    share_id   VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_drv_share_attempt ON drv_share_attempt(share_id, created_at DESC);
