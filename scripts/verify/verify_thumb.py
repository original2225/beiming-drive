"""缩略图端到端验证。

核心要证：
  1. 上传图片 → 缩略图**立即生成**（不是等到第一次访问才做）
  2. 缩略图是合法 JPEG，长边 ≤320，宽高比与原图一致
  3. 用 access_token 查询参数能取到（<img src> 场景，不能带 Authorization 头）
  4. 非图片文件（.txt）→ 404，不会误生成
  5. 带透明的 PNG → 输出 JPEG 后透明区是**白色**不是黑色（经典翻车点）
  6. 权限：无权访问者的 thumb 请求也 404
  7. 老数据回填：把 thumb_state 置空 + 删文件，GET thumb 能补生成
"""
import io
import json
import os
import random
import struct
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


def http(method, path, body=None, token=None, raw=False):
    h = {}
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            payload = r.read()
            if raw:
                return r.status, payload, dict(r.headers)
            return r.status, json.loads(payload or b"{}")
    except urllib.error.HTTPError as e:
        payload = e.read()
        if raw:
            return e.code, payload, dict(e.headers)
        try:
            return e.code, json.loads(payload or b"{}")
        except Exception:
            return e.code, {}


def http_url(url, tok=None):
    """直接打绝对 URL（验证 access_token 查询参数场景）。"""
    req = urllib.request.Request(url)
    if tok:
        req.add_header("Authorization", "Bearer " + tok)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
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
         f"values('{email}','email','verify_thumb temp') on conflict do nothing")


def make_png(w, h, rgba=None):
    """用最朴素的方式造 PNG（不引 PIL，保证脚本在任意环境能跑）。"""
    import zlib
    color = rgba or (90, 118, 247, 255)
    raw = b""
    for y in range(h):
        raw += b"\x00"  # filter type 0
        for x in range(w):
            raw += bytes(color)
    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xffffffff)
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0)  # 8bit RGBA
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr)
            + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b""))


def jpeg_size(data):
    """从 JPEG 字节里读出宽高（不依赖 PIL）。"""
    i = 2
    while i < len(data) - 9:
        if data[i] != 0xFF:
            i += 1
            continue
        marker = data[i + 1]
        if marker in (0xC0, 0xC1, 0xC2, 0xC3):
            h, w = struct.unpack(">HH", data[i + 5:i + 9])
            return w, h
        seg_len = struct.unpack(">H", data[i + 2:i + 4])[0]
        i += 2 + seg_len
    return None, None


def cleanup_all():
    uids = psql("select id from drv_user where email like 'thtest%' or email like 'thother%'").split()
    for uid in uids:
        for t in ("drv_download_log", "drv_star", "drv_password_reset", "drv_reset_attempt",
                  "drv_security_answer", "drv_audit", "drv_session"):
            psql(f"delete from {t} where user_id={uid}")
        for t in ("drv_share", "drv_remote_job", "drv_upload"):
            psql(f"delete from {t} where owner_id={uid}")
        psql(f"delete from drv_node where owner_id={uid}")
        psql(f"delete from drv_user where id={uid}")
    psql("delete from drv_register_whitelist where pattern like 'thtest%' or pattern like 'thother%'")


def main():
    try:
        return _run()
    finally:
        cleanup_all()


