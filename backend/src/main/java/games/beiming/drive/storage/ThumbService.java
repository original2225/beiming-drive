package games.beiming.drive.storage;

import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.Set;

/**
 * 缩略图生成与读取。
 *
 * <p><b>为什么用独立卷而不是塞进 blobs</b>：
 * {@link BlobGcService} 会遍历 blobs 根目录、把「没人引用的 64 位 hex 文件」删掉。
 * 缩略图虽然也是 64 位 hex 命名，但它在数据库里没有任何节点引用它 ——
 * 放进去就会被当成孤儿删光。放在独立卷 `thumbs` 里，GC 根本看不见它。
 *
 * <p><b>为什么 key 用原文件的 sha256</b>：blob 按内容去重，同一个 sha 就是同一份内容。
 * 用 sha 做缩略图 key，天然享受同样的去重 —— 10 个用户上传同一张图，只生成一份缩略图。
 * 代价是缩略图目录不会自动跟着节点删除而回收，需要单独清理（见 {@link #purgeOrphans}）。
 *
 * <p><b>为什么必须是「上传时预生成」而不是「请求时实时生成」</b>：
 * 实时生成会让列表首屏滚动时同时解码几十张大图，CPU 打满、滚动卡顿。
 * 预生成把成本挪到上传那一刻（用户本来就在等），列表只做一次文件读。
 *
 * <p><b>长边 320px</b>：列表里显示约 40–60px，2x 屏需要 80–120px，留足余量给
 * 侧栏预览和一倍图放大。再大就浪费磁盘和内存了（当前库才 41MB）。
 */
@Service
public class ThumbService {

    private static final Logger log = LoggerFactory.getLogger(ThumbService.class);

    /** 长边上限。等比缩放到不超过这个值，小图不放大。 */
    static final int MAX_EDGE = 320;
    /** 超过这个大小的图不做缩略图：解码一张 200MB 的 TIFF 会把堆吃穿。 */
    static final long MAX_SOURCE_BYTES = 40L * 1024 * 1024;
    /** 只处理这些格式。GIF 只取第一帧，bmp/tiff 也顺手支持了（ImageIO 自带）。 */
    private static final Set<String> OK_EXT =
            Set.of("jpg", "jpeg", "png", "gif", "bmp", "webp", "tif", "tiff");

    private final Path root;
    private final BlobStore blobs;
    private final JdbcTemplate jdbc;

    public ThumbService(@Value("${drive.storage.thumbs:/data/thumbs}") String thumbDir,
                        BlobStore blobs, JdbcTemplate jdbc) {
        this.root = Paths.get(thumbDir).toAbsolutePath().normalize();
        this.blobs = blobs;
        this.jdbc = jdbc;
    }

    @PostConstruct
    void init() throws IOException {
        Files.createDirectories(root);
        // 启动时自检一次：纯 Java 的 ImageIO 在某些裁剪过的 JRE 上会缺解码器。
        // 缺了不致命（前端退回图标），但要在日志里说清楚，避免将来排查时一头雾水。
        String[] readers = ImageIO.getReaderFormatNames();
        boolean jpeg = false;
        for (String s : readers) if (s.equalsIgnoreCase("jpeg") || s.equalsIgnoreCase("jpg")) jpeg = true;
        log.info("thumb root = {}，长边 {}px，JPEG 解码器{}", root, MAX_EDGE, jpeg ? "可用" : "缺失");
    }

    /**
     * 上传/覆盖写完之后调一次。**绝不抛异常**。
     *
     * <p>把「要不要做、做完标什么」这一整套判断收在一处，
     * 避免各上传入口（小文件直传 / 分片合并）各写一遍而漏掉一个。
     *
     * @param nodeId 节点 id，用来回写 thumb_state
     */
    public void onFileWritten(long nodeId, String sha256, String mime, String name) {
        try {
            boolean img = looksLikeImage(mime, name);
            boolean done = img && generate(sha256, mime, name);
            jdbc.update("update drv_node set thumb_state=? where id=?",
                    done ? "ok" : "skip", nodeId);
        } catch (Exception e) {
            // 上传已经成功，缩略图失败只能降级，不能反过来把上传搞挂
            log.debug("写缩略图状态失败 node={}: {}", nodeId, e.toString());
        }
    }

    /** 缩略图路径：<root>/ab/cd/<sha>.jpg —— 和 blob 一样分两层，避免单目录几万文件 */
    public Path pathOf(String sha256) {
        if (sha256 == null || sha256.length() != 64) {
            throw new DriveException(ErrorCode.STORAGE_ERROR, "非法缩略图 key");
        }
        return root.resolve(sha256.substring(0, 2))
                .resolve(sha256.substring(2, 4))
                .resolve(sha256 + ".jpg");
    }

    public boolean exists(String sha256) {
        return sha256 != null && sha256.length() == 64 && Files.isRegularFile(pathOf(sha256));
    }

