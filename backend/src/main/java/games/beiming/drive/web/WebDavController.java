package games.beiming.drive.web;

import games.beiming.drive.auth.AuthInterceptor;
import games.beiming.drive.auth.AuthService;
import games.beiming.drive.auth.Role;
import games.beiming.drive.auth.CurrentUser;
import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import games.beiming.drive.fs.FileService;
import games.beiming.drive.storage.BlobStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * 只读 WebDAV（2026-12-01）：把云盘当网盘挂到资源管理器 / Finder 里浏览和下载。
 *
 * <p><b>为什么先只做只读</b>：写操作（PUT/DELETE/MOVE）会把「谁都能删」这件事
 * 从网页端翻墙搬到系统层，权限闸、审计、回收站全都绕不过去才敢开。这一版先给
 * PROPFIND / GET / HEAD / OPTIONS —— 能挂载、能打开、能拖出来，不会破坏任何东西。
 *
 * <p>认证用 HTTP Basic（邮箱 + 密码），复用登录服务，因此同样吃防爆破的锁。
 * 路径形如 {@code /dav/}, {@code /dav/<nodeId>} —— 用节点 id 而不是路径，
 * 免得路径里带中文/空格还要客户端做编码。
 */
@RestController
public class WebDavController {

    private final AuthService auth;
    private final CurrentUser currentUser;
    private final FileService files;
    private final BlobStore blobs;

    public WebDavController(AuthService auth, CurrentUser currentUser, FileService files, BlobStore blobs) {
        this.auth = auth;
        this.currentUser = currentUser;
        this.files = files;
        this.blobs = blobs;
    }

