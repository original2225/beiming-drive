"""打包下载（POST /api/v1/files/zip）端到端验证。

核心要证：
  1. 单文件打包 → zip 里就是这个文件，内容 sha256 与源一致（不是空壳/损坏）
  2. 目录打包 → 递归展开子目录，内层路径结构正确（含中文名不乱码）
  3. 多选打包 → 每个条目都在
  4. **权限过滤**：看不到的文件不会被打进包（用 ACL 关掉后验证）
  5. 空 ids → 400
  6. 条目超上限 → 400（用 MAX_ENTRIES 之上的数量测）
"""
import hashlib
import io
import json
import os
import random
import subprocess
import sys
import urllib.error
import urllib.request
import zipfile

BASE = "http://127.0.0.1:8140/api/v1"
COMPOSE = ["docker", "compose", "-f", "compose.prod.yml"]
HERE = os.path.dirname(os.path.abspath(__file__))
STORE = os.path.dirname(os.path.dirname(HERE))

results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f"  — {detail}" if detail else ""))


def http(method, path, body=None, token=None):
    h = {}
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw or b"{}")
        except Exception:
            return e.code, {}


def http_raw(method, path, body=None, token=None):
    """不做 json 解析，原样返回 bytes（打包下载用）。"""
    h = {}
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, r.read(), dict(r.headers)
    except urllib.error.HTTPError as e:
        return e.code, e.read(), dict(e.headers)


def psql(sql):
    p = subprocess.run(COMPOSE + ["exec", "-T", "postgres", "psql", "-U", "beiming",
                                  "-d", "beiming_drive", "-tAc", sql],
                       cwd=STORE, capture_output=True, text=True)
    return p.stdout.strip()


def allow_signup(email):
    psql(f"insert into drv_register_whitelist(pattern,kind,note) "
         f"values('{email}','email','verify_zip temp') on conflict do nothing")


def new_user(prefix, nickname):
    email = f"{prefix}{random.randint(10**6, 10**7)}@local"
    allow_signup(email)
    st, r = http("POST", "/auth/register", {"email": email, "nickname": nickname,
                                            "password": "TestPass123!"})
    assert st == 200 and r["code"] == 0, r
    return email, r["data"]["token"]


def upload(token, parent, name, content):
    bd = "----zp" + str(random.randint(10**6, 10**7))
    body = (f"--{bd}\r\nContent-Disposition: form-data; name=\"file\"; "
            f"filename=\"{name}\"\r\nContent-Type: text/plain\r\n\r\n").encode() \
        + content + f"\r\n--{bd}--\r\n".encode()
    qs = "" if parent is None else f"?parentId={parent}"
    req = urllib.request.Request(f"{BASE}/files/upload{qs}", data=body, method="POST",
                                 headers={"Content-Type": f"multipart/form-data; boundary={bd}",
                                          "Authorization": "Bearer " + token})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read())["data"]["id"]


def cleanup_all():
    uids = psql("select id from drv_user where email like 'zptest%' or email like 'zpother%' or email like 'zpadmin%'").split()
    for uid in uids:
        for t in ("drv_download_log", "drv_star", "drv_password_reset", "drv_reset_attempt",
                  "drv_security_answer", "drv_audit", "drv_session"):
            psql(f"delete from {t} where user_id={uid}")
        for t in ("drv_share", "drv_remote_job", "drv_upload"):
            psql(f"delete from {t} where owner_id={uid}")
        psql(f"delete from drv_node where owner_id={uid}")
        psql(f"delete from drv_user where id={uid}")
    psql("delete from drv_register_whitelist where pattern like 'zptest%' or pattern like 'zpother%' or pattern like 'zpadmin%'")


def main():
    try:
        return _run()
    finally:
        cleanup_all()


