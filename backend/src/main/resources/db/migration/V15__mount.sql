-- 外部盘挂载（2026-11-30）
--
-- 目的：云盘里多一个「盘位」，把一个外部云（当前是 OneDrive）当成一块盘浏览。
-- 浏览走对方的接口懒加载，文件树**不落 drv_node**，所以这里的记录只是"怎么连"，
-- 不是"存了什么" —— 这一点和 blobs 那套存储后端是两件事，别混。
--
-- config 里放的是 refresh_token 这类凭据，落库前必须用 DRIVE_SECRET 派生的密钥加密
-- （和 JWT 密钥分开派生），禁止明文。任何日志、错误响应都不得回显该字段。

CREATE TABLE drv_mount (
    id          BIGSERIAL PRIMARY KEY,
    owner_id    BIGINT       NOT NULL REFERENCES drv_user(id) ON DELETE CASCADE,
    name        VARCHAR(64)  NOT NULL,             -- 展示名，如 OneDrive
    kind        VARCHAR(16)  NOT NULL,             -- onedrive / webdav / s3 …
    config      TEXT         NOT NULL,             -- 加密后的 JSON
    read_only   BOOLEAN      NOT NULL DEFAULT TRUE,
    enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uk_drv_mount_owner_name UNIQUE (owner_id, name)
);

CREATE INDEX idx_drv_mount_owner ON drv_mount(owner_id) WHERE enabled;

COMMENT ON COLUMN drv_mount.config IS '加密后的连接凭据 JSON；含 refresh_token，禁止明文与回显';
COMMENT ON COLUMN drv_mount.kind   IS '挂载类型；实现按类型分派，不在此表放类型特有字段';
