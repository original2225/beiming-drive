"""北冥云盘 备份 / 恢复 脚本。

## 备份什么（为什么是这些）
- **pgdata 卷 → 不直接拷**。正在运行的 PostgreSQL 数据目录是一致的，但直接 tar
  会在错误的时刻抓到撕裂状态。正确做法是 `pg_dump -Fc`（自定义格式，压缩 + 支持
  单表恢复）。库只有 64MB，全量 dump 几秒。
- **blobs 卷 → tar**。文件实体按 sha256 分层存，是「内容」，不是数据库能重建的东西。
  丢了就是真丢文件。必须备。
- **searchidx 卷 → 不备**。Lucene 索引是**可重建的派生数据**（启动时 SearchBootstrap
  按库内节点数自动全量重建），备它等于备缓存，还得多一个恢复步骤。跳过。
- **remote 卷 → 不备**。远程下载临时分片，任务完成即无用。

## 恢复演练（关键：绝不碰生产库）
恢复验证在**临时数据库容器**里做：把 dump 灌进一个一次性 postgres，
比对核心表行数。生产库 `drive-postgres` 全程只读（只跑 pg_dump）。

用法：
    python scripts/backup.py backup            # 备份到 backups/<时间戳>/
    python scripts/backup.py verify            # 恢复演练（临时库，不动生产）
    python scripts/backup.py list              # 列已有备份
    python scripts/backup.py restore <名字>    # 真正恢复（要求显式 --yes）
"""
import argparse
import datetime
import json
import os
import shutil
import subprocess
import sys
import tarfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
STORE = os.path.dirname(HERE)
COMPOSE = ["docker", "compose", "-f", "compose.prod.yml"]
BACKUP_ROOT = os.path.join(STORE, "backups")

DB_SERVICE = "postgres"
DB_NAME_DEFAULT = "beiming_drive"
DB_USER_DEFAULT = "beiming"
BLOB_VOLUME = "beiming-drive_blobs"

# 恢复演练要比对的核心表（数量对得上 = dump 内容完整）
CORE_TABLES = ["drv_user", "drv_node", "drv_share", "drv_session",
               "drv_register_whitelist", "drv_download_log", "drv_star"]


def run(cmd, **kw):
    return subprocess.run(cmd, cwd=STORE, capture_output=True, text=True, **kw)


def psql(sql, container="drive-postgres", db=None, user=None):
    """在生产容器上执行（只用于 reads 和 dump，绝不在演练里写）。"""
    db = db or DB_NAME_DEFAULT
    user = user or DB_USER_DEFAULT
    cmd = ["docker", "exec", "-i", container, "psql", "-U", user, "-d", db, "-tAc", sql]
    p = subprocess.run(cmd, capture_output=True, text=True)
    return (p.stdout or "").strip(), (p.stderr or "").strip()


def db_running():
    p = run(["docker", "inspect", "-f", "{{.State.Running}}", "drive-postgres"])
    return (p.stdout or "").strip() == "true"


def ensure_db(timeout=90):
    """备份的前置条件：容器在跑。

    12-03、12-05 两次空跑都是卡在这一步——docker exec 直接报
    "container ... is not running"，dump 一个字节都没产出。
    这里先探活，不在跑就 compose up -d postgres，等 healthy 再继续；
    起不来就显式失败，别再让下游喷一条看不懂的 pg_dump 报错。
    """
    if db_running():
        return True
    print("  drive-postgres 未运行，尝试 docker compose up -d postgres …")
    p = run(COMPOSE + ["up", "-d", "postgres"])
    if p.returncode != 0:
        print("  容器启动失败:", (p.stderr or p.stdout).strip()[:400])
        return False
    waited = 0
    while waited < timeout:
        h = run(["docker", "inspect", "-f", "{{.State.Health.Status}}",
                 "drive-postgres"]).stdout.strip()
        if h == "healthy":
            print(f"  drive-postgres 已 healthy（等了 {waited}s）")
            return True
        time.sleep(3)
        waited += 3
    print(f"  drive-postgres {timeout}s 内没到 healthy，放弃本次备份")
    return False


