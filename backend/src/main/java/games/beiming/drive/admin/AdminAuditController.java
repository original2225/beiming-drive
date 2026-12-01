package games.beiming.drive.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import games.beiming.drive.auth.AuditService;
import games.beiming.drive.auth.CurrentUser;
import games.beiming.drive.common.ApiResponse;
import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import games.beiming.drive.fs.FileService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 操作记录 + 撤回（花蝉 2026-12-01 交办）。
 *
 * <p>口径：
 * <ul>
 *   <li>移动 / 删除 / 改名只有管理员能做，普通用户只能浏览、预览、下载、复制；</li>
 *   <li>普通用户新增（上传、建目录、复制）要留记录，管理员能撤回；</li>
 *   <li>记录保留 30 天，由 {@code CleanupJob} 每天清。</li>
 * </ul>
 *
 * <p>撤回是**按记录反向重放一次业务操作**，不是直接改库：
 * 移动 → 移回原父目录；删除 → 从回收站恢复；改名 → 改回原名；
 * 上传/建目录/复制 → 移入回收站（还能再恢复，不会直接销毁）。
 */
@RestController
@RequestMapping("/api/v1/admin/audit")
public class AdminAuditController {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final CurrentUser currentUser;
    private final AuditService audit;
    private final FileService files;

    public AdminAuditController(CurrentUser currentUser, AuditService audit, FileService files) {
        this.currentUser = currentUser;
        this.audit = audit;
        this.files = files;
    }

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(defaultValue = "30") int days,
                                                       @RequestParam(defaultValue = "200") int limit) {
        requireAdmin();
        return ApiResponse.ok(audit.recent(days, Math.min(limit, 500)));
    }

    @PostMapping("/{id}/undo")
    public ApiResponse<Map<String, Object>> undo(@PathVariable long id) {
        requireAdmin();
        long adminId = currentUser.require().userId();
        Map<String, Object> row = audit.one(id);
        if (row == null) throw new DriveException(ErrorCode.NOT_FOUND, "这条记录不存在");
        if (row.get("undone_at") != null) throw new DriveException(ErrorCode.CONFLICT, "这条已经撤回过了");

        String action = String.valueOf(row.get("action"));
        Map<String, Object> d = parse(String.valueOf(row.get("detail_text")));
        long nodeId = asLong(d.get("nodeId"));

        switch (action) {
            case AuditService.MOVE -> files.move(adminId, nodeId, asLong(d.get("from")));
            case AuditService.TRASH -> files.restore(adminId, nodeId);
            case AuditService.RENAME -> files.rename(adminId, nodeId, String.valueOf(d.get("beforeName")));
            case AuditService.UPLOAD, AuditService.MKDIR, AuditService.COPY -> files.trash(adminId, nodeId);
            default -> throw new DriveException(ErrorCode.BAD_REQUEST,
                    "这类操作不支持撤回：" + action);
        }
        audit.markUndone(id, adminId);
        audit.ok(adminId, "audit.undo", "audit:" + id, Map.of("ref", id, "action", action, "nodeId", nodeId));
        return ApiResponse.ok(Map.of("undone", true, "action", action, "nodeId", nodeId));
    }

    private void requireAdmin() {
        if (!currentUser.require().isAdmin())
            throw new DriveException(ErrorCode.FORBIDDEN, "只有管理员能看操作记录");
    }

    private static Map<String, Object> parse(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return JSON.readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static long asLong(Object v) {
        if (v == null) throw new DriveException(ErrorCode.BAD_REQUEST, "这条记录缺少目标节点");
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new DriveException(ErrorCode.BAD_REQUEST, "目标节点 id 不合法：" + v);
        }
    }
}
