"""回收站：进入已删文件夹、单独恢复其中一条。

要证的是这几件真事：

  1. 删掉一个非空文件夹后，回收站列表**只**出现顶层那一条（不炸出一堆子项）
  2. 但能通过 children 接口进去看里面的东西
  3. 单独恢复其中一个文件 → 它真的回到可见空间、内容对得上
  4. **父目录还在回收站里时，恢复出来的文件有地方落脚**（父目录链自动重建）
  5. 单独恢复其中一个子文件夹 → 整个子文件夹的子树跟着回来
  6. 恢复后其余兄弟仍然留在回收站里（不是偷偷全恢复了）
  7. 配额只加回被恢复的那部分，不是整个文件夹
  8. 边界：对普通文件调 children → 400；对不在回收站里的条目 → 409

第 4 条最关键。`original_path` 是 `/Test/a.txt`，但 `/Test` 本身在回收站里，
直接搬回去会挂在一个不存在的目录下 —— 列表看不见、也进不去。
这也是原来「只允许恢复顶层」那条限制存在的原因，现在按需重建父目录链来解。
"""
import hashlib
import json
import os
import random
import subprocess
import sys
import urllib.error
import urllib.request

BASE = "http://127.0.0.1:8140/api/v1"
COMPOSE = ["docker", "compose", "-f", "compose.prod.yml"]
HERE = os.path.dirname(os.path.abspath(__file__))
STORE = os.path.dirname(os.path.dirname(HERE))

results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f"  — {detail}" if detail else ""))


def http(method, path, body=None, token=None):
    h, data = {}, None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read() or b"{}")
        except Exception:
            return e.code, {}


def psql(sql):
    p = subprocess.run(COMPOSE + ["exec", "-T", "postgres", "psql", "-U", "beiming",
                                  "-d", "beiming_drive", "-tAc", sql],
                       cwd=STORE, capture_output=True, text=True)
    return (p.stdout or "").strip()


def upload(token, name, content: bytes, parent_id):
    bd = "----rt" + str(random.randint(10 ** 8, 10 ** 9))
    data = b"".join([
        (f"--{bd}\r\nContent-Disposition: form-data; name=\"parentId\"\r\n\r\n"
         f"{parent_id}\r\n").encode(),
        (f"--{bd}\r\nContent-Disposition: form-data; name=\"file\"; "
         f"filename=\"{name}\"\r\nContent-Type: application/octet-stream\r\n\r\n").encode(),
        content,
        f"\r\n--{bd}--\r\n".encode(),
    ])
    req = urllib.request.Request(
        BASE + "/files/upload", data=data, method="POST",
        headers={"Content-Type": f"multipart/form-data; boundary={bd}",
                 "Authorization": "Bearer " + token})
    with urllib.request.urlopen(req, timeout=180) as r:
        return json.loads(r.read())["data"]["id"]


def download_sha(token, node_id):
    req = urllib.request.Request(BASE + f"/files/{node_id}/download",
                                 headers={"Authorization": "Bearer " + token})
    h = hashlib.sha256()
    with urllib.request.urlopen(req, timeout=120) as r:
        while True:
            c = r.read(256 * 1024)
            if not c:
                break
            h.update(c)
    return h.hexdigest()


def allow_signup(email):
    psql(f"insert into drv_register_whitelist(pattern,kind,note) "
         f"values('{email}','email','verify_trash_one') on conflict do nothing")


def make_admin(tag):
    email = f"trashtest{random.randint(10 ** 7, 10 ** 8)}@local"
    allow_signup(email)
    st, r = http("POST", "/auth/register",
                 {"email": email, "nickname": f"回收{tag}", "password": "TestPass123!"})
    if st != 200 or r.get("code") != 0:
        raise SystemExit(f"注册失败: HTTP {st} {r}")
    uid = int(psql(f"select id from drv_user where email='{email}'"))
    # 建目录只有管理员能建，测试要造目录结构，所以提权
    psql(f"update drv_user set role='SUPER_ADMIN' where id={uid}")
    st, r = http("POST", "/auth/login", {"email": email, "password": "TestPass123!"})
    return email, r["data"]["token"], uid