def env_val(key, default=None):
    """读 .env 里的值（不打印密码）。"""
    path = os.path.join(STORE, ".env")
    if not os.path.exists(path):
        return default
    for line in open(path, encoding="utf-8", errors="replace"):
        line = line.strip()
        if line.startswith(key + "="):
            return line.split("=", 1)[1].strip()
    return default


# ---------------------------------------------------------------- 备份
def do_backup():
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    out = os.path.join(BACKUP_ROOT, stamp)
    if not ensure_db():
        return 1
    os.makedirs(out, exist_ok=True)

    db = env_val("POSTGRES_DB", DB_NAME_DEFAULT)
    user = env_val("POSTGRES_USER", DB_USER_DEFAULT)

    print(f"== 备份到 {out} ==")

    # 1) 数据库：pg_dump -Fc 直接写进容器内文件，再 docker cp 出来
    print("  [1/3] pg_dump 数据库…")
    inner = f"/tmp/{db}-{stamp}.dump"
    p = run(["docker", "exec", "drive-postgres",
             "pg_dump", "-U", user, "-d", db, "-Fc", "-f", inner])
    if p.returncode != 0:
        print("  pg_dump 失败:", p.stderr[:400])
        shutil.rmtree(out, ignore_errors=True)  # 别留个空目录冒充"今天的备份"
        return 1
    dump_path = os.path.join(out, "db.dump")
    p = run(["docker", "cp", f"drive-postgres:{inner}", dump_path])
    run(["docker", "exec", "drive-postgres", "rm", "-f", inner])
    if p.returncode != 0 or not os.path.exists(dump_path):
        print("  docker cp 失败:", p.stderr[:400])
        shutil.rmtree(out, ignore_errors=True)
        return 1
    size_db = os.path.getsize(dump_path)
    print(f"        db.dump {size_db / 1024 / 1024:.1f} MB")

    # 2) blobs：起一个临时容器把卷打包，直接落到宿主机
    print("  [2/3] 打包 blobs 卷…")
    blob_tar_name = "blobs.tar.gz"
    p = run(["docker", "run", "--rm",
             "-v", f"{BLOB_VOLUME}:/data:ro",
             "-v", f"{out}:/out",
             "alpine", "tar", "-czf", f"/out/{blob_tar_name}", "-C", "/data", "."])
    if p.returncode != 0:
        print("  blobs 打包失败:", p.stderr[:400])
        return 1
    size_blobs = os.path.getsize(os.path.join(out, blob_tar_name))
    print(f"        {blob_tar_name} {size_blobs / 1024 / 1024:.1f} MB")

    # 3) 清单：行数 + 校验和，恢复后据此比对
    print("  [3/3] 记录校验清单…")
    counts = {}
    for t in CORE_TABLES:
        v, _ = psql(f"select count(*) from {t};")
        counts[t] = int(v) if v.isdigit() else -1
    manifest = {
        "created": stamp,
        "database": db,
        "db_dump_bytes": size_db,
        "blobs_tar_bytes": size_blobs,
        "table_counts": counts,
        "blob_count": int(blob_count()) if blob_count().isdigit() else -1,
        "note": "searchidx / remote 卷有意不备份（派生数据/临时分片，见脚本头注释）",
    }
    with open(os.path.join(out, "manifest.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)

    print(f"\n== 备份完成 ==")
    print(f"  {out}")
    for k, v in counts.items():
        print(f"    {k}: {v}")
    print(f"    blob 文件: {manifest['blob_count']}")
    prune_old()
    return 0


def blob_count():
    p = run(["docker", "run", "--rm", "-v", f"{BLOB_VOLUME}:/data:ro",
             "alpine", "sh", "-c",
             "find /data -type f -name '[0-9a-f]*' -size +0c | wc -l"])
    return (p.stdout or "0").strip()


def prune_old(keep=7):
    """只保留最近 keep 份。备份目录无限增长会把最后那点磁盘也吃满。"""
    if not os.path.isdir(BACKUP_ROOT):
        return
    dirs = sorted([d for d in os.listdir(BACKUP_ROOT)
                   if os.path.isdir(os.path.join(BACKUP_ROOT, d))], reverse=True)
    for d in dirs[keep:]:
        shutil.rmtree(os.path.join(BACKUP_ROOT, d), ignore_errors=True)
        print(f"  （清理旧备份 {d}）")


# ---------------------------------------------------------------- 恢复演练
def do_verify(name=None):
    """把备份灌进**临时** postgres，比对行数。生产容器全程只读。"""
    target = _resolve_backup(name)
    if not target:
        return 1
    print(f"== 恢复演练：{os.path.basename(target)} ==")
    manifest = json.load(open(os.path.join(target, "manifest.json"), encoding="utf-8"))
    dump = os.path.join(target, "db.dump")
    if not os.path.exists(dump):
        print("  找不到 db.dump")
        return 1

    container = "drive-restore-drill"
    run(["docker", "rm", "-f", container])
    print("  启动临时 postgres（不挂生产卷、不碰生产库）…")
    p = run(["docker", "run", "-d", "--name", container,
             "-e", f"POSTGRES_PASSWORD={env_val('POSTGRES_PASSWORD', 'drillpass')}",
             "-e", f"POSTGRES_DB={manifest['database']}",
             "-e", f"POSTGRES_USER={manifest['database'] and (env_val('POSTGRES_USER', DB_USER_DEFAULT))}",
             "postgres:16-alpine"])
    if p.returncode != 0:
        print("  启动失败:", p.stderr[:400])
        return 1

    try:
        # 等就绪
        ready = False
        for _ in range(40):
            v, _ = psql("select 1;", container=container,
                        db=manifest["database"], user=env_val("POSTGRES_USER", DB_USER_DEFAULT))
            if v.strip() == "1":
                ready = True
                break
            import time
            time.sleep(1)
        if not ready:
            print("  临时库没起来")
            return 1
        print("  临时库就绪，灌 dump…")
        p = subprocess.run(
            ["docker", "exec", "-i", container, "pg_restore",
             "-U", env_val("POSTGRES_USER", DB_USER_DEFAULT),
             "-d", manifest["database"], "--no-owner", "--no-privileges"],
            stdin=open(dump, "rb"), capture_output=True)
        # pg_restore 对「role 不存在」之类会打 warning 但退出码可能非 0，不算失败
        err = (p.stderr or b"").decode("utf-8", "replace")
        fatal = [l for l in err.splitlines() if "error:" in l.lower()]
        print(f"  pg_restore 退出码={p.returncode}，error 行数={len(fatal)}")
        for l in fatal[:5]:
            print("   ", l)

        print("\n  行数比对（备份时 → 恢复后）：")
        ok = True
        for t, expect in manifest["table_counts"].items():
            v, _ = psql(f"select count(*) from {t};", container=container,
                        db=manifest["database"], user=env_val("POSTGRES_USER", DB_USER_DEFAULT))
            got = int(v) if v.isdigit() else -1
            mark = "OK  " if got == expect else "差异"
            if got != expect:
                ok = False
            print(f"    [{mark}] {t}: {expect} → {got}")

        # blobs 完整性：tar 能列出来 + 文件数与清单一致
        btar = os.path.join(target, "blobs.tar.gz")
        if os.path.exists(btar):
            n = 0
            with tarfile.open(btar, "r:gz") as tf:
                for m in tf.getmembers():
                    name = os.path.basename(m.name)
                    if m.isfile() and len(name) == 64 and all(c in "0123456789abcdef" for c in name):
                        n += 1
            mark = "OK  " if n == manifest.get("blob_count", -1) else "差异"
            if n != manifest.get("blob_count", -1):
                ok = False
            print(f"    [{mark}] blobs 归档内文件数: {manifest.get('blob_count')} → {n}")
        else:
            print("    [差异] 没有 blobs.tar.gz")
            ok = False

        print(f"\n== 演练结论：{'通过' if ok else '不通过'} ==")
        return 0 if ok else 1
    finally:
        run(["docker", "rm", "-f", container])
        print("  临时容器已删除")


# ---------------------------------------------------------------- 真恢复
def do_restore(name):
    """真恢复：停 app → 灌库 → 还原 blobs。危险操作，必须 --yes。"""
    target = _resolve_backup(name)
    if not target:
        return 1
    print(f"!! 将从 {os.path.basename(target)} 恢复生产数据")
    print("   app 会先停掉；恢复完成后需手动起回来。")
    manifest = json.load(open(os.path.join(target, "manifest.json"), encoding="utf-8"))
    db = manifest["database"]
    user = env_val("POSTGRES_USER", DB_USER_DEFAULT)

    print("  [1/4] 停 app（避免恢复时还在写）…")
    run(COMPOSE + ["stop", "app"])

    print("  [2/4] 清空并重建数据库…")
    psql(f"drop schema public cascade; create schema public;", db=db, user=user)

    print("  [3/4] 灌 dump…")
    p = subprocess.run(["docker", "exec", "-i", "drive-postgres", "pg_restore",
                        "-U", user, "-d", db, "--no-owner", "--no-privileges"],
                       stdin=open(os.path.join(target, "db.dump"), "rb"),
                       capture_output=True)
    err = (p.stderr or b"").decode("utf-8", "replace")
    fatal = [l for l in err.splitlines() if "error:" in l.lower()]
    print(f"        退出码={p.returncode} error 行={len(fatal)}")

    print("  [4/4] 还原 blobs 卷（清空后解包）…")
    btar = os.path.join(target, "blobs.tar.gz")
    if os.path.exists(btar):
        # 用临时容器以 root 身份清空+解包，再用 chown 还给容器内 drive 用户
        run(["docker", "run", "--rm", "-v", f"{BLOB_VOLUME}:/data",
             "-v", f"{target}:/in", "alpine",
             "sh", "-c", "rm -rf /data/* && tar -xzf /in/blobs.tar.gz -C /data && "
                         "chown -R 100:101 /data"])
        print("        blobs 已还原")
    else:
        print("        没有 blobs 归档，跳过")

    print("\n== 恢复完成。现在起回 app：==")
    print(f"  docker compose -f compose.prod.yml up -d app")
    print("  起来后先看 /actuator/health，再抽查文件能不能下载。")
    return 0


def do_list():
    if not os.path.isdir(BACKUP_ROOT):
        print("还没有备份")
        return 0
    for d in sorted(os.listdir(BACKUP_ROOT), reverse=True):
        full = os.path.join(BACKUP_ROOT, d)
        if not os.path.isdir(full):
            continue
        mf = os.path.join(full, "manifest.json")
        if os.path.exists(mf):
            m = json.load(open(mf, encoding="utf-8"))
            print(f"  {d}  db={m['db_dump_bytes']/1024/1024:.1f}MB "
                  f"blobs={m['blobs_tar_bytes']/1024/1024:.1f}MB "
                  f"用户={m['table_counts'].get('drv_user')} "
                  f"节点={m['table_counts'].get('drv_node')}")
        else:
            print(f"  {d}  (缺少 manifest)")
    return 0


def _resolve_backup(name=None):
    if not os.path.isdir(BACKUP_ROOT):
        print("还没有任何备份，先跑 backup")
        return None
    dirs = sorted([d for d in os.listdir(BACKUP_ROOT)
                   if os.path.isdir(os.path.join(BACKUP_ROOT, d))], reverse=True)
    if not dirs:
        print("还没有任何备份，先跑 backup")
        return None
    chosen = name or dirs[0]
    full = os.path.join(BACKUP_ROOT, chosen)
    if not os.path.isdir(full):
        print(f"找不到备份 {chosen}（可用：{', '.join(dirs)}）")
        return None
    return full


def main():
    ap = argparse.ArgumentParser(description="北冥云盘备份/恢复")
    ap.add_argument("action", choices=["backup", "verify", "list", "restore"])
    ap.add_argument("name", nargs="?", help="备份名字（默认最新一份）")
    ap.add_argument("--yes", action="store_true", help="restore 必须显式确认")
    a = ap.parse_args()

    if a.action == "backup":
        return do_backup()
    if a.action == "verify":
        return do_verify(a.name)
    if a.action == "list":
        return do_list()
    if a.action == "restore":
        if not a.yes:
            print("拒绝：restore 会覆盖生产数据，必须加 --yes")
            return 2
        return do_restore(a.name)
    return 1


if __name__ == "__main__":
    sys.exit(main())