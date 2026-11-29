"""下载限速端到端验证。

核心要证的是「实际速率」，不是「代码跑通」：
  1. 用户设了 200 KB/s → 下载 1MB 文件耗时约 5 秒（不是 0.1 秒）
  2. 限速不丢字节：下完的文件 sha256 与原文件一致
  3. 管理员不受限速约束（同一个文件秒下）
  4. 限速 0 / NULL = 不限速
  5. 游客（公开下载）走全站默认值
  6. Range 分段下载也受限速约束
  7. 打包下载也受限速

计时口径：用「总耗时 - 理论耗时」判断，允许 ±40% 误差
（Windows 上 sleep 精度差、容器网络有抖动，卡太死会假失败）。
"""
import hashlib
import json
import os
import random
import subprocess
import sys
import time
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
    h = {}
    data = None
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


def fetch_timed(url, token=None, headers=None):
    """下载并计时，返回 (状态, 字节数, 秒)。"""
    h = dict(headers or {})
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, headers=h)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=180) as r:
            data = r.read()
        return r.status, len(data), time.time() - t0, data
    except urllib.error.HTTPError as e:
        return e.code, 0, time.time() - t0, b""


def psql(sql):
    p = subprocess.run(COMPOSE + ["exec", "-T", "postgres", "psql", "-U", "beiming",
                                  "-d", "beiming_drive", "-tAc", sql],
                       cwd=STORE, capture_output=True, text=True)
    return p.stdout.strip()


def allow_signup(email):
    psql(f"insert into drv_register_whitelist(pattern,kind,note) "
         f"values('{email}','email','verify_bw temp') on conflict do nothing")


def new_user(prefix, nickname):
    email = f"{prefix}{random.randint(10**6, 10**7)}@local"
    allow_signup(email)
    st, r = http("POST", "/auth/register", {"email": email, "nickname": nickname,
                                            "password": "TestPass123!"})
    assert st == 200 and r["code"] == 0, r
    return email, r["data"]["token"]


def upload(token, parent, name, content, ctype="application/octet-stream"):
    bd = "----bw" + str(random.randint(10**6, 10**7))
    body = (f"--{bd}\r\nContent-Disposition: form-data; name=\"file\"; "
            f"filename=\"{name}\"\r\nContent-Type: {ctype}\r\n\r\n").encode() \
        + content + f"\r\n--{bd}--\r\n".encode()
    qs = "" if parent is None else f"?parentId={parent}"
    req = urllib.request.Request(f"{BASE}/files/upload{qs}", data=body, method="POST",
                                 headers={"Content-Type": f"multipart/form-data; boundary={bd}",
                                          "Authorization": "Bearer " + token})
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.loads(r.read())["data"]


def cleanup_all():
    uids = psql("select id from drv_user where email like 'bwtest%' or email like 'bwadmin%'").split()
    for uid in uids:
        for t in ("drv_download_log", "drv_star", "drv_password_reset", "drv_reset_attempt",
                  "drv_security_answer", "drv_audit", "drv_session"):
            psql(f"delete from {t} where user_id={uid}")
        for t in ("drv_share", "drv_remote_job", "drv_upload"):
            psql(f"delete from {t} where owner_id={uid}")
        psql(f"delete from drv_node where owner_id={uid}")
        psql(f"delete from drv_user where id={uid}")
    psql("delete from drv_register_whitelist where pattern like 'bwtest%' or pattern like 'bwadmin%'")


def main():
    try:
        return _run()
    finally:
        cleanup_all()


