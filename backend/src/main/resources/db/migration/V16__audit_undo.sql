-- 操作记录要能撤回，撤回要留痕（30 天保留由定时任务清）
ALTER TABLE drv_audit ADD COLUMN IF NOT EXISTS undone_at TIMESTAMPTZ;
ALTER TABLE drv_audit ADD COLUMN IF NOT EXISTS undone_by BIGINT;

-- 列表按时间倒序翻，索引给到 (created_at)
CREATE INDEX IF NOT EXISTS idx_drv_audit_time ON drv_audit(created_at DESC);

COMMENT ON COLUMN drv_audit.undone_at IS '被管理员撤回的时间，NULL = 仍生效';
