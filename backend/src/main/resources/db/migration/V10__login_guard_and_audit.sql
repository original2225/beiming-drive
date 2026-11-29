-- ============================================================
-- V10：登录防爆破 + 审计日志落地
--
-- 【为什么登录限速不能复用 drv_reset_attempt 的「按 user_id 记」】
-- 登录时攻击者可能填一个根本不存在的邮箱。如果只按 user_id 记失败，
-- 「这个邮箱没被锁」就暴露了「这个邮箱不存在」—— 等于送了一个账号枚举器。
-- 所以这里按**邮箱地址本身**（lower(email)）记，不管账号存不存在都计数。
-- 代价是这张表会有不存在的邮箱行，需要定期清理（见 purge 接口 / 30 天保留）。
--
-- 【为什么不加在 drv_user 上做字段】
-- 密码找回踩过一次：`@Transactional` 会把「记失败次数」一起回滚，
-- 计数器永远是 0、限速完全失效、接口还照样回"还能试 5 次"。
-- 独立表 + 不加事务，是这套限速唯一验证过能用的写法。
-- ============================================================

CREATE TABLE IF NOT EXISTS drv_login_attempt (
    id        BIGSERIAL PRIMARY KEY,
    -- 小写归一后的邮箱。不存在的邮箱也会落这里，用于防枚举
    email     VARCHAR(190) NOT NULL,
    -- 来源 IP（可空）：同一 IP 轮换大量邮箱时用它兜底
    ip        VARCHAR(64),
    -- 'fail' = 密码错 / 账号不存在；'ok' = 成功（留一行便于看是否被撞开）
    result    VARCHAR(8)   NOT NULL DEFAULT 'fail',
    at        TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- 唯一查询形态：「这个邮箱最近 15 分钟失败几次」
CREATE INDEX IF NOT EXISTS idx_drv_login_attempt_email_time
    ON drv_login_attempt (email, at DESC);
-- 第二个形态：「这个 IP 最近 15 分钟失败几次」（撞库轮换邮箱时靠它）
CREATE INDEX IF NOT EXISTS idx_drv_login_attempt_ip_time
    ON drv_login_attempt (ip, at DESC);

COMMENT ON TABLE drv_login_attempt IS
    '登录尝试记录，用于 5 次/15 分钟防爆破；按邮箱记（含不存在的邮箱）以防账号枚举';


-- ============================================================
-- 审计日志：drv_audit 表在 V1 就建好了，但代码里零写入（空壳）。
-- 这里不新建表，只补注释说明字段语义，代码里开始真的写。
-- ============================================================
COMMENT ON TABLE drv_audit IS
    '操作审计：登录、上传、删除、彻底删除、改权限、改白名单等。由 AuditService 写入';