-- ============================================================
-- 远程下载器：全局调度（队列 + 并发上限 + 重试退避 + 重启收敛）
--
-- 背景：原本 RemoteController.create() 建完任务立刻 start()，等于「来一个跑一个」。
-- 没有全局并发上限，用户连贴 20 个链接就是 20 个任务同时抢带宽；
-- 失败了也不重试，一次网络抖动就永久 FAILED；更要紧的是 running 只存在
-- 进程内存里，进程一重启，库里写着 RUNNING 的行就再也没人来收 —— 永远卡住。
--
-- 这里补的是持久化的调度字段，让「谁在跑」这件事进数据库，
-- 进程重启后还能接着收敛。
-- ============================================================

-- 已尝试次数：失败后自增，达到上限才真的判 FAILED。
-- 不记次数就没法区分「第一次失败」和「重试三次都失败」。
ALTER TABLE drv_remote_job ADD COLUMN IF NOT EXISTS attempt INT NOT NULL DEFAULT 0;

-- 下次可运行时间：重试退避靠它。为空 = 立刻可以跑。
ALTER TABLE drv_remote_job ADD COLUMN IF NOT EXISTS next_run_at TIMESTAMPTZ;

-- 本次开始跑的时刻：用来判断「跑太久了的僵尸任务」。
-- 进程被 kill -9 时 finally 里的 running.remove() 不会执行，
-- 库里的 RUNNING 就没人收；调度器靠这个时间戳认定它已经死了。
ALTER TABLE drv_remote_job ADD COLUMN IF NOT EXISTS started_at TIMESTAMPTZ;

-- 结束时刻（DONE/FAILED/CANCELED 都写）。纯展示用，便于算耗时。
ALTER TABLE drv_remote_job ADD COLUMN IF NOT EXISTS finished_at TIMESTAMPTZ;

-- 任务来源：URL = 用户贴的直链，SHARE = 本站分享链接（走零拷贝转存，不真的下 HTTP）
ALTER TABLE drv_remote_job ADD COLUMN IF NOT EXISTS source VARCHAR(16) NOT NULL DEFAULT 'URL';

-- 来源是分享时记下 shareId，便于排查「这个任务是从哪个分享来的」
ALTER TABLE drv_remote_job ADD COLUMN IF NOT EXISTS share_id VARCHAR(24);

-- 队列扫描的索引：调度器每 2 秒查一次「到点可跑的 PENDING」，
-- 没有这个索引就会全表扫，任务攒到几千条时拖慢整个调度。
CREATE INDEX IF NOT EXISTS idx_drv_remote_job_queue
    ON drv_remote_job(status, next_run_at);
