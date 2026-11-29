package games.beiming.drive.fs;

import games.beiming.drive.auth.CurrentUser;
import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import games.beiming.drive.storage.ThumbService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;

/**
 * 缩略图读取接口。
 *
 * <p><b>鉴权注意</b>：前端是用 {@code <img src="/api/v1/files/{id}/thumb?access_token=...">}
 * 加载的。{@code <img>} 发不出自定义请求头，所以必须走 query token ——
 * {@code AuthInterceptor} 已全局支持 {@code access_token} 参数，这里不用另做旁路。
 * （本项目在头像上踩过一次，图裂查了半天。）
 *
 * <p><b>没有缩略图时返回 404</b>，前端收到 onerror 就回退到默认类型图标。
 * 不用 200 + 空白图，那样前端分不清「加载中」和「没有」。
 */
@RestController
@RequestMapping("/api/v1/files")
public class ThumbController {

    private final ThumbService thumbs;
    private final FileService files;
    private final NodePermissionService perms;
    private final CurrentUser currentUser;
    private final JdbcTemplate jdbc;

    public ThumbController(ThumbService thumbs, FileService files,
                           NodePermissionService perms, CurrentUser currentUser,
                           JdbcTemplate jdbc) {
        this.thumbs = thumbs;
        this.files = files;
        this.perms = perms;
        this.currentUser = currentUser;
        this.jdbc = jdbc;
    }

    /** 缩略图。需要 BROWSE 权（能看到这个文件，就能看到它的缩略图）。 */
    @GetMapping("/{id}/thumb")
    public void thumb(@PathVariable long id,
                      jakarta.servlet.http.HttpServletResponse res) throws IOException {
        CurrentUser.Auth who = currentUser.require();
        FileService.Node n = files.byId(who.userId(), id);   // 内含 BROWSE 校验，无权即 404

        if (n.sha256() == null || !thumbs.exists(n.sha256())) {
            // 可能还没生成（老数据）——顺手补一次，让用户第二次刷新就有了。
            // 失败就算了，直接 404 让前端回退图标。
            tryGenerate(n);
            if (!thumbs.exists(n.sha256())) {
                res.setStatus(404);
                return;
            }
        }

        long size = thumbs.sizeOf(n.sha256());
        res.setStatus(200);
        res.setContentType("image/jpeg");
        res.setContentLengthLong(size);
        // 缩略图内容只由 sha 决定，可以长缓存；用 immutable 免得浏览器反复回源
        res.setHeader("Cache-Control", "private, max-age=604800, immutable");
        res.setHeader("ETag", "\"th-" + n.sha256().substring(0, 16) + "\"");

        try (OutputStream out = res.getOutputStream()) {
            Files.copy(thumbs.pathOf(n.sha256()), out);
        }
    }

    private void tryGenerate(FileService.Node n) {
        try {
            boolean ok = thumbs.generate(n.sha256(), n.mime(), n.name());
            jdbc.update("update drv_node set thumb_state=? where id=?",
                    ok ? "ok" : "skip", n.id());
        } catch (Exception e) {
            // 缩略图是锦上添花，任何失败都不该冒泡成 500
        }
    }
}