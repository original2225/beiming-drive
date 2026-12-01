package games.beiming.drive.fs;

import games.beiming.drive.auth.CurrentUser;
import games.beiming.drive.common.ApiResponse;
import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import games.beiming.drive.storage.BlobStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/files")
public class FileController {

    /**
     * 审计是旁路：注入不到也不影响主流程（和 AuditService 自身「写失败只打日志」同一个口径）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private games.beiming.drive.auth.AuditService audit;

    @org.springframework.beans.factory.annotation.Autowired
    private FsCopyService copier;

    @org.springframework.beans.factory.annotation.Autowired
    private FsUnzipService unzipper;

    /** 2026-12-01 花蝉定的权限口径：移动/删除/改名只有管理员能对云盘做，
     *  普通用户只保留浏览、预览、下载、复制。 */
    private void requireAdmin(String what) {
        if (!currentUser.require().isAdmin()) {
            throw new DriveException(ErrorCode.FORBIDDEN, what + "需要管理员权限");
        }
    }

    private void note(long uid, String action, long nodeId, java.util.Map<String, ?> detail) {
        if (audit != null) audit.ok(uid, action, "node:" + nodeId, detail);
    }

    private final FileService files;
    private final FsPurgeService purge;
    private final BlobStore blobs;
    private final CurrentUser currentUser;
    private final ZipService zips;
    private final games.beiming.drive.storage.ThumbService thumbs;
    private final games.beiming.drive.storage.BandwidthService bandwidth;
    private final VersionService versions;
    private final int trashRetentionDays;

    public FileController(FileService files, FsPurgeService purge, BlobStore blobs,
                          CurrentUser currentUser, ZipService zips,
                          games.beiming.drive.storage.ThumbService thumbs,
                          games.beiming.drive.storage.BandwidthService bandwidth,
                          VersionService versions,
                          @org.springframework.beans.factory.annotation.Value("${drive.trash.retention-days:30}") int trashRetentionDays) {
        this.files = files;
        this.purge = purge;
        this.blobs = blobs;
        this.currentUser = currentUser;
        this.zips = zips;
        this.thumbs = thumbs;
        this.bandwidth = bandwidth;
        this.versions = versions;
        this.trashRetentionDays = trashRetentionDays;
    }

    public record MkdirReq(Long parentId, @NotBlank @Size(max = 255) String name) {
    }

    public record RenameReq(@NotBlank @Size(max = 255) String name) {
    }

    public record MoveReq(long targetParentId) {
    }

    /** 列目录。parentId 省略 = 根。支持 orderBy=name|size|updatedAt 与 asc|desc。
     *  parentId 同样收 String 走 parseParentId，理由见 upload 的注释。 */
    @GetMapping
    public ApiResponse<Map<String, Object>> list(
            @RequestParam(required = false) String parentId,
            @RequestParam(required = false, defaultValue = "name") String orderBy,
            @RequestParam(required = false, defaultValue = "asc") String direction) {
        long uid = currentUser.require().userId();
        Long pid = parseParentId(parentId);
        List<FileService.Node> items = files.list(uid, pid, orderBy, direction);
        FileService.Stats stats = files.stats(uid, pid);
        return ApiResponse.ok(Map.of(
                "items", items,
                "stats", stats
        ));
    }

    /** 存储构成：按类型统计 + 回收站占用。给「存储空间」页用。
     *  放在 /files 下而不是 /auth，因为它依赖的是文件树，不是用户表。 */
    @GetMapping("/storage")
    public ApiResponse<FileService.StorageBreakdown> storage() {
        long uid = currentUser.require().userId();
        return ApiResponse.ok(files.storageBreakdown(uid));
    }

    /** 分类视图：跨目录按类型聚合。type 只认 image / video / audio / doc。 */
    @GetMapping("/by-type")
    public ApiResponse<Map<String, Object>> byType(
            @RequestParam String type,
            @RequestParam(required = false, defaultValue = "200") int limit) {
        long uid = currentUser.require().userId();
        List<FileService.Node> items = files.byType(uid, type, limit);
        return ApiResponse.ok(Map.of("items", items, "total", items.size()));
    }

