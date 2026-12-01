package games.beiming.drive.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 操作审计。
 *
 * <p>{@code drv_audit} 表在 V1 就建好了，但**此前全代码库零写入**（空壳）。
 * 结果是「谁在什么时候删了什么、给谁开了权限」这类治理动作事后完全无法追溯。
 *
 * <p><b>写入绝不能失败影响主流程</b>：审计是旁路。如果因为 JSON 序列化、
 * 字段超长之类的理由让上传/删除挂掉，那就是"为了记录而破坏业务"，反过来更糟。
 * 所以这里全部 try/catch 吞掉，只打日志。
 *
 * <p><b>也不要放进主事务</b>：业务回滚了，审计记录仍应保留
 * （"他尝试过删这个文件但失败了"本身就是有价值的信息）。
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private final JdbcTemplate jdbc;

    public AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 常用动作常量，避免各处手写字符串拼错。 */
    public static final String LOGIN_OK = "login.ok";
    public static final String LOGIN_FAIL = "login.fail";
    public static final String LOGIN_LOCKED = "login.locked";
    public static final String UPLOAD = "file.upload";
    public static final String MKDIR = "file.mkdir";
    public static final String RENAME = "file.rename";
    public static final String MOVE = "file.move";
    public static final String COPY = "file.copy";
    public static final String TRASH = "file.trash";
    public static final String PURGE = "file.purge";
    public static final String TRASH_EMPTY = "file.trash.empty";
    public static final String VISIBILITY = "file.visibility";
    public static final String SHARE_CREATE = "share.create";
    public static final String SHARE_SAVE = "share.save";
    public static final String ACL_SET = "acl.set";
    public static final String WHITELIST_ADD = "whitelist.add";
    public static final String WHITELIST_DEL = "whitelist.del";
    public static final String ROLE_CHANGE = "user.role";
    public static final String USER_STATUS = "user.status";
    public static final String USER_QUOTA = "user.quota";

    /**
     * 记一条审计。
     *
     * @param userId 操作者；null 表示匿名（例如失败的登录、游客下载）
     * @param action 动作常量
     * @param target 目标描述（节点 id / 邮箱 / 分享 id 等），可空
     * @param ok     成功与否，落成 result 列的 'ok' / 'fail'
     * @param detail 附加信息，会被序列化成 JSONB；可空
     */
    public void log(Long userId, String action, String target, boolean ok, Map<String, ?> detail) {
        try {
            String json = (detail == null || detail.isEmpty()) ? null : toJson(detail);
            jdbc.update("insert into drv_audit(user_id, action, target, result, detail) " +
                            "values (?,?,?,?,?::jsonb)",
                    userId, action, trunc(target, 2000), ok ? "ok" : "fail", json);
        } catch (Exception e) {
            // 审计失败绝不影响业务
            log.warn("写审计失败 action={} target={}: {}", action, target, e.toString());
        }
    }

    public void ok(Long userId, String action, String target) {
        log(userId, action, target, true, null);
    }

    public void ok(Long userId, String action, String target, Map<String, ?> detail) {
        log(userId, action, target, true, detail);
    }

    public void fail(Long userId, String action, String target, Map<String, ?> detail) {
        log(userId, action, target, false, detail);
    }

    /**
     * 审计里的邮箱统一小写归一 —— 便于「查这个邮箱被试过几次」时直接等值匹配。
     * 注意：审计里**记录明文邮箱是刻意的**，它就是用来追查谁撞了哪个账号的；
     * 这不是凭据，密码才是。别把这条规则误用到密码/令牌上。
     */
    public static String normForAudit(String email) {
        return email == null ? "" : email.trim().toLowerCase();
    }

    /** 极简 JSON 序列化：只为审计，不引入 Jackson 依赖链。 */
    private static String toJson(Map<String, ?> m) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, ?> e : m.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(esc(e.getKey())).append("\":");
            Object v = e.getValue();
            if (v == null) sb.append("null");
            else if (v instanceof Number || v instanceof Boolean) sb.append(v);
            else sb.append('"').append(esc(String.valueOf(v))).append('"');
        }
        return sb.append('}').toString();
    }

    private static String esc(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    private static String trunc(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }

    /* ---------- 操作记录查询 / 撤回 / 清理（2026-12-01 加） ---------- */

    /** 最近 N 天的记录，倒序。管理员界面用。 */
    public List<Map<String, Object>> recent(int days, int limit) {
        return jdbc.queryForList(
                "select a.id, a.user_id, a.action, a.target, a.result, a.detail::text as detail, a.created_at, a.undone_at, " +
                        "       u.email as user_email, u.nickname as user_name " +
                        "  from drv_audit a left join drv_user u on u.id = a.user_id " +
                        " where a.created_at > now() - (? || ' days')::interval " +
                        "   and a.action like 'file.%' " +
                        " order by a.created_at desc limit ?",
                String.valueOf(days), limit);
    }

    public Map<String, Object> one(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, user_id, action, target, detail::text as detail_text, undone_at from drv_audit where id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void markUndone(long id, Long byUserId) {
        jdbc.update("update drv_audit set undone_at = now(), undone_by = ? where id = ? and undone_at is null",
                byUserId, id);
    }

    /** 30 天清理：记录留够追溯期就删，别让表无限长。 */
    public int purgeOlderThan(int days) {
        return jdbc.update("delete from drv_audit where created_at < now() - (? || ' days')::interval",
                String.valueOf(days));
    }
}
