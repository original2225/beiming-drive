-- ============================================================
-- V11：缩略图
--
-- 缩略图**不存数据库**，只存磁盘文件（独立卷 thumbs），
-- 这里只加一个「是否需要生成」的标记列，避免每次列表都去查磁盘。
--
-- 为什么不存数据库：
--   1. 缩略图是派生数据，原文件删了它就该没；存库里反而要维护外键/级联。
--   2. 二进制塞库会让 pgdata 卷膨胀，备份也跟着变重。
--   3. 换尺寸/换格式时直接清空卷重建即可，不用动 schema。
--
-- thumb_state 取值：
--   NULL  = 还没尝试过（老数据 / 新上传尚未处理）→ 回填任务会捡
--   'ok'  = 已生成
--   'skip'= 不是图片，或有图但解码失败/超大 → 不再重试
-- 用状态列而不是「磁盘上有没有」，是为了记住「试过但失败」，
-- 否则每轮回填都会重试一遍坏文件。
-- ============================================================

ALTER TABLE drv_node ADD COLUMN IF NOT EXISTS thumb_state varchar(8);

COMMENT ON COLUMN drv_node.thumb_state IS
    '缩略图状态：NULL=待处理，ok=已生成，skip=非图片或失败不再重试';

-- 回填任务按「是图片 + 待处理」扫，给个部分索引
CREATE INDEX IF NOT EXISTS idx_drv_node_thumb_todo
    ON drv_node (id)
    WHERE thumb_state IS NULL AND kind = 'file' AND status = 'READY';