def _run():
    print("\n== 准备账号 ==")
    email = f"thtest{random.randint(10**6, 10**7)}@local"
    allow_signup(email)
    st, r = http("POST", "/auth/register", {"email": email, "nickname": "缩略图测试",
                                            "password": "TestPass123!"})
    assert st == 200 and r["code"] == 0, r
    tok = r["data"]["token"]
    uid = psql(f"select id from drv_user where email='{email}'")
    print(f"  uid={uid}")

    def upload(name, content, ctype="image/png"):
        bd = "----th" + str(random.randint(10**6, 10**7))
        body = (f"--{bd}\r\nContent-Disposition: form-data; name=\"file\"; "
                f"filename=\"{name}\"\r\nContent-Type: {ctype}\r\n\r\n").encode() \
            + content + f"\r\n--{bd}--\r\n".encode()
        req = urllib.request.Request(f"{BASE}/files/upload", data=body, method="POST",
                                     headers={"Content-Type": f"multipart/form-data; boundary={bd}",
                                              "Authorization": "Bearer " + tok})
        with urllib.request.urlopen(req, timeout=40) as r:
            return json.loads(r.read())["data"]

    print("\n== 1. 上传 PNG → 立即生成缩略图 ==")
    png = make_png(800, 400, (90, 118, 247, 255))
    node = upload("宽图.png", png)
    nid = node["id"]
    sha = psql(f"select sha256 from drv_node where id={nid}")
    state = psql(f"select thumb_state from drv_node where id={nid}")
    check("上传后 thumb_state = ok（预生成生效）", state == "ok", f"state={state}")
    exists = psql(f"select count(*) from drv_node where id={nid} and sha256='{sha}'")
    check("节点已落库", exists == "1")

    print("\n== 2. 缩略图内容校验 ==")
    st, body, hdrs = http_url(f"{BASE}/files/{nid}/thumb?access_token={tok}")
    check("GET thumb 200", st == 200, f"HTTP {st}")
    check("Content-Type 是 image/jpeg", "jpeg" in hdrs.get("Content-Type", "").lower(),
          f"ct={hdrs.get('Content-Type')}")
    check("是合法 JPEG（FFD8 开头）", len(body) > 4 and body[0] == 0xFF and body[1] == 0xD8,
          f"head={body[:4].hex()}")
    w, h = jpeg_size(body)
    check("长边 ≤ 320", w is not None and max(w, h) <= 320, f"{w}x{h}")
    check("比例保持（800x400 → 2:1）", w is not None and abs(w / h - 2.0) < 0.05, f"{w}x{h}")
    print(f"    缩略图 {w}x{h}，{len(body)} 字节（原图 {len(png)} 字节）")

    print("\n== 3. access_token 查询参数（<img src> 场景）==")
    st2, body2, _ = http_url(f"{BASE}/files/{nid}/thumb?access_token={tok}")
    check("仅靠 query token 可取（不带 Authorization 头）", st2 == 200 and body2 == body,
          f"HTTP {st2}")
    st3, _, _ = http_url(f"{BASE}/files/{nid}/thumb")
    check("既无头也无 query token → 401", st3 == 401, f"HTTP {st3}")

    print("\n== 4. 非图片不生成 ==")
    txt = upload("说明.txt", b"just text", "text/plain")
    st, _, _ = http_url(f"{BASE}/files/{txt['id']}/thumb?access_token={tok}")
    check("txt 的 thumb 返回 404", st == 404, f"HTTP {st}")
    tstate = psql(f"select thumb_state from drv_node where id={txt['id']}")
    check("txt 被标成 skip（不会每轮重试）", tstate == "skip", f"state={tstate}")

    print("\n== 5. 透明 PNG → 白底不是黑底 ==")
    # 全透明图：RGBA=(0,0,0,0)，直接转 JPEG 会变纯黑
    clear = make_png(200, 200, (0, 0, 0, 0))
    tnode = upload("透明.png", clear)
    st, tbody, _ = http_url(f"{BASE}/files/{tnode['id']}/thumb?access_token={tok}")
    check("透明图 thumb 200", st == 200, f"HTTP {st}")
    if st == 200:
        # 用 ImageIO 之外的简单办法：把 jpg 拷进容器用 java 读中心像素太绕，
        # 这里直接检查缩略图不是「整张近黑」。取文件大小粗判 + 用容器里的 java 精确判。
        px = pixel_probe(tbody, tnode["id"])
        check("透明区域渲染成白色（不是黑块）", px is not None and min(px) > 200,
              f"中心像素 RGB={px}")

    print("\n== 6. 权限：无权者拿不到 thumb ==")
    emailB = f"thother{random.randint(10**6, 10**7)}@local"
    allow_signup(emailB)
    st, rb = http("POST", "/auth/register", {"email": emailB, "nickname": "路人",
                                             "password": "TestPass123!"})
    tokB = rb["data"]["token"]

    # 提权（文件夹只有管理员能建），重新登录拿带新角色的 token
    psql(f"update drv_user set role='ADMIN' where id={uid}")
    st, rlogin = http("POST", "/auth/login", {"email": email, "password": "TestPass123!"})
    tok = rlogin["data"]["token"]

    mk = http("POST", "/files/mkdir", {"parentId": None, "name": "私有图区"}, tok)
    did = mk[1]["data"]["id"]
    bd = "----th" + str(random.randint(10**6, 10**7))
    body = (f"--{bd}\r\nContent-Disposition: form-data; name=\"file\"; "
            f"filename=\"秘密.png\"\r\nContent-Type: image/png\r\n\r\n").encode() \
        + make_png(300, 300) + f"\r\n--{bd}--\r\n".encode()
    req = urllib.request.Request(f"{BASE}/files/upload?parentId={did}", data=body, method="POST",
                                 headers={"Content-Type": f"multipart/form-data; boundary={bd}",
                                          "Authorization": "Bearer " + tok})
    with urllib.request.urlopen(req, timeout=40) as rr:
        pnode = json.loads(rr.read())["data"]

    # 关门：B 没有浏览权
    http("PUT", f"/admin/nodes/{did}/acl",
         {"everyone": {"browse": False, "preview": False, "download": False, "upload": False}}, tok)
    st, _, _ = http_url(f"{BASE}/files/{pnode['id']}/thumb?access_token={tokB}")
    check("无权限者的 thumb 请求 → 404", st in (403, 404), f"HTTP {st}")
    st, _, _ = http_url(f"{BASE}/files/{pnode['id']}/thumb?access_token={tok}")
    check("有权限者仍可取", st == 200, f"HTTP {st}")

    print("\n== 7. 老数据回填（GET 时补生成）==")
    # 删掉缩略图文件 + 把状态置空，模拟历史数据
    psql(f"update drv_node set thumb_state=null where id={nid}")
    subprocess.run(["docker", "exec", "drive-app", "sh", "-c",
                    f"rm -f /data/thumbs/{sha[:2]}/{sha[2:4]}/{sha}.jpg"],
                   cwd=STORE, capture_output=True)
    before = subprocess.run(["docker", "exec", "drive-app", "sh", "-c",
                             f"test -f /data/thumbs/{sha[:2]}/{sha[2:4]}/{sha}.jpg && echo y || echo n"],
                            cwd=STORE, capture_output=True, text=True).stdout.strip()
    check("已删掉缩略图文件（模拟老数据）", before == "n", f"exists={before}")
    st, _, _ = http_url(f"{BASE}/files/{nid}/thumb?access_token={tok}")
    after = subprocess.run(["docker", "exec", "drive-app", "sh", "-c",
                            f"test -f /data/thumbs/{sha[:2]}/{sha[2:4]}/{sha}.jpg && echo y || echo n"],
                           cwd=STORE, capture_output=True, text=True).stdout.strip()
    check("GET 时自动补生成", st == 200 and after == "y", f"HTTP {st} exists={after}")
    rebuilt = psql(f"select thumb_state from drv_node where id={nid}")
    check("补生成后状态回 ok", rebuilt == "ok", f"state={rebuilt}")

    ok = sum(1 for _, o, _ in results if o)
    print(f"\n===== {ok}/{len(results)} 通过 =====")
    return 0 if ok == len(results) else 1