def cleanup_all():
    like = "email like 'trashtest%'"
    uids = [x for x in psql(f"select id from drv_user where {like}").split() if x]
    for uid in uids:
        nids = [x for x in psql(f"select id from drv_node where owner_id={uid}").split() if x]
        for t in ("drv_download_log", "drv_star", "drv_password_reset", "drv_reset_attempt",
                  "drv_security_answer", "drv_audit", "drv_session"):
            psql(f"delete from {t} where user_id={uid}")
        for t in ("drv_share", "drv_remote_job", "drv_upload"):
            psql(f"delete from {t} where owner_id={uid}")
        psql(f"delete from drv_node where owner_id={uid}")
        if nids:
            psql(f"delete from drv_version where node_id in ({','.join(nids)})")
        psql(f"delete from drv_user where id={uid}")
    psql("delete from drv_register_whitelist where pattern like 'trashtest%'")
    psql("delete from drv_login_attempt where email like 'trashtest%'")
    return int(psql(f"select count(*) from drv_user where {like}") or 0)


def main():
    print("=" * 68)
    print("回收站：进入已删文件夹 + 单独恢复")
    print("=" * 68)
    try:
        _run()
    finally:
        print(f"\n清理后残留：{cleanup_all()}")
    ok = sum(1 for _, o, _ in results if o)
    print(f"\n{'=' * 68}\n通过 {ok}/{len(results)}\n{'=' * 68}")
    for n, o, d in results:
        if not o:
            print(f"  FAILED: {n}  — {d}")
    sys.exit(0 if ok == len(results) else 1)