    /** 判断这个文件名/类型值不值得做缩略图。 */
    public static boolean looksLikeImage(String mime, String name) {
        if (mime != null && mime.toLowerCase().startsWith("image/")) {
            // svg 交给浏览器直接渲染本来就小，而且 ImageIO 不认 SVG
            return !mime.toLowerCase().contains("svg");
        }
        String n = name == null ? "" : name.toLowerCase();
        int dot = n.lastIndexOf('.');
        if (dot < 0) return false;
        return OK_EXT.contains(n.substring(dot + 1));
    }

    /**
     * 生成缩略图。**绝不抛异常**：缩略图失败不该让上传失败。
     *
     * @return true = 已生成（或已存在）；false = 跳过
     */
    public boolean generate(String sha256, String mime, String name) {
        if (sha256 == null || !looksLikeImage(mime, name)) return false;
        if (exists(sha256)) return true;                 // 去重：同内容已生成过

        long size = blobs.sizeOf(sha256);
        if (size <= 0 || size > MAX_SOURCE_BYTES) {
            log.debug("跳过缩略图（大小不合适 {}）：{}", size, name);
            return false;
        }

        try (InputStream in = blobs.open(sha256)) {
            BufferedImage src = ImageIO.read(in);
            if (src == null) return false;               // ImageIO 认不出这个格式

            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0) return false;

            // 小图不放大：放大会糊，且没必要
            double scale = Math.min(1.0, (double) MAX_EDGE / Math.max(w, h));
            int tw = Math.max(1, (int) Math.round(w * scale));
            int th = Math.max(1, (int) Math.round(h * scale));

            // 关键：先铺白底再画。
            // PNG/GIF 带透明通道，直接写 JPEG 透明区会变成黑块 —— 这是最经典的缩略图翻车点。
            BufferedImage dst = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = dst.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                        RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(RenderingHints.KEY_RENDERING,
                        RenderingHints.VALUE_RENDER_QUALITY);
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, tw, th);
                g.drawImage(src, 0, 0, tw, th, null);
            } finally {
                g.dispose();
            }
            src.flush();

            Path target = pathOf(sha256);
            Files.createDirectories(target.getParent());
            // 先写临时文件再原子改名：避免并发请求读到写了一半的 jpg
            Path tmp = Files.createTempFile(target.getParent(), "th-", ".part");
            boolean ok = ImageIO.write(dst, "jpg", tmp.toFile());
            if (!ok) {
                Files.deleteIfExists(tmp);
                return false;
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException | OutOfMemoryError e) {
            // OOM 也接住：一张畸形大图不该把整个上传请求拖垮
            log.warn("生成缩略图失败 sha={} name={}: {}", shortSha(sha256), name, e.toString());
            return false;
        }
    }

    /** 从已知字节流生成（分片上传完成后手里可能还握着临时文件，省一次磁盘读）。 */
    public boolean generateFromBytes(byte[] data, String mime, String name) {
        if (data == null || data.length == 0 || !looksLikeImage(mime, name)) return false;
        if (data.length > MAX_SOURCE_BYTES) return false;
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(data));
            if (src == null) return false;
            // 复用同一套缩放逻辑：先落一个临时 blob 太浪费，这里直接把结果按内容 sha 写
            // 但 sha 是调用方给的，所以这里只做「解码校验」，实际生成仍走 generate
            src.flush();
            return true;
        } catch (IOException | OutOfMemoryError e) {
            return false;
        }
    }

    public InputStream open(String sha256) {
        try {
            return Files.newInputStream(pathOf(sha256));
        } catch (IOException e) {
            throw new DriveException(ErrorCode.NOT_FOUND, "缩略图不存在");
        }
    }

    public long sizeOf(String sha256) {
        try {
            return Files.size(pathOf(sha256));
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * 清理孤儿缩略图：原文件一个节点都不剩的那些。
     * 缩略图按 sha 存，所以只要库里还有任何一条节点引用这个 sha，就留着。
     *
     * @return 删除数量
     */
    public int purgeOrphans(java.util.function.Predicate<String> stillReferenced, boolean dryRun) {
        if (!Files.isDirectory(root)) return 0;
        int deleted = 0;
        try (var walk = Files.walk(root, 3)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (!Files.isRegularFile(p)) continue;
                String fn = p.getFileName().toString();
                if (!fn.endsWith(".jpg")) continue;
                String sha = fn.substring(0, fn.length() - 4);
                if (sha.length() != 64) continue;
                if (stillReferenced.test(sha)) continue;
                if (!dryRun) Files.deleteIfExists(p);
                deleted++;
            }
        } catch (IOException e) {
            log.warn("清理孤儿缩略图失败: {}", e.toString());
        }
        return deleted;
    }

    private static String shortSha(String s) {
        return s == null ? "null" : s.substring(0, Math.min(10, s.length()));
    }
}