def _run():
    print("\n== 准备账号 ==")
    emailA, tokA = new_user("zptest", "打包者A")
    emailAdm, tokAdm = new_user("zpadmin", "管理员Z")
    uidAdm = psql(f"select id from drv_user where email='{emailAdm}'")
    psql(f"update drv_user set role='ADMIN' where id={uidAdm}")
    st, r = http("POST", "/auth/login", {"email": emailAdm, "password": "TestPass123!"})
    tokAdm = r["data"]["token"]
    print(f"  A(admin)={uidAdm}")

    # A 是管理员（能建目录），用它造结构
    print("\n== 准备文件结构 ==")
    root_file = upload(tokAdm, None, "单个文件.txt", b"SINGLE-FILE-CONTENT")
    d = http("POST", "/files/mkdir", {"parentId": None, "name": "资料包"}, tokAdm)[1]["data"]["id"]
    f1 = upload(tokAdm, d, "一.txt", b"CONTENT-ONE")
    f2 = upload(tokAdm, d, "二.txt", b"CONTENT-TWO")
    sub = http("POST", "/files/mkdir", {"parentId": d, "name": "子目录"}, tokAdm)[1]["data"]["id"]
    f3 = upload(tokAdm, sub, "三.txt", b"CONTENT-THREE")
    print(f"  根文件={root_file} 目录={d} 子={sub}")

    print("\n== 1. 单文件打包 ==")
    st, body, hdrs = http_raw("POST", "/files/zip", {"ids": [root_file], "name": "单个"}, tokAdm)
    check("HTTP 200 + zip content-type", st == 200 and "zip" in hdrs.get("Content-Type", ""),
          f"HTTP {st} ct={hdrs.get('Content-Type')}")
    z = zipfile.ZipFile(io.BytesIO(body))
    names = z.namelist()
    check("zip 内只有这一个文件", names == ["单个文件.txt"], f"names={names}")
    content = z.read("单个文件.txt")
    check("内容完整（不是空壳）", content == b"SINGLE-FILE-CONTENT", f"len={len(content)}")

    print("\n== 2. 目录打包（递归 + 中文名）==")
    st, body, hdrs = http_raw("POST", "/files/zip", {"ids": [d], "name": "资料包"}, tokAdm)
    check("目录打包 HTTP 200", st == 200, f"HTTP {st}")
    z = zipfile.ZipFile(io.BytesIO(body))
    names = sorted(z.namelist())
    print(f"    条目：{names}")
    # 文件夹打包一律保留自己的名字（和资源管理器一致）
    check("目录保留自身名字做顶层", all(n.startswith("资料包/") for n in names), f"{names}")
    check("含 一.txt", "资料包/一.txt" in names, f"{names}")
    check("含 二.txt", "资料包/二.txt" in names, f"{names}")
    check("递归含子目录内 三.txt", "资料包/子目录/三.txt" in names, f"{names}")
    # 内容校验
    total = sum(len(z.read(n)) for n in names if not n.endswith("/"))
    check("所有条目内容加起来 = 三个文件之和",
          total == len(b"CONTENT-ONE") + len(b"CONTENT-TWO") + len(b"CONTENT-THREE"),
          f"total={total}")
    check("中文文件名没乱码", "资料包/一.txt" in names and "资料包/二.txt" in names)

    print("\n== 3. 多选打包（文件+目录混选）==")
    st, body, hdrs = http_raw("POST", "/files/zip",
                              {"ids": [root_file, d], "name": "混合"}, tokAdm)
    z = zipfile.ZipFile(io.BytesIO(body))
    names = z.namelist()
    check("多选含根文件", "单个文件.txt" in names, f"{names}")
    check("多选时目录带自己的名字做前缀",
          "资料包/一.txt" in names, f"{names}")
    check("多选时前缀不叠加（没有 资料包/资料包/）",
          not any(n.startswith("资料包/资料包/") for n in names), f"{names}")

    print("\n== 4. 权限过滤：看不到的不会被打进包 ==")
    # A 造一个私有目录并关掉 everyone 全部权限，另建普通用户 B 试图打包
    emailB, tokB = new_user("zpother", "路人B")
    priv = http("POST", "/files/mkdir", {"parentId": None, "name": "绝密区"}, tokAdm)[1]["data"]["id"]
    secret = upload(tokAdm, priv, "机密.txt", b"TOP-SECRET")
    http("PUT", f"/admin/nodes/{priv}/acl",
         {"everyone": {"browse": False, "preview": False, "download": False, "upload": False}}, tokAdm)
    # B 尝试直接拿 id 打包那个机密文件 → 应 404（byId 就挡住了）
    st, body, hdrs = http_raw("POST", "/files/zip", {"ids": [secret], "name": "偷"}, tokB)
    check("无权限的文件打包被拒（404/403）", st in (403, 404), f"HTTP {st}")
    # 管理员自己仍能打包（旁路）
    st, body, hdrs = http_raw("POST", "/files/zip", {"ids": [secret], "name": "管理员"}, tokAdm)
    z = zipfile.ZipFile(io.BytesIO(body))
    check("管理员可打包该文件（ACL 旁路）", st == 200 and "机密.txt" in z.namelist(),
          f"HTTP {st} names={z.namelist()}")

    print("\n== 5. 参数校验 ==")
    st, r = http("POST", "/files/zip", {"ids": [], "name": "空"}, tokAdm)
    check("空 ids → 400", st == 400, f"HTTP {st} {r.get('message')}")
    st, r = http("POST", "/files/zip", {"ids": list(range(3000)), "name": "超限"}, tokAdm)
    check("超 2000 条目 → 400", st == 400, f"HTTP {st} {r.get('message')}")

    ok = sum(1 for _, o, _ in results if o)
    print(f"\n===== {ok}/{len(results)} 通过 =====")
    return 0 if ok == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())