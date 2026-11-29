-- 文件版本历史
--
-- 设计要点：
--   · 只给「文件」存历史，目录不存（目录改名/移动不需要版本）。
--   · sha 复用：新版本和旧版本内容一样时不记一条（内容没变就没有「版本」可言）。
--   · 一条 drv_version 行 = 一份对 blob 的引用。BlobGcService 的引用集
--     必须把这张表算进去，否则旧版本的实体会被当孤儿删掉，历史只剩空记录。
--   · keep 上限在应用层做（每文件保留最近 N 个），不在库里写死，
--     因为将来可能按重要文件单独放宽。

create table drv_version (
    id          bigserial primary key,
    node_id     bigint       not null references drv_node(id) on delete cascade,
    sha256      char(64)     not null,
    size        bigint       not null default 0,
    mime        varchar(190),
    -- 谁传的这一版。被删号的用户置空，历史本身不跟着消失。
    saved_by    bigint       references drv_user(id) on delete set null,
    saved_at    timestamptz  not null default now(),
    -- 用户手动写的一句话备注，比如「改完第三章」
    note        varchar(200)
);

-- 查某个文件的历史：按时间倒序，这条索引直接覆盖
create index idx_drv_version_node on drv_version(node_id, saved_at desc);

-- GC 扫引用集时要全表取 sha，单独给一列索引
create index idx_drv_version_sha on drv_version(sha256);