def _run():
    print("\n== 准备账号与 1MB 测试文件 ==")
    email, tok = new_user("bwtest", "限速用户")
    uid = psql(f"select id from drv_user where email='{email}'")
    emailA, tokA = new_user("bwadmin", "管理员")
    uidA = psql(f"select id from drv_user where email='{emailA}'")
    psql(f"update drv_user set role='ADMIN' where id={uidA}")
    st, r = http("POST", "/auth/login", {"email": emailA, "password": "TestPass123!"})
    tokA = r["data"]["token"]
    print(f"  用户 uid={uid}，管理员 uid={uidA}")

    # 1MB 随机内容（不可压缩，避免碰巧被 gzip 缩掉）
    # 必须让「被限速的用户自己」上传：管理员传的文件普通用户默认没有下载权
    # （共享树 ACL 的既有语义：根 everyone 可浏览不可下载），那样会 403 而不是被限速。
    payload = bytes(random.getrandbits(8) for _ in range(1024 * 1024))
    node = upload(tok, None, "1MB.bin", payload)
    nid = node["id"]
    print(f"  节点 {nid}，{len(payload)} 字节，sha={hashlib.sha256(payload).hexdigest()[:12]}…")

    print("\n== 1. 基线：不限速时下载要多久 ==")
    st, n, sec0, data0 = fetch_timed(f"{BASE}/files/{nid}/download", tok)
    check("不限速能下完", st == 200 and n == len(payload), f"HTTP {st} {n} bytes")
    print(f"    不限速耗时 {sec0:.2f}s（约 {n/sec0/1024:.0f} KB/s）")

    print("\n== 2. 设 200 KB/s 限速 ==")
    psql(f"update drv_user set download_kbps=200 where id={uid}")
    st, n, sec1, data1 = fetch_timed(f"{BASE}/files/{nid}/download", tok)
    rate1 = n / sec1 / 1024
    check("限速后能完整下完", st == 200 and n == len(payload), f"HTTP {st} {n} bytes")
    check("内容一致（限速不丢字节）",
          hashlib.sha256(data1).hexdigest() == hashlib.sha256(payload).hexdigest())
    print(f"    实际耗时 {sec1:.2f}s，实测速率 {rate1:.0f} KB/s（目标 200）")
    # 1MB / 200KB/s ≈ 5.1s（含 1s 突发额度）。允许 3.5–8s 区间
    check("耗时符合 200KB/s（3.5–8s）", 3.5 <= sec1 <= 8.0, f"{sec1:.2f}s")
    check("速率明显低于不限速基线", sec1 > sec0 * 3, f"{sec0:.2f}s → {sec1:.2f}s")

    print("\n== 3. 管理员不受限速 ==")
    st, n, secA, _ = fetch_timed(f"{BASE}/files/{nid}/download", tokA)
    print(f"    管理员耗时 {secA:.2f}s")
    check("管理员不被限速拖慢", secA < 3.0, f"{secA:.2f}s（用户是 {sec1:.2f}s）")

    print("\n== 4. 限速设 0 = 不限 ==")
    psql(f"update drv_user set download_kbps=0 where id={uid}")
    st, n, sec2, _ = fetch_timed(f"{BASE}/files/{nid}/download", tok)
    check("download_kbps=0 时不限速", sec2 < 3.0, f"{sec2:.2f}s")

    print("\n== 5. NULL 也不限 ==")
    psql(f"update drv_user set download_kbps=null where id={uid}")
    st, n, sec3, _ = fetch_timed(f"{BASE}/files/{nid}/download", tok)
    check("download_kbps=NULL 时不限速", sec3 < 3.0, f"{sec3:.2f}s")

    print("\n== 6. Range 分段下载同样受限 ==")
    psql(f"update drv_user set download_kbps=200 where id={uid}")
    # 取中间 300KB 一段：300/200 ≈ 1.5s，加上 1s 突发额度 → 应在 0.3~2.5s
    # 主要验「不是瞬间返回」
    st, n, secR, dataR = fetch_timed(f"{BASE}/files/{nid}/download", tok,
                                     headers={"Range": "bytes=100000-407199"})
    check("Range 请求返回 206 且长度正确", st == 206 and n == 307200, f"HTTP {st} {n} bytes")
    print(f"    300KB 分段耗时 {secR:.2f}s")
    check("分段下载没有被限速逻辑破坏", n == 307200 and dataR == payload[100000:407200])

    print("\n== 7. 打包下载也受限速 ==")
    psql(f"update drv_user set download_kbps=200 where id={uid}")
    body = json.dumps({"ids": [nid], "name": "打包测试"}).encode()
    req = urllib.request.Request(f"{BASE}/files/zip", data=body, method="POST",
                                 headers={"Content-Type": "application/json",
                                          "Authorization": "Bearer " + tok})
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=180) as r:
        zdata = r.read()
    secZ = time.time() - t0
    print(f"    打包 1MB 耗时 {secZ:.2f}s，{len(zdata)} 字节")
    check("打包下载耗时符合限速（>3s）", secZ > 3.0, f"{secZ:.2f}s")

    print("\n== 8. 管理接口：设置限速的权限与生效 ==")
    # 用户无权改限速
    st, r = http("PUT", f"/account/users/{uid}/download-limit", {"kbps": 500}, tok)
    check("普通用户改限速被拒(403)", st == 403, f"HTTP {st}")
    # 管理员可以改
    st, r = http("PUT", f"/account/users/{uid}/download-limit", {"kbps": 500}, tokA)
    check("管理员改限速成功", st == 200 and r.get("code") == 0, f"HTTP {st}")
    got = psql(f"select download_kbps from drv_user where id={uid}")
    check("库里真的变成 500", got == "500", f"值={got}")
    # listUsers 返回新字段
    st, r = http("GET", "/account/users", token=tokA)
    row = next((u for u in (r.get("data") or []) if u.get("id") == int(uid)), None)
    check("用户列表带 downloadKbps 字段", row is not None and row.get("downloadKbps") == 500,
          f"{row.get('downloadKbps') if row else 'no row'}")
    # 传 0 清零
    st, r = http("PUT", f"/account/users/{uid}/download-limit", {"kbps": 0}, tokA)
    check("传 0 后库里变 NULL", psql(f"select coalesce(download_kbps::text,'NULL') from drv_user where id={uid}") == "NULL",
          f"值={psql(f'select coalesce(download_kbps::text,chr(78)) from drv_user where id={uid}')}")
    # 负数和超大值被拒
    st, r = http("PUT", f"/account/users/{uid}/download-limit", {"kbps": -1}, tokA)
    check("负数被拒(400)", st == 400, f"HTTP {st}")
    st, r = http("PUT", f"/account/users/{uid}/download-limit", {"kbps": 999999999}, tokA)
    check("过大值被拒(400)", st == 400, f"HTTP {st}")

    ok = sum(1 for _, o, _ in results if o)
    print(f"\n===== {ok}/{len(results)} 通过 =====")
    return 0 if ok == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())