def _run():
    email, tok, uid = make_admin("甲")
    print(f"\n测试账号 uid={uid}\n")

    # ---------- 造结构 ----------
    print("== 0. 造一棵有层次的目录树 ==")
    st, r = http("POST", "/files/mkdir", {"parentId": None, "name": "项目资料"}, tok)
    top = (r.get("data") or {}).get("id")
    check("建顶层目录", top is not None, f"HTTP {st}")

    st, r = http("POST", "/files/mkdir", {"parentId": top, "name": "设计稿"}, tok)
    sub = (r.get("data") or {}).get("id")
    check("建子目录", sub is not None, f"HTTP {st}")

    c_a = b"AAA-content-in-top-" * 30
    c_b = b"BBB-content-in-top-" * 30
    c_c = b"CCC-content-in-sub-" * 30
    id_a = upload(tok, "甲.txt", c_a, top)
    id_b = upload(tok, "乙.txt", c_b, top)
    id_c = upload(tok, "丙.txt", c_c, sub)
    check("传了 3 个文件（2 个在顶层、1 个在子目录）", all([id_a, id_b, id_c]),
          f"{id_a},{id_b},{id_c}")

    quota_before = int(psql(f"select storage_used from drv_user where id={uid}"))
    total = len(c_a) + len(c_b) + len(c_c)
    check("配额 = 三个文件之和", quota_before == total, f"{quota_before} vs {total}")

    # ---------- 删掉整个顶层目录 ----------
    print("\n== 1. 删掉顶层文件夹 ==")
    st, r = http("DELETE", f"/files/{top}", token=tok)
    check("移入回收站", st == 200 and r.get("code") == 0, f"HTTP {st}")

    st, r = http("GET", "/files/trash", token=tok)
    items = r.get("data") or []
    names = [x["name"] for x in items]
    check("回收站只列顶层 1 条", len(items) == 1 and names == ["项目资料"], f"{names}")
    st, r = http("GET", "/files/trash/summary", token=tok)
    check("摘要 1 项", (r.get("data") or {}).get("entries") == 1, f"{(r.get('data') or {}).get('entries')}")

    # ---------- 进去看 ----------
    print("\n== 2. 进入已删文件夹看子项 ==")
    st, r = http("GET", f"/files/trash/{top}/children", token=tok)
    kids = r.get("data") or []
    knames = sorted(x["name"] for x in kids)
    check("能看到里面的 3 项（2 文件 + 1 子目录）", st == 200 and knames == ["乙.txt", "甲.txt", "设计稿"],
          f"{knames}")

    st, r = http("GET", f"/files/trash/{sub}/children", token=tok)
    grand = r.get("data") or []
    check("二级子目录也能进去（丙.txt）", [x["name"] for x in grand] == ["丙.txt"],
          f"{[x['name'] for x in grand]}")

    # ---------- 单独恢复一个文件（父目录还在回收站） ----------
    print("\n== 3. 单独恢复一个文件，父目录仍在回收站 ==")
    st, r = http("POST", f"/files/trash/{id_a}/restore-one", token=tok)
    check("恢复成功", st == 200 and r.get("code") == 0, f"HTTP {st} {r.get('message')}")
    node = r.get("data") or {}
    check("状态变回 READY", node.get("status") == "READY", f"{node.get('status')}")
    check("**路径落回原位置 /项目资料/甲.txt**", node.get("path") == "/项目资料/甲.txt",
          f"{node.get('path')}")

    # 关键：父目录必须被重建出来，否则这个文件在列表里根本看不见
    pcount = psql(f"select count(*) from drv_node where path='/项目资料' and status='READY'")
    check("**父目录已被重建（否则文件无处落脚）**", pcount == "1", f"ready 父目录数={pcount}")

    st, r = http("GET", "/files", {"parentId": None}, tok)
    st, r = http("GET", "/files?parentId=", token=tok)
    root_names = [x["name"] for x in (r.get("data") or {}).get("items") or []]
    check("根目录能看到找回的「项目资料」", "项目资料" in root_names, f"{root_names}")

    root_dir_id = psql("select id from drv_node where path='/项目资料' and status='READY'")
    st, r = http("GET", f"/files?parentId={root_dir_id}", token=tok)
    inner = [x["name"] for x in (r.get("data") or {}).get("items") or []]
    check("重建的目录里只有「甲.txt」", inner == ["甲.txt"], f"{inner}")

    check("内容对得上", download_sha(tok, id_a) == hashlib.sha256(c_a).hexdigest(), "")

    # ---------- 兄弟还在回收站 ----------
    print("\n== 4. 其余兄弟仍在回收站（没有被偷偷全恢复） ==")
    st, r = http("GET", f"/files/trash/{top}/children", token=tok)
    left = sorted(x["name"] for x in (r.get("data") or []))
    check("甲.txt 已不在回收站里", "甲.txt" not in left, f"{left}")
    check("乙.txt 和 设计稿 还在回收站", left == ["乙.txt", "设计稿"], f"{left}")

    # ---------- 配额只加回那一份 ----------
    print("\n== 5. 配额只加回被恢复的那一份 ==")
    quota_now = int(psql(f"select storage_used from drv_user where id={uid}"))
    check("配额 = 甲.txt 的大小", quota_now == len(c_a), f"{quota_now} vs {len(c_a)}")

    # ---------- 恢复一个子文件夹 ----------
    print("\n== 6. 恢复子文件夹，整棵子树跟着回来 ==")
    st, r = http("POST", f"/files/trash/{sub}/restore-one", token=tok)
    check("恢复子文件夹成功", st == 200 and r.get("code") == 0, f"HTTP {st} {r.get('message')}")
    node = r.get("data") or {}
    check("子文件夹落在 /项目资料/设计稿", node.get("path") == "/项目资料/设计稿",
          f"{node.get('path')}")
    inner_c = psql(f"select status from drv_node where id={id_c}")
    check("里面的丙.txt 一起变回 READY", inner_c == "READY", f"{inner_c}")
    check("丙.txt 内容对得上", download_sha(tok, id_c) == hashlib.sha256(c_c).hexdigest(), "")

    # ---------- 边界 ----------
    print("\n== 7. 边界 ==")
    st, r = http("GET", f"/files/trash/{id_b}/children", token=tok)
    check("对普通文件调 children → 400", st == 400, f"HTTP {st}")

    st, r = http("POST", f"/files/trash/{id_a}/restore-one", token=tok)
    check("对不在回收站的条目 restore-one → 409", st == 409, f"HTTP {st}")

    st, r = http("POST", f"/files/trash/{id_b}/restore-one", token=tok)
    check("父目录已存在时也能正常恢复乙.txt", st == 200, f"HTTP {st}")
    check("乙.txt 还回原位", (r.get("data") or {}).get("path") == "/项目资料/乙.txt",
          f"{(r.get('data') or {}).get('path')}")

    # ---------- 整包恢复仍然可用 ----------
    print("\n== 8. 整包恢复（原有能力没被破坏） ==")
    st, r = http("POST", "/files/mkdir", {"parentId": None, "name": "整包测试"}, tok)
    box = (r.get("data") or {}).get("id")
    c_x = b"XXX" * 100
    id_x = upload(tok, "x.txt", c_x, box)
    http("DELETE", f"/files/{box}", token=tok)
    st, r = http("POST", f"/files/{box}/restore", token=tok)
    check("整包恢复可用", st == 200 and r.get("code") == 0, f"HTTP {st}")
    check("x.txt 一起回来", psql(f"select status from drv_node where id={id_x}") == "READY", "")


if __name__ == "__main__":
    main()