def pixel_probe(jpeg_bytes, node_id):
    """把缩略图拷进容器，用 java 读中心像素。避免为了一个像素引 PIL。"""
    import tempfile
    tmp = os.path.join(os.environ.get("TEMP", "/tmp"), f"px{node_id}.jpg")
    with open(tmp, "wb") as f:
        f.write(jpeg_bytes)
    subprocess.run(["docker", "cp", tmp, "drive-app:/tmp/px.jpg"], capture_output=True)
    src = """
import javax.imageio.ImageIO; import java.io.File; import java.awt.image.BufferedImage;
public class Px { public static void main(String[] a) throws Exception {
  BufferedImage i = ImageIO.read(new File("/tmp/px.jpg"));
  int p = i.getRGB(i.getWidth()/2, i.getHeight()/2);
  System.out.println(((p>>16)&255)+","+((p>>8)&255)+","+(p&255));
}}
"""
    d = os.environ.get("TEMP", "/tmp")
    jp = os.path.join(d, "Px.java")
    with open(jp, "w") as f:
        f.write(src)
    subprocess.run(["javac", "-d", d, jp], capture_output=True)
    subprocess.run(["docker", "cp", os.path.join(d, "Px.class"), "drive-app:/tmp/Px.class"],
                   capture_output=True)
    p = subprocess.run(["docker", "exec", "drive-app", "sh", "-c",
                        "cd /tmp && java -Djava.awt.headless=true Px"],
                       capture_output=True, text=True)
    out = (p.stdout or "").strip()
    try:
        return tuple(int(x) for x in out.split(","))
    except Exception:
        return None


if __name__ == "__main__":
    sys.exit(main())