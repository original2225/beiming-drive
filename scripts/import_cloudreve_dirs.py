#!/usr/bin/env python3
"""把旧网盘（cloudreve）的目录结构在新云盘里建出来。

2026-12-01 花蝉要求「分类页要像真的，就得有内容」。真实内容在
http://192.168.1.5:5212 的分享根下，共 30 个整合包目录。这份脚本只建**目录**，
不搬文件（文件走上传接口，之后另写）。

为什么要走 API 而不是直接往 drv_node 灌 SQL：
本轮实测直接 INSERT 的节点在界面上**看不见**（根目录能见到这一层，点进去列表空），
补 everyone 浏览 ACL 也没用；换成 POST /api/v1/files/mkdir  afterward 立刻正常。
目录的 owner/ACL 由后端自己写全，别自己拼。

鉴权：脚本要一个 admin 的 JWT。
  A) 从浏览器 localStorage 的 `token` 取（注意：不是 `drive_token`，那个是旧的，会 401）；
  B) 自己用 DRIVE_JWT_SECRET 签一个，**还必须往 drv_session 插一行**同样 token_id 的记录，
     否则 AuthInterceptor.sessionAlive() 判死，一律 401。

用法：
    python scripts/import_cloudreve_dirs.py --token <JWT> [--root 69] [--parent-name 服务器相关]
"""
import argparse
import json
import urllib.error
import urllib.request

BASE = "http://127.0.0.1:8140/api/v1/files"

# cloudreve 分享根下的真实目录名，2026-12-01 实读
NAMES = [
    "脆骨症2", "方可梦", "格雷科技新视野", "共享文件夹", "海上机械师", "幻想物语",
    "机械动力", "机械动力航空学", "机械动力空岛", "建筑服相关", "生电服相关",
    "泰拉瑞亚", "亡者世界", "乌托邦探险之旅", "香草纪元", "小游戏", "新星工程",
    "勇者之章3", "愚者", "远梦之棺", "杂项", "终焉决斗", "转世之旅", "子弹呼啸",
    "自然之旅", "ATM10", "Minecraft启动器", "MyGO!!!", "下载加速指南", "加入QQ群聊",
]


def post(token, path, payload):
    req = urllib.request.Request(
        BASE + path,
        data=json.dumps(payload).encode(),
        headers={"Content-Type": "application/json", "Authorization": "Bearer " + token},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        return e.code, {"raw": e.read().decode()[:200]}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--token", required=True)
    ap.add_argument("--root", type=int, default=69, help="根节点 id（drv_node where is_root=true）")
    ap.add_argument("--parent-name", default="服务器相关")
    a = ap.parse_args()

    status, body = post(a.token, "/mkdir", {"parentId": a.root, "name": a.parent_name})
    pid = None
    if status == 200 and isinstance(body, dict):
        data = body.get("data")
        if isinstance(data, dict):
            pid = data.get("id")
    if status != 200 or not pid:
        raise SystemExit(f"建父目录失败：{status} {body}")
    print(f"父目录 {a.parent_name} id={pid}")

    ok, bad = [], []
    for n in NAMES:
        s, b = post(a.token, "/mkdir", {"parentId": pid, "name": n})
        (ok if s == 200 else bad).append(n if s == 200 else (n, s, b))
        print(("  ok  " if s == 200 else "  FAIL ") + n)

    print(f"\n完成 {len(ok)}/{len(NAMES)}")
    if bad:
        print("失败：")
        for item in bad:
            print(" ", item)


if __name__ == "__main__":
    main()
