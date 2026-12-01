#!/usr/bin/env python3
"""把旧网盘（cloudreve 分享）的目录树镜像到新云盘。

跟 `import_cloudreve_dirs.py` 的区别：那个只建第一层 30 个整合包；
这个会**爬到三层**，并在新库里按同样结构建目录。文件不搬（25.4 GB，走上传另说）。

旧网盘的关键发现（2026-12-01 实测）：
  * 列目录用 **GET** `/api/v4/file?uri=<cloudreve://QktY@share/...>`，**匿名可读**，直接 curl 就行。
  * `/api/v4/share/list` 反而要登录（401 Login required），别走那条。
  * `type` 1=目录、0=文件；`size` 是字节数。

新库这边走 `POST /api/v1/files/mkdir`，鉴权要 admin JWT，
而且**必须**先在 `drv_session` 插一行同 token_id 的记录，否则 sessionAlive() 判死。

用法：
    python scripts/mirror_cloudreve_tree.py --token <JWT> [--root 69] [--depth 3]
"""
import argparse
import collections
import json
import urllib.error
import urllib.parse
import urllib.request

OLD = "http://192.168.1.5:5212/api/v4/file?uri="
NEW = "http://127.0.0.1:8140/api/v1/files"
SHARE = "cloudreve://QktY@share"


def old_ls(uri):
    req = urllib.request.Request(OLD + urllib.parse.quote(uri, safe=":/@"))
    with urllib.request.urlopen(req, timeout=30) as r:
        return (json.loads(r.read().decode()).get("data") or {}).get("files") or []


def new_post(token, path, payload):
    req = urllib.request.Request(
        NEW + path, data=json.dumps(payload).encode(),
        headers={"Content-Type": "application/json", "Authorization": "Bearer " + token},
        method="POST")
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            body = json.loads(r.read().decode())
            return (body.get("data") or {}).get("id")
    except urllib.error.HTTPError:
        return None


def new_ls(token, parent):
    req = urllib.request.Request(NEW + "?parentId=%d" % parent,
                                headers={"Authorization": "Bearer " + token})
    with urllib.request.urlopen(req, timeout=20) as r:
        return json.loads(r.read().decode())["data"]["items"]


def crawl(depth):
    """BFS 旧网盘。返回 {uri: [条目...]}。"""
    tree, q = {}, collections.deque([(SHARE, 0)])
    while q:
        uri, d = q.popleft()
        if d > depth:
            continue
        try:
            items = old_ls(uri)
        except Exception as e:                                   # noqa: BLE001
            tree[uri] = {"error": str(e)[:80]}
            continue
        tree[uri] = [{"n": i["name"], "t": i["type"], "s": i.get("size", 0), "p": i.get("path")} for i in items]
        for i in items:
            if i["type"] == 1 and i.get("path"):
                q.append((i["path"], d + 1))
    return tree


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--token", required=True)
    ap.add_argument("--root", type=int, default=69, help="新库根节点 id")
    ap.add_argument("--depth", type=int, default=3)
    ap.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()

    tree = crawl(a.depth)
    print(f"旧网盘爬到 {len(tree)} 个目录")

    # 先把第一层的父目录建出来
    top = new_post(a.token, "/mkdir", {"parentId": a.root, "name": "服务器相关"})
    if not top:
        # 已经建过就查一遍
        top = next((it["id"] for it in new_ls(a.token, a.root) if it["name"] == "服务器相关"), None)
    if not top:
        raise SystemExit("找不到/建不出 服务器相关")
    ids: dict[tuple, int] = {(): top}

    made = 0
    for uri in sorted(tree, key=lambda u: len(u.split("/"))):
        if uri == SHARE:
            continue
        segs = [urllib.parse.unquote(s) for s in uri.split(SHARE + "/", 1)[-1].split("/")]
        parent_key = tuple(segs[:-1])
        pid = ids.get(parent_key)
        if pid is None:
            continue
        name = segs[-1]
        if a.dry_run:
            made += 1
            continue
        kids = {it["name"]: it["id"] for it in new_ls(a.token, pid)}
        nid = kids.get(name) or new_post(a.token, "/mkdir", {"parentId": pid, "name": name})
        if nid:
            ids[tuple(segs)] = nid
            made += 1
    print(f"新库目录对齐 {made} 个（dry-run={a.dry_run}）")


if __name__ == "__main__":
    main()