    // 注意：Spring 的 RequestMethod 枚举里**没有** PROPFIND（它不是标准 HTTP 方法），
    // 写进 method= 会编译不过。所以这里不限方法，进来自己按 req.getMethod() 分发。
    @RequestMapping("/dav/**")
    public void handle(HttpServletRequest req, HttpServletResponse res) throws Exception {
        if ("OPTIONS".equals(req.getMethod())) {
            res.setHeader("DAV", "1");
            res.setHeader("Allow", "OPTIONS, PROPFIND, GET, HEAD");
            res.setStatus(200);
            return;
        }
        String user = basic(req);
        if (user == null) {
            res.setHeader("WWW-Authenticate", "Basic realm=\"beiming-drive\"");
            res.setStatus(401);
            return;
        }
        // 这里不能用 currentUser —— 那是 AuthInterceptor 塞进去的，
        // 而 /dav/** 恰恰被排除在拦截器之外（否则它的 Basic 头会被当 Bearer 判非法）。
        // 所以身份由 basic() 自己验完直接挂到请求属性上，再用 optional() 读。
        long uid = currentUser.optional().userId();

        String base = basePath(req.getRequestURI());
        Long nodeId = resolvePath(req.getRequestURI());
        if (nodeId != null && nodeId == NOT_FOUND) {
            res.setStatus(404);
            return;
        }
        Map<String, Object> node;
        List<Map<String, Object>> children = List.of();
        if (nodeId == null) {
            node = new java.util.HashMap<>(files.detail(files.rootId()));
            children = files.listRaw(files.rootId());
        } else {
            node = files.detail(nodeId);
            if ("dir".equals(String.valueOf(node.get("kind")))) children = files.listRaw(nodeId);
        }

        if ("PROPFIND".equals(req.getMethod())) {
            int depth = "0".equals(String.valueOf(req.getHeader("Depth"))) ? 0 : 1;
            res.setStatus(207);
            res.setContentType("application/xml;charset=utf-8");
            try (OutputStream out = res.getOutputStream()) {
                out.write(propfind(node, children, depth, base).getBytes(StandardCharsets.UTF_8));
            }
            return;
        }

        if (!"dir".equals(String.valueOf(node.get("kind")))) {
            String sha = (String) node.get("sha256");
            if (sha == null) { res.setStatus(404); return; }
            res.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            res.setHeader("Content-Length", String.valueOf(blobs.sizeOf(sha)));
            if ("GET".equals(req.getMethod())) {
                try (InputStream in = blobs.open(sha); OutputStream out = res.getOutputStream()) {
                    in.transferTo(out);
                }
            }
            return;
        }
        // 目录：浏览器用 GET 打开时，以前这里只 setStatus(200) 不写 body，
        // 打开 /dav/ 就是一片白（2026-12-01 花蝉反馈「白的」）。给个可点的目录页，
        // WebDAV 客户端走的仍然是 PROPFIND，不受影响。
        res.setStatus(200);
        if ("GET".equals(req.getMethod())) {
            res.setContentType("text/html;charset=utf-8");
            try (OutputStream out = res.getOutputStream()) {
                out.write(indexHtml(node, children).getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    /* ---------- 内部 ---------- */

    /** 浏览器浏览用的极简目录页；不是 WebDAV 协议的一部分。 */
    private String indexHtml(Map<String, Object> node, List<Map<String, Object>> children) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!doctype html><meta charset=\"utf-8\"><title>").append(esc(str(node.get("name"))))
          .append("</title><style>body{font:14px/1.7 -apple-system,'Segoe UI','PingFang SC',sans-serif;")
          .append("max-width:720px;margin:40px auto;padding:0 16px;color:#333}a{color:#1a73e8;text-decoration:none}")
          .append("a:hover{text-decoration:underline}li{margin:6px 0}code{color:#888;font-size:12px}")
          .append(".h{border-bottom:1px solid #eee;padding-bottom:10px;margin-bottom:14px}</style>");
        sb.append("<div class=h><h2 style=\"margin:0\">").append(esc(str(node.get("name")))).append("</h2>")
          .append("<div style=\"color:#888;font-size:12px\">WebDAV 只读视图 · 这个地址是给 WebDAV 客户端挂载用的，")
          .append("浏览器里只能看不能改</div></div><ul>");
        if (children.isEmpty()) sb.append("<li style=\"color:#999\">（空目录）</li>");
        for (Map<String, Object> c : children) {
            boolean dir = "dir".equals(str(c.get("kind")));
            sb.append("<li>").append(dir ? "📁 " : "📄 ")
              .append("<a href=\"/dav/").append(str(c.get("id"))).append("\">")
              .append(esc(str(c.get("name")))).append("</a>");
            if (!dir) sb.append(" <code>").append(human(str(c.get("size")))).append("</code>");
            sb.append("</li>");
        }
        sb.append("</ul>");
        return sb.toString();
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    /** ISO-8601 / Instant / null → RFC1123；解析不了就给当前时间，别让客户端看到烂日期。 */
    private static String httpDate(Object v) {
        java.time.ZonedDateTime z = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC);
        try {
            String s = String.valueOf(v);
            if (v != null && !s.isBlank() && !"null".equals(s)) {
                z = java.time.Instant.parse(s).atZone(java.time.ZoneOffset.UTC);
            }
        } catch (Exception ignored) { }
        return java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(z);
    }

    private static String human(String size) {
        try {
            long n = Long.parseLong(size);
            if (n < 1024) return n + " B";
            if (n < 1024 * 1024) return String.format("%.1f KB", n / 1024.0);
            if (n < 1024L * 1024 * 1024) return String.format("%.1f MB", n / 1048576.0);
            return String.format("%.2f GB", n / 1073741824.0);
        } catch (Exception e) { return size; }
    }

    /**
     * 把请求路径解析成节点 id：{@code /dav/} → 根；{@code /dav/花蝉/Test/} → 对应目录；
     * 找不到返回 {@link #NOT_FOUND}。
     *
     * <p>为什么不用 id 当 URL：Windows 的 WebDAV 客户端**拿 href 的最后一段当文件名显示**，
     * 用 id 挂上去满屏都是 "58" "441"。所以对外必须走真实路径，内部再换成 id。
     */
    private static final long NOT_FOUND = -1L;

    private Long resolvePath(String uri) {
        int i = uri.indexOf("/dav/");
        if (i < 0) return NOT_FOUND;
        String tail = uri.substring(i + 5).replaceAll("/+$", "");
        if (tail.isEmpty()) return null;                       // 根
        long pid = files.rootId();
        for (String seg : tail.split("/")) {
            String name;
            try {
                name = java.net.URLDecoder.decode(seg, StandardCharsets.UTF_8);
            } catch (Exception e) {
                return NOT_FOUND;
            }
            Long found = null;
            for (Map<String, Object> c : files.listRaw(pid)) {
                if (name.equals(String.valueOf(c.get("name")))) {
                    found = ((Number) c.get("id")).longValue();
                    break;
                }
            }
            if (found == null) return NOT_FOUND;
            pid = found;
        }
        return pid;
    }

    /** 请求路径的规范化形式：{@code /dav/} 或 {@code /dav/花蝉/}。 */
    private static String basePath(String uri) {
        int i = uri.indexOf("/dav/");
        if (i < 0) return "/dav/";
        String tail = uri.substring(i + 5);
        return "/dav/" + (tail.isEmpty() ? "" : tail.replaceAll("/+$", "") + "/");
    }

    /** 路径段编码：空格要成 %20，别成 +。 */
    private static String enc(Object v) {
        return java.net.URLEncoder.encode(String.valueOf(v), StandardCharsets.UTF_8)
                .replace("+", "%20").replace("%2F", "%252F");
    }

    /** Basic 认证：交给登录服务验，验不过就当没登录。 */
    private String basic(HttpServletRequest req) {
        String h = req.getHeader("Authorization");
        if (h == null || !h.startsWith("Basic ")) return null;
        String raw = new String(Base64.getDecoder().decode(h.substring(6)), StandardCharsets.UTF_8);
        int c = raw.indexOf(':');
        if (c < 0) return null;
        try {
            var lr = auth.login(raw.substring(0, c), raw.substring(c + 1), req.getRemoteAddr());
            // 关键：拦截器不管 /dav/**，得在这里把 principal 补上，
            // 否则后面 currentUser.require() 只会抛 41000，客户端看到的是"未登录"。
            req.setAttribute(AuthInterceptor.ATTR_PRINCIPAL,
                    new CurrentUser.Auth(lr.user().id(), Role.of(lr.user().role()), null));
            return raw.substring(0, c);
        } catch (Exception e) {
            return null;
        }
    }

    private String propfind(Map<String, Object> node, List<Map<String, Object>> children,
                            int depth, String base) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>");
        sb.append("<D:multistatus xmlns:D=\"DAV:\">");
        entry(sb, node, base);
        if (depth > 0) {
            for (Map<String, Object> c : children) {
                boolean dir = "dir".equals(String.valueOf(c.get("kind")));
                entry(sb, c, base + enc(c.get("name")) + (dir ? "/" : ""));
            }
        }
        sb.append("</D:multistatus>");
        return sb.toString();
    }

    private void entry(StringBuilder sb, Map<String, Object> n, String href) {
        boolean dir = "dir".equals(String.valueOf(n.get("kind")));
        sb.append("<D:response><D:href>").append(esc(href)).append("</D:href><D:propstat><D:prop>");
        sb.append("<D:displayname>").append(esc(String.valueOf(n.get("name")))).append("</D:displayname>");
        sb.append("<D:getcontentlength>").append(n.get("size") == null ? 0 : n.get("size")).append("</D:getcontentlength>");
        // Windows WebDAV 客户端只认 RFC1123 格式（Tue, 01 Dec 2026 07:00:00 GMT），
        // 直接给 ISO-8601 会被判成无效日期，整个 PROPFIND 就可能被丢弃。
        sb.append("<D:getlastmodified>").append(httpDate(n.get("updated_at"))).append("</D:getlastmodified>");
        sb.append("<D:getcontenttype>")
                .append(dir ? "httpd/unix-directory" : esc(String.valueOf(n.get("mime"))))
                .append("</D:getcontenttype>");
        if (dir) sb.append("<D:resourcetype><D:collection/></D:resourcetype>");
        else sb.append("<D:resourcetype/>");
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>");
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
