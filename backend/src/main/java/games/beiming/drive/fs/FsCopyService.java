package games.beiming.drive.fs;

import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 复制 / 粘贴。
 *
 * <p>复制不改动源节点，所以普通用户也能用（花蝉 2026-12-01 的口径：破坏性操作归管理员，
 * 复制粘贴下载浏览留给所有人）。
 *
 * <p><b>落地方式必须复用 FileService 的写入入口</b>，不能自己 {@code insert into drv_node}。
 * 2026-12-01 实测过：直接 SQL 灌进去的节点，interface 上根本不出现（path 拼接、ACL 初始化、
 * 缓存失效这些只有服务层做）。所以这里文件走 {@link FileService#putFile}、目录走
 * {@link FileService#mkdir}，只是把 blob 复用（同一个 sha256 → 同一个 blob）。
 */
@Service
public class FsCopyService {

    private final JdbcTemplate jdbc;
    private final FileService files;
    private final NodePermissionService perms;

    public FsCopyService(JdbcTemplate jdbc, FileService files, NodePermissionService perms) {
        this.jdbc = jdbc;
        this.files = files;
        this.perms = perms;
    }

    public long copy(long userId, long nodeId, Long targetParentId, boolean admin) {
        Map<String, Object> src = one(nodeId);
        if (src == null || "TRASHED".equals(String.valueOf(src.get("status"))))
            throw new DriveException(ErrorCode.NOT_FOUND, "源文件不存在");
        if (Boolean.TRUE.equals(src.get("is_root")))
            throw new DriveException(ErrorCode.BAD_REQUEST, "根目录不能复制");
        if (!perms.can(userId, nodeId, NodePermissionService.Right.BROWSE, admin))
            throw new DriveException(ErrorCode.FORBIDDEN, "没有权限复制这个文件");

        Long pid = targetParentId;
        Map<String, Object> parent = pid == null ? rootRow() : one(pid);
        if (parent == null) throw new DriveException(ErrorCode.NOT_FOUND, "目标目录不存在");
        if (!"dir".equals(String.valueOf(parent.get("kind"))))
            throw new DriveException(ErrorCode.BAD_REQUEST, "只能粘贴到文件夹里");
        long parentId = ((Number) parent.get("id")).longValue();
        if (!perms.can(userId, parentId, NodePermissionService.Right.UPLOAD, admin))
            throw new DriveException(ErrorCode.FORBIDDEN, "没有权限往这个目录里粘贴");

        return copyInto(userId, src, parentId);
    }

    private long copyInto(long userId, Map<String, Object> src, long parentId) {
        // 共享树是同一棵，同名的东西很常见；putFile/mkdir 会直接覆盖同路径节点
        // （2026-11-29 分享转存那轮踩过），所以这里必须先避让再写。
        String name = uniqueName(parentId, String.valueOf(src.get("name")));
        long newId;
        if ("dir".equals(String.valueOf(src.get("kind")))) {
            FileService.Node n = files.mkdir(userId, parentId, name);
            newId = n.id();
            for (Map<String, Object> c : children(((Number) src.get("id")).longValue())) {
                copyInto(userId, c, newId);
            }
        } else {
            String sha = (String) src.get("sha256");
            if (sha == null) throw new DriveException(ErrorCode.BAD_REQUEST, "源文件没有内容，无法复制");
            Object size = src.get("size");
            files.assertQuota(userId, size == null ? 0L : ((Number) size).longValue());
            FileService.Node n = files.putFile(userId, parentId, name,
                    (String) src.get("mime"), sha, size == null ? 0L : ((Number) size).longValue());
            newId = n.id();
        }
        return newId;
    }

    /** 「名字」→「名字 (副本)」→「名字 (副本2)」… 找到目标目录里没被占用的那个 */
    private String uniqueName(long parentId, String name) {
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        String candidate = name;
        int n = 0;
        while (exists(parentId, candidate)) {
            n++;
            candidate = n == 1 ? base + " (副本)" + ext : base + " (副本" + n + ")" + ext;
            if (n > 500) throw new DriveException(ErrorCode.CONFLICT, "同名文件太多，先整理一下目标目录");
        }
        return candidate;
    }

    private boolean exists(long parentId, String name) {
        Integer hit = jdbc.queryForObject(
                "select count(*) from drv_node where parent_id = ? and name = ? and status <> 'TRASHED'",
                Integer.class, parentId, name);
        return hit != null && hit > 0;
    }

    private Map<String, Object> one(Long id) {
        if (id == null) return null;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, owner_id, parent_id, name, kind, size, mime, sha256, status, is_root " +
                        "  from drv_node where id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> rootRow() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, name, kind from drv_node where is_root = true limit 1");
        if (rows.isEmpty()) throw new DriveException(ErrorCode.NOT_FOUND, "根目录不存在");
        return rows.get(0);
    }

    private List<Map<String, Object>> children(long id) {
        return jdbc.queryForList(
                "select id, owner_id, parent_id, name, kind, size, mime, sha256, status, is_root " +
                        "  from drv_node where parent_id = ? and status <> 'TRASHED' order by kind desc, name", id);
    }
}