    /** 全局搜索。返回命中条目及其所在目录路径。 */
    @GetMapping("/search")
    public ApiResponse<Map<String, Object>> search(@RequestParam String q) {
        long uid = currentUser.require().userId();
        List<FileService.Node> hits = files.search(uid, q, 200);
        return ApiResponse.ok(Map.of("items", hits, "total", hits.size()));
    }

    @GetMapping("/{id}")
    public ApiResponse<FileService.Node> one(@PathVariable long id) {
        return ApiResponse.ok(files.byId(currentUser.require().userId(), id));
    }

    @PostMapping("/mkdir")
    public ApiResponse<FileService.Node> mkdir(@Valid @RequestBody MkdirReq req) {
        return ApiResponse.ok(files.mkdir(currentUser.require().userId(), req.parentId(), req.name()));
    }

    /** 单请求直传（小文件走这条，大文件走分片上传）。
     *  parentId 可省略 —— 省略即落根目录。
     *  这里收 String 再手动解析，而不是直接 @RequestParam Long：前端若把 JS 的
     *  null 拼进 URL（`parentId=null`），Spring 会拿 "null" 去 Long.valueOf 并抛
     *  NumberFormatException，表面是 500。收字符串就能把 "null" / "" 一并当根目录。 */
    @PostMapping("/upload")
    public ApiResponse<FileService.Node> upload(
            @RequestParam(required = false) String parentId,
            @RequestParam("file") MultipartFile file) {
        long uid = currentUser.require().userId();
        if (file.isEmpty()) throw new DriveException(ErrorCode.BAD_REQUEST, "文件为空");
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank()) name = "unnamed";
        name = FileService.cleanName(name);
        files.assertQuota(uid, file.getSize());
        Long pid = parseParentId(parentId);
        try (var in = file.getInputStream()) {
            BlobStore.Stored st = blobs.put(in);
            FileService.Node node = files.putFile(uid, pid, name,
                    file.getContentType(), st.sha256(), st.size());
            note(uid, games.beiming.drive.auth.AuditService.UPLOAD, node.id(),
                    java.util.Map.of("nodeId", node.id(), "name", node.name(), "size", st.size()));
            // putFile 已提交，这里再生成缩略图（失败不影响上传结果）
            thumbs.onFileWritten(node.id(), st.sha256(), node.mime(), node.name());
            return ApiResponse.ok(node);
        } catch (IOException e) {
            throw new DriveException(ErrorCode.STORAGE_ERROR, e.getMessage());
        }
    }

    /** "null" / "" / 非数字 一律当根目录，别让脏参数变成 500 */
    private static Long parseParentId(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return null;
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            throw new DriveException(ErrorCode.BAD_REQUEST, "parentId 不是合法数字：" + raw);
        }
    }

    @PatchMapping("/{id}/rename")
    public ApiResponse<FileService.Node> rename(@PathVariable long id,
                                                @Valid @RequestBody RenameReq req) {
        long uid = currentUser.require().userId();
        requireAdmin("重命名");
        var before = files.snapshot(id);
        String oldName = before == null ? null : String.valueOf(before.get("name"));
        FileService.Node n = files.rename(uid, id, req.name());
        note(uid, games.beiming.drive.auth.AuditService.RENAME, id,
                java.util.Map.of("nodeId", id, "beforeName", String.valueOf(oldName),
                        "afterName", n.name()));
        return ApiResponse.ok(n);
    }

    @PostMapping("/{id}/move")
    public ApiResponse<FileService.Node> move(@PathVariable long id,
                                              @Valid @RequestBody MoveReq req) {
        long uid = currentUser.require().userId();
        requireAdmin("移动");
        var before = files.snapshot(id);
        Object from = before == null ? null : before.get("parent_id");
        FileService.Node n = files.move(uid, id, req.targetParentId());
        note(uid, games.beiming.drive.auth.AuditService.MOVE, id,
                java.util.Map.of("nodeId", id, "name", n.name(),
                        "from", String.valueOf(from), "to", String.valueOf(req.targetParentId())));
        return ApiResponse.ok(n);
    }

    /** 文件详情面板的数据来源。 */
    @GetMapping("/{id}/detail")
    public ApiResponse<java.util.Map<String, Object>> detail(@PathVariable long id) {
        return ApiResponse.ok(files.detail(id));
    }

    /** 解压 zip 到同目录下的新文件夹。解压产物等于上传，普通用户也能用。 */
    @PostMapping("/{id}/unzip")
    public ApiResponse<java.util.Map<String, Object>> unzip(@PathVariable long id) {
        long uid = currentUser.require().userId();
        var r = unzipper.unzip(uid, id);
        note(uid, games.beiming.drive.auth.AuditService.UPLOAD, ((Number) r.get("dirId")).longValue(),
                java.util.Map.of("nodeId", r.get("dirId"), "name", String.valueOf(r.get("dirName")),
                        "files", String.valueOf(r.get("files")), "unzip", true));
        return ApiResponse.ok(r);
    }

    /** 复制 / 粘贴：普通用户也能用，所以这里不做管理员闸。 */
    @PostMapping("/{id}/copy")
    public ApiResponse<java.util.Map<String, Object>> copy(@PathVariable long id,
                                                          @RequestBody MoveReq req) {
        var cu = currentUser.require();
        long newId = copier.copy(cu.userId(), id, req.targetParentId(), cu.isAdmin());
        var src = files.snapshot(id);
        note(cu.userId(), games.beiming.drive.auth.AuditService.COPY, newId,
                java.util.Map.of("nodeId", newId, "from", id,
                        "name", String.valueOf(src == null ? "" : src.get("name"))));
        return ApiResponse.ok(java.util.Map.of("id", newId));
    }

    public record VisibilityReq(boolean isPublic) {
    }

    /** 设置/取消公开（游客可见）。只有节点归属者或管理员能改。 */
    @PatchMapping("/{id}/visibility")
    public ApiResponse<FileService.Node> visibility(@PathVariable long id,
                                                    @RequestBody VisibilityReq req) {
        return ApiResponse.ok(files.setPublic(currentUser.require().userId(), id, req.isPublic()));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> trash(@PathVariable long id) {
        long uid = currentUser.require().userId();
        requireAdmin("删除");
        var before = files.snapshot(id);
        files.trash(uid, id);
        note(uid, games.beiming.drive.auth.AuditService.TRASH, id,
                java.util.Map.of("nodeId", id,
                        "name", String.valueOf(before == null ? "" : before.get("name")),
                        "from", String.valueOf(before == null ? "" : before.get("parent_id"))));
        return ApiResponse.ok(null);
    }

    @PostMapping("/{id}/restore")
    public ApiResponse<FileService.Node> restore(@PathVariable long id) {
        return ApiResponse.ok(files.restore(currentUser.require().userId(), id));
    }

    @DeleteMapping("/{id}/purge")
    public ApiResponse<FsPurgeService.Result> purge(@PathVariable long id) {
        requireAdmin("彻底删除");
        return ApiResponse.ok(purge.purgeOne(currentUser.require().userId(), id));
    }

    /** 清空整个回收站。和单条 purge 走同一套编排，只是把顶层条目全取出来。 */
    @DeleteMapping("/trash")
    public ApiResponse<FsPurgeService.Result> emptyTrash() {
        return ApiResponse.ok(purge.purgeAllTrashed(currentUser.require().userId()));
    }

    /** 回收站概况（顶层条目数 + 真实占用的字节 + 保留天数）。 */
    @GetMapping("/trash/summary")
    public ApiResponse<FileService.TrashSummary> trashSummary() {
        return ApiResponse.ok(files.trashSummary(currentUser.require().userId(), trashRetentionDays));
    }

    @GetMapping("/trash")
    public ApiResponse<List<FileService.Node>> trash() {
        return ApiResponse.ok(files.trashList(currentUser.require().userId()));
    }

    /**
     * 回收站里某个文件夹的直接子项。
     *
     * <p>删掉文件夹后回收站只列顶层条目，用户想从里面单独救回一两个文件就找不到入口。
     * 这条提供「进去看看」的能力，配套下面的单条恢复。
     */
    @GetMapping("/trash/{id}/children")
    public ApiResponse<List<FileService.Node>> trashChildren(@PathVariable long id) {
        return ApiResponse.ok(files.trashChildren(currentUser.require().userId(), id));
    }

    /**
     * 单独恢复回收站里的一条（可以是被删文件夹里面的子项）。
     *
     * <p>和 POST /{id}/restore 的区别：那个恢复整棵子树，这个只恢复选中的一条。
     * 父目录如果还在回收站里，会自动把父目录链重建出来（挂在根下），
     * 否则恢复出来的东西没有着落点，列表里根本看不见。
     */
    @PostMapping("/trash/{id}/restore-one")
    public ApiResponse<FileService.Node> restoreOne(@PathVariable long id) {
        return ApiResponse.ok(files.restoreOne(currentUser.require().userId(), id));
    }

    /* ---------- 历史版本 ---------- */

    /**
     * 列某个文件的历史版本。新的在前。
     *
     * <p>用 {@code files.byId} 过一次：没权限就 404，和其他文件接口口径一致 ——
     * 不能让「历史版本」变成绕过权限偷看文件内容的旁路。
     */
    @GetMapping("/{id}/versions")
    public ApiResponse<Map<String, Object>> versions(@PathVariable long id) {
        long uid = currentUser.require().userId();
        FileService.Node n = files.byId(uid, id);
        if (n.isDir()) {
            throw new games.beiming.drive.common.DriveException(
                    games.beiming.drive.common.ErrorCode.BAD_REQUEST, "目录没有版本历史");
        }
        return ApiResponse.ok(Map.of(
                "items", versions.list(id, n.sha256()),
                "current", Map.of("sha256", n.sha256() == null ? "" : n.sha256(),
                        "size", n.size())
        ));
    }

    /** 回退到指定版本。当前内容会先自动存档，所以这一步本身可撤销。 */
    @PostMapping("/{id}/versions/{versionId}/restore")
    public ApiResponse<FileService.Node> restoreVersion(@PathVariable long id,
                                                        @PathVariable long versionId) {
        return ApiResponse.ok(files.restoreVersion(currentUser.require().userId(), id, versionId));
    }

    public record ZipReq(java.util.List<Long> ids, String name) {
    }

    /**
     * 打包下载：把选中的文件/目录打成一个 zip 流出去。
     *
     * <p>用 POST 而不是 GET：一次可能选几十上百个 id，放 URL 里会超长。
     * 但它是「下载」，所以前端不能走普通的 fetch + json 解析，
     * 要拿 blob 再触发保存（见 Home.vue 的 downloadZip）。
     */
    @PostMapping("/zip")
    public void zip(@RequestBody ZipReq req,
                    jakarta.servlet.http.HttpServletResponse res) throws java.io.IOException {
        CurrentUser.Auth who = currentUser.require();
        String base = (req.name() == null || req.name().isBlank()) ? "打包下载" : req.name().trim();
        String fileName = base + ".zip";

        // ⚠ 校验必须在设状态码和拿输出流之前跑完。
        // 顺序反了的话：状态 200 已经写进响应头 → 输出流已开启 → 校验抛异常时
        // 响应已经提交，状态码改不回去，客户端收到的是「200 + 空响应体」。
        // 空 ids、超上限这些本该 400 的错误就全变成了静默的空下载。
        zips.validate(who.userId(), who.isAdmin(), req.ids());

        res.setStatus(jakarta.servlet.http.HttpServletResponse.SC_OK);
        res.setContentType("application/zip");
        // 不设 Content-Length：zip 边算边写，长度事先未知
        String enc = java.net.URLEncoder.encode(fileName, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        res.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + enc);
        res.setHeader("Cache-Control", "private, max-age=0");

        // 打包下载同样走限速：它一次可能打出上百 MB，不限的话比单文件下载更容易吃满带宽
        int kbps = bandwidth.kbpsForUser(who.userId(), who.isAdmin());
        try (java.io.OutputStream out =
                     bandwidth.throttle(res.getOutputStream(), kbps)) {
            zips.writeZip(who.userId(), who.isAdmin(), req.ids(), fileName, out);
        }
    }
}