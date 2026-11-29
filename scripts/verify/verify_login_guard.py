"""登录防爆破 + 审计落库 端到端验证。

验的东西：
  1. 密码错 5 次后第 6 次被锁（TOO_MANY_ATTEMPTS 41003），且**不泄露剩余次数**
  2. 锁定时长生效：把失败记录时间推到 16 分钟前 → 能重新登录
  3. **邮箱不存在也计数**（否则「没被锁」= 账号枚举器）
  4. 登录成功清掉该邮箱的失败记录（想起来了不该继续被锁）
  5. 每个失败/被锁都在 drv_audit 里留痕（action=login.fail / login.locked）
  6. 成功登录留 action=login.ok
  7. 计数落库（不随异常回滚）—— 这条是本项目最该防的坑
"""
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
    h = {}
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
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
    return p.stdout.strip()


def allow_signup(email):
    psql(f"insert into drv_register_whitelist(pattern,kind,note) "
         f"values('{email}','email','verify_login temp') on conflict do nothing")


def cleanup_all():
    uids = psql("select id from drv_user where email like 'lgtest%'").split()
    for uid in uids:
        for t in ("drv_download_log", "drv_star", "drv_password_reset", "drv_reset_attempt",
                  "drv_security_answer", "drv_audit", "drv_session"):
            psql(f"delete from {t} where user_id={uid}")
        for t in ("drv_share", "drv_remote_job", "drv_upload"):
            psql(f"delete from {t} where owner_id={uid}")
        psql(f"delete from drv_node where owner_id={uid}")
        psql(f"delete from drv_user where id={uid}")
    psql("delete from drv_register_whitelist where pattern like 'lgtest%'")
    psql("delete from drv_login_attempt where email like 'lgtest%' or email like 'lgnone%'")
    psql("delete from drv_audit where detail->>'email' like 'lgtest%' or detail->>'email' like 'lgnone%'")


def main():
    try:
        return _run()
    finally:
        cleanup_all()


def _run():
    print("\n== 准备账号 ==")
    email = f"lgtest{random.randint(10**6, 10**7)}@local"
    pw = "TestPass123!"
    allow_signup(email)
    st, r = http("POST", "/auth/register", {"email": email, "nickname": "限速测试",
                                            "password": pw})
    assert st == 200 and r["code"] == 0, r
    print(f"  {email}")

    print("\n== 1. 连续错 5 次，第 6 次被锁 ==")
    for i in range(1, 6):
        st, r = http("POST", "/auth/login", {"email": email, "password": "WrongPass!1"})
        # 前 5 次是 BAD_CREDENTIALS(41001)
        print(f"    第{i}次 → HTTP {st} code={r.get('code')}")
    st, r = http("POST", "/auth/login", {"email": email, "password": "WrongPass!1"})
    check("第 6 次被拒（41003 TOO_MANY_ATTEMPTS）", r.get("code") == 41003, f"code={r.get('code')}")
    check("锁定提示不泄露剩余次数", "还可以试" not in (r.get("message") or ""),
          f"message={r.get('message')}")

    print("\n== 2. 锁定期内连正确密码也进不去 ==")
    st, r = http("POST", "/auth/login", {"email": email, "password": pw})
    check("锁定期内正确密码仍被拒", r.get("code") == 41003, f"code={r.get('code')}")

    print("\n== 3. 失败计数真的落库（不是只活在内存/随异常回滚）==")
    n = psql(f"select count(*) from drv_login_attempt where email='{email}' and result='fail'")
    check("库里失败记录 ≥5 行", n.isdigit() and int(n) >= 5, f"行数={n}")

    print("\n== 4. 审计留痕 ==")
    audit_fail = psql(f"select count(*) from drv_audit where action='login.fail' "
                      f"and detail->>'email'='{email}'")
    check("login.fail 审计有记录", audit_fail.isdigit() and int(audit_fail) >= 5, f"{audit_fail} 条")
    audit_locked = psql(f"select count(*) from drv_audit where action='login.locked' "
                        f"and detail->>'email'='{email}'")
    check("login.locked 审计有记录", audit_locked.isdigit() and int(audit_locked) >= 1, f"{audit_locked} 条")

    print("\n== 5. 15 分钟窗口过后能重新登录 ==")
    psql(f"update drv_login_attempt set at = now() - interval '16 minutes' where email='{email}'")
    st, r = http("POST", "/auth/login", {"email": email, "password": pw})
    check("窗口外可用正确密码登录", st == 200 and r.get("code") == 0, f"code={r.get('code')}")
    remain = psql(f"select count(*) from drv_login_attempt where email='{email}' and result='fail'")
    check("登录成功清掉该邮箱失败记录", remain == "0", f"剩余失败行={remain}")

    print("\n== 6. 成功登录留审计 ==")
    ok_rows = psql(f"select count(*) from drv_audit where action='login.ok' "
                   f"and detail->>'email'='{email}'")
    check("login.ok 审计有记录", ok_rows.isdigit() and int(ok_rows) >= 1, f"{ok_rows} 条")

    print("\n== 7. 不存在的邮箱也计数（防账号枚举）==")
    ghost = f"lgnone{random.randint(10**6, 10**7)}@local"
    codes = []
    for i in range(6):
        st, r = http("POST", "/auth/login", {"email": ghost, "password": "AnyPass!1"})
        codes.append(r.get("code"))
    check("不存在的邮箱前 5 次返回与密码错同一码(41001)",
          codes[:5] == [41001] * 5, f"codes={codes}")
    check("不存在的邮箱第 6 次同样被锁(41003)", codes[5] == 41003, f"codes={codes}")
    ghost_rows = psql(f"select count(*) from drv_login_attempt where email='{ghost}'")
    check("不存在的邮箱也落了失败记录", ghost_rows.isdigit() and int(ghost_rows) >= 5,
          f"{ghost_rows} 行")

    ok = sum(1 for _, o, _ in results if o)
    print(f"\n===== {ok}/{len(results)} 通过 =====")
    return 0 if ok == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())