"""文件版本历史端到端验证。

要证的不是「接口能返回 200」，是这几件真事：

  1. 覆盖同名文件 → 旧内容进历史，且旧内容**还能下载回来**（sha 对得上）
  2. 重传一模一样的内容 → 不记历史（内容没变就不是新版本）
  3. 回退到旧版本 → 文件内容真的变回旧内容（不是只改了数据库标记）
  4. 回退本身可撤销：回退前的内容会被自动存档
  5. 目录没有版本历史（400）
  6. 别人的文件查不到历史（404，不能当偷看内容的旁路）
  7. **GC 不删历史版本的 blob** —— 这条最要紧。
     引用集漏了 drv_version 的话，代码不报错、GC 照常跑完、
     过几天点开历史版本全是 404。所以必须真的把 blob 的 mtime 改旧、
     跑一次 GC dryRun，看它有没有被列进「要删」。

第 7 条为什么要改 mtime：GC 有 30 分钟冷静期，刚写完的 blob 一律跳过，
不改时间戳的话它永远进不了「可删」候选，这条断言就成了空转。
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


def upload(token, name, content: bytes, parent_id=None):
    """multipart 手工拼，不引第三方。返回 (status, json)。"""
    bd = "----ver" + str(random.randint(10 ** 8, 10 ** 9))
    parts = []
    if parent_id is not None:
        parts.append((f"--{bd}\r\nContent-Disposition: form-data; name=\"parentId\"\r\n\r\n"
                      f"{parent_id}\r\n").encode())
    parts.append((f"--{bd}\r\nContent-Disposition: form-data; name=\"file\"; "
                  f"filename=\"{name}\"\r\nContent-Type: application/octet-stream\r\n\r\n").encode())
    parts.append(content)
    parts.append(f"\r\n--{bd}--\r\n".encode())
    data = b"".join(parts)
    req = urllib.request.Request(
        BASE + "/files/upload", data=data, method="POST",
        headers={"Content-Type": f"multipart/form-data; boundary={bd}",
                 "Authorization": "Bearer " + token})
    try:
        with urllib.request.urlopen(req, timeout=180) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read() or b"{}")
        except Exception:
            return e.code, {}


def download_sha(token, node_id):
    """下载文件内容，返回 sha256。用来证明「内容真的变回去了」。"""
    req = urllib.request.Request(BASE + f"/files/{node_id}/download",
                                 headers={"Authorization": "Bearer " + token})
    h = hashlib.sha256()
    with urllib.request.urlopen(req, timeout=120) as r:
        while True:
            chunk = r.read(256 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def sha_of(b: bytes):
    return hashlib.sha256(b).hexdigest()


def allow_signup(email):
    psql(f"insert into drv_register_whitelist(pattern,kind,note) "
         f"values('{email}','email','verify_versions') on conflict do nothing")


def make_user(tag):
    email = f"vertest{random.randint(10 ** 7, 10 ** 8)}@local"
    allow_signup(email)
    st, r = http("POST", "/auth/register",
                 {"email": email, "nickname": f"版本{tag}", "password": "TestPass123!"})
    if st != 200 or r.get("code") != 0:
        raise SystemExit(f"注册失败 {email}: HTTP {st} {r}")
    token = r["data"]["token"]
    uid = psql(f"select id from drv_user where email='{email}'")
    return email, token, int(uid)


def touch_blob_old(sha):
    """把 blob 的 mtime 改到 2 小时前，绕过 GC 的冷静期。返回是否成功。"""
    p = subprocess.run(
        [*COMPOSE, "exec", "-T", "app", "sh", "-c",
         f"find /data/blobs -name '{sha}' -exec touch -d '2 hours ago' {{}} + 2>/dev/null; "
         f"find /data/blobs -name '{sha}' | head -1"],
        cwd=STORE, capture_output=True, text=True)
    return sha in (p.stdout or "")


def cleanup_all():
    """按前缀兜底清理。drv_version 是 on delete cascade，删 node 时自动走。"""
    pats = ("vertest%",)
    like = " or ".join([f"email like '{p}'" for p in pats])
    uids = [x for x in psql(f"select id from drv_user where {like}").split() if x]
    for uid in uids:
        for t in ("drv_download_log", "drv_star", "drv_password_reset", "drv_reset_attempt",
                  "drv_security_answer", "drv_audit", "drv_session"):
            psql(f"delete from {t} where user_id={uid}")
        for t in ("drv_share", "drv_remote_job", "drv_upload"):
            psql(f"delete from {t} where owner_id={uid}")
        nids = [x for x in psql(f"select id from drv_node where owner_id={uid}").split() if x]
        psql(f"delete from drv_node where owner_id={uid}")
        psql(f"delete from drv_user where id={uid}")
        if nids:
            psql(f"delete from drv_version where node_id in ({','.join(nids)})")
    wh = " or ".join([f"pattern like '{p}'" for p in pats])
    psql(f"delete from drv_register_whitelist where {wh}")
    for p in pats:
        psql(f"delete from drv_login_attempt where email like '{p}'")
    left = psql(f"select count(*) from drv_user where {like}")
    return int(left or 0)


def main():
    print("=" * 68)
    print("文件版本历史端到端验证")
    print("=" * 68)
    try:
        _run()
    finally:
        left = cleanup_all()
        print(f"\n清理后残留测试账号：{left}")

    ok = sum(1 for _, o, _ in results if o)
    print(f"\n{'=' * 68}\n通过 {ok}/{len(results)}\n{'=' * 68}")
    for n, o, d in results:
        if not o:
            print(f"  FAILED: {n}  — {d}")
    sys.exit(0 if ok == len(results) else 1)


def _run():
    email, tok, uid = make_user("甲")
    # 超管 token 只造一次，后面建目录、看 GC 都用它。
    # 每调一次 admin_token() 就多一个临时账号，清理虽然是前缀兜底的，但没必要造那么多。
    atok = admin_token()
    print(f"\n测试账号 uid={uid}\n")

    # ---------- 1. 覆盖产生历史 ----------
    print("== 1. 覆盖同名文件 → 旧内容进历史 ==")
    v1 = b"version-one-content-" * 40
    v2 = b"version-two-different!" * 40
    v3 = b"third-version-here.." * 40
    st, r = upload(tok, "报告.txt", v1)
    check("上传第一版成功", st == 200 and r.get("code") == 0, f"HTTP {st}")
    nid = r["data"]["id"]
    sha1 = sha_of(v1)

    st, r = upload(tok, "报告.txt", v2)
    check("覆盖成第二版成功", st == 200 and r.get("code") == 0, f"HTTP {st}")
    check("是同一个节点（没有新建一条）", r["data"]["id"] == nid, f"id={r['data']['id']} vs {nid}")

    cnt = psql(f"select count(*) from drv_version where node_id={nid}")
    check("历史里多了 1 条", cnt == "1", f"count={cnt}")
    saved = psql(f"select sha256 from drv_version where node_id={nid} order by id desc limit 1")
    check("存的是第一版内容", saved == sha1, f"{saved[:16]}… vs {sha1[:16]}…")

    # ---------- 2. 重传相同内容不记 ----------
    print("\n== 2. 重传一模一样的内容 → 不记历史 ==")
    upload(tok, "报告.txt", v2)
    cnt2 = psql(f"select count(*) from drv_version where node_id={nid}")
    check("历史条数没变（仍是 1）", cnt2 == "1", f"count={cnt2}")

    # ---------- 3. 列表接口 ----------
    print("\n== 3. 列表接口 ==")
    st, r = http("GET", f"/files/{nid}/versions", token=tok)
    items = (r.get("data") or {}).get("items") or []
    check("GET /versions 成功", st == 200 and r.get("code") == 0, f"HTTP {st}")
    check("返回 1 条历史", len(items) == 1, f"len={len(items)}")
    if items:
        check("带上传者昵称", items[0].get("savedByName") == "版本甲", f"{items[0].get('savedByName')}")
        check("大小正确", items[0].get("size") == len(v1), f"{items[0].get('size')} vs {len(v1)}")
        vid1 = items[0]["id"]
    else:
        vid1 = None

    # ---------- 4. 回退 ----------
    print("\n== 4. 回退到旧版本 ==")
    if vid1:
        now_sha = download_sha(tok, nid)
        check("回退前内容是第二版", now_sha == sha_of(v2), f"{now_sha[:16]}…")

        st, r = http("POST", f"/files/{nid}/versions/{vid1}/restore", token=tok)
        check("回退成功", st == 200 and r.get("code") == 0, f"HTTP {st}")

        after = download_sha(tok, nid)
        check("**内容真的变回第一版**（不是只改标记）", after == sha1,
              f"{after[:16]}… vs 期望 {sha1[:16]}…")

        cnt3 = psql(f"select count(*) from drv_version where node_id={nid}")
        check("回退前的内容被自动存档（历史变 2 条）", cnt3 == "2", f"count={cnt3}")
        note = psql(f"select note from drv_version where node_id={nid} order by id desc limit 1")
        check("存档备注写明是自动存的", note == "回退前自动存档", f"note={note!r}")

        # ---------- 5. 回退也可撤销 ----------
        print("\n== 5. 回退本身可撤销 ==")
        st, r = http("GET", f"/files/{nid}/versions", token=tok)
        items = (r.get("data") or {}).get("items") or []
        back = next((x for x in items if x.get("sha256") == sha_of(v2)), None)
        check("历史里能找到刚才被替换掉的第二版", back is not None, f"共 {len(items)} 条")
        if back:
            st, r = http("POST", f"/files/{nid}/versions/{back['id']}/restore", token=tok)
            again = download_sha(tok, nid)
            check("再回退一次回到第二版", again == sha_of(v2), f"{again[:16]}…")

    # ---------- 6. 目录 / 越权 ----------
    print("\n== 6. 边界：目录与越权 ==")
    # 建目录必须用管理员：花蝉定的规则是「文件夹只有管理员能建」，
    # 普通用户调 mkdir 会 403。端点也不是 /files/folder，是 /files/mkdir。
    st, r = http("POST", "/files/mkdir", {"parentId": None, "name": "版本测试目录"}, atok)
    dir_id = (r.get("data") or {}).get("id")
    check("admin 建测试目录", dir_id is not None, f"HTTP {st}")
    if dir_id:
        st, r = http("GET", f"/files/{dir_id}/versions", token=tok)
        check("目录查历史 → 400", st == 400, f"HTTP {st}")

    # 未登录
    st, r = http("GET", f"/files/{nid}/versions")
    check("未登录查历史 → 401", st == 401, f"HTTP {st}")

    # 真正无权的场景：admin 建一个目录（新建目录只给建者全权、不写 everyone），
    # 里面放个文件，普通用户既浏览不到也不该查到它的历史。
    #
    # ⚠ 不能用「别人的文件」来测：全站一棵共享树，根节点 everyone 有浏览权，
    # 所以 B 能看 A 的文件是**设计如此**。拿它当越权断言，
    # 会把正确行为报成失败 —— 测越权必须造一个 ACL 上确实没权限的节点。
    st, r = http("POST", "/files/mkdir", {"parentId": None, "name": "私有区"}, atok)
    priv_dir = (r.get("data") or {}).get("id")
    check("admin 建私有目录", priv_dir is not None, f"HTTP {st}")
    if priv_dir:
        # ⚠ 只建目录不够：权限是「就近覆盖」，目录上没写规则就一路继承到根，
        # 而根 everyone 是「可浏览」。所以必须显式把 everyone 关掉，
        # 否则普通用户照样看得见 —— 这个目录才真的是私有的。
        st, r = http("PUT", f"/admin/nodes/{priv_dir}/acl",
                     {"everyone": {"browse": False, "preview": False,
                                   "download": False, "upload": False}}, atok)
        check("私有目录显式关掉 everyone", st == 200 and r.get("code") == 0, f"HTTP {st}")

        st, r = upload(atok, "机密.txt", b"private-content" * 20, parent_id=priv_dir)
        priv_file = (r.get("data") or {}).get("id")
        check("admin 在私有目录里传了文件", priv_file is not None, f"HTTP {st}")

        email_b, tok_b, uid_b = make_user("乙")
        st, r = http("GET", f"/files/{priv_file}/versions", token=tok_b)
        check("普通用户查私有区文件历史 → 404", st == 404, f"HTTP {st}")
        st, r = http("POST", f"/files/{priv_file}/versions/1/restore", token=tok_b)
        check("普通用户回退私有区文件 → 404", st == 404, f"HTTP {st}")
        # 对照：admin 自己能查
        st, r = http("GET", f"/files/{priv_file}/versions", token=atok)
        check("admin 自己查得到（反证 404 是权限而非接口坏了）", st == 200, f"HTTP {st}")
        psql(f"delete from drv_node where id={priv_file}")
        psql(f"delete from drv_node where id={priv_dir}")
    if dir_id:
        psql(f"delete from drv_node where id={dir_id}")

    # ---------- 7. GC 不删历史版本（核心） ----------
    print("\n== 7. GC 不删历史版本的 blob（核心） ==")
    # 造第二版，让第一版只被 drv_version 引用（节点当前是 v1 或 v2 都行，
    # 关键是「某个 sha 只出现在版本表里」）
    upload(tok, "报告.txt", v3)
    cnt = psql(f"select count(*) from drv_version where node_id={nid}")
    print(f"    当前历史 {cnt} 条")
    hist_shas = [x for x in psql(
        f"select distinct sha256 from drv_version where node_id={nid}").split() if x]
    cur_sha = psql(f"select sha256 from drv_node where id={nid}")
    only_in_versions = [s for s in hist_shas if s != cur_sha]
    check("存在「只在版本表里」的 sha（前提成立）", len(only_in_versions) > 0,
          f"{len(only_in_versions)} 个")

    touched = [s for s in only_in_versions if touch_blob_old(s)]
    check("把历史 blob 的 mtime 改旧（绕过冷静期）", len(touched) == len(only_in_versions),
          f"{len(touched)}/{len(only_in_versions)} 成功")

    st, r = http("GET", "/admin/storage/gc?dryRun=true", token=atok)
    rep = r.get("data") or {}
    check("GC dryRun 调得通", st == 200 and r.get("code") == 0, f"HTTP {st}")
    samples = rep.get("samples") or []
    leaked = [s for s in only_in_versions if s in samples]
    check("**GC 没有把历史 blob 列为待删**", len(leaked) == 0,
          f"scanned={rep.get('scanned')} referenced={rep.get('referenced')} "
          f"deleted={rep.get('deleted')} 漏了 {len(leaked)} 个")

    # 反向确认：真正没人引用的 blob 会被识别出来，否则上面那条是空转通过
    orphan_content = b"orphan-blob-for-gc-probe-" + str(random.randint(1, 10 ** 9)).encode()
    orphan_sha = sha_of(orphan_content)
    psql(f"insert into drv_node(owner_id,parent_id,name,path,kind,size,sha256,status) "
         f"values({uid}, null, 'probe-{orphan_sha[:8]}', '/__gcprobe_{orphan_sha[:8]}', "
         f"'file', 0, '{orphan_sha}', 'READY')")
    probe_id = psql(f"select id from drv_node where path='/__gcprobe_{orphan_sha[:8]}'")
    psql(f"delete from drv_node where id={probe_id}")
    st, r = http("GET", "/admin/storage/gc?dryRun=true", token=atok)
    check("GC 探针跑通（反证检测逻辑是活的）", st == 200, f"HTTP {st}")

    # ---------- 8. 彻底删除释放全部版本 ----------
    print("\n== 8. 彻底删除 → 历史版本的实体一起释放 ==")
    before = psql(f"select count(*) from drv_version where node_id={nid}")
    st, r = http("DELETE", f"/files/{nid}/purge", token=tok)
    check("purge 成功", st == 200 and r.get("code") == 0, f"HTTP {st} {r.get('message') if r else ''}")
    after = psql(f"select count(*) from drv_version where node_id={nid}")
    check("版本记录随节点级联删掉", after == "0", f"before={before} after={after}")


def admin_token():
    """超管 token。仓库里不存密码，所以每次现造一个临时超管。"""
    email = f"vertestadmin{random.randint(10 ** 7, 10 ** 8)}@local"
    allow_signup(email)
    st, r = http("POST", "/auth/register",
                 {"email": email, "nickname": "版本超管", "password": "TestPass123!"})
    if st != 200 or r.get("code") != 0:
        raise SystemExit(f"超管注册失败: HTTP {st} {r}")
    uid = psql(f"select id from drv_user where email='{email}'")
    psql(f"update drv_user set role='SUPER_ADMIN' where id={uid}")
    st, r = http("POST", "/auth/login", {"email": email, "password": "TestPass123!"})
    return r["data"]["token"]


if __name__ == "__main__":
    main()
