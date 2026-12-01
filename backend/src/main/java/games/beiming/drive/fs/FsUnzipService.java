package games.beiming.drive.fs;

import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import games.beiming.drive.storage.BlobStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 解压 zip 到同目录下的一个文件夹里（2026-12-01 加的）。
 *
 * <p>三条硬约束，都是为了不让一个压缩包把服务器玩死：
 * <ol>
 *   <li><b>zip slip</b>：条目名过 {@link FileService#cleanName}，`../` 直接拒；</li>
 *   <li><b>解压炸弹</b>：解压后总量不得超过压缩包的 50 倍，且不超过 2 GB、条目不超过 5000；</li>
 *   <li>每个文件仍然走 {@code BlobStore + FileService.putFile}，配额照常算。</li>
 * </ol>
 */
@Service
public class FsUnzipService {

    private static final long MAX_TOTAL = 2L * 1024 * 1024 * 1024;   // 2 GB
    private static final int MAX_ENTRIES = 5000;
    private static final long MAX_RATIO = 50;

    private final BlobStore blobs;
    private final FileService files;
    private final JdbcTemplate jdbc;

    public FsUnzipService(BlobStore blobs, FileService files, JdbcTemplate jdbc) {
        this.blobs = blobs;
        this.files = files;
        this.jdbc = jdbc;
    }

    public Map<String, Object> unzip(long userId, long nodeId) {
        Map<String, Object> node = one(nodeId);
        if (node == null) throw new DriveException(ErrorCode.NOT_FOUND, "文件不存在");
        String name = String.valueOf(node.get("name"));
        if (!name.toLowerCase().endsWith(".zip"))
            throw new DriveException(ErrorCode.BAD_REQUEST, "只有 .zip 能解压");
        String sha = (String) node.get("sha256");
        if (sha == null) throw new DriveException(ErrorCode.BAD_REQUEST, "这个文件没有内容");

        long parentId = ((Number) node.get("parent_id")).longValue();
        long compressed = ((Number) node.get("size")).longValue();
        String dirName = name.substring(0, name.length() - 4);

        FileService.Node dir = files.mkdir(userId, parentId, unique(parentId, dirName));

        int ok = 0, skipped = 0;
        long total = 0;
        try (ZipInputStream zin = new ZipInputStream(blobs.open(sha))) {
            ZipEntry e;
            int entries = 0;
            while ((e = zin.getNextEntry()) != null) {
                entries++;
                if (entries > MAX_ENTRIES)
                    throw new DriveException(ErrorCode.BAD_REQUEST, "压缩包条目太多（>" + MAX_ENTRIES + "）");
                if (e.isDirectory()) continue;
                String entry = e.getName().replace('\\', '/');
                int slash = entry.lastIndexOf('/');
                String base = slash < 0 ? entry : entry.substring(slash + 1);
                try {
                    FileService.cleanName(base);
                } catch (DriveException bad) {
                    skipped++;   // 名字不合法的条目直接跳过，不让整个任务失败
                    continue;
                }
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = zin.read(chunk)) > 0) buf.write(chunk, 0, n);
                byte[] data = buf.toByteArray();
                total += data.length;
                if (total > MAX_TOTAL)
                    throw new DriveException(ErrorCode.BAD_REQUEST, "解压后超过 2 GB，已中止");
                if (compressed > 0 && total > compressed * MAX_RATIO)
                    throw new DriveException(ErrorCode.BAD_REQUEST, "解压比例异常（疑似压缩炸弹），已中止");
                files.assertQuota(userId, data.length);
                BlobStore.Stored st = blobs.put(new ByteArrayInputStream(data));
                files.putFile(userId, dir.id(), base, mimeOf(base), st.sha256(), st.size());
                ok++;
            }
        } catch (DriveException e) {
            throw e;
        } catch (Exception e) {
            throw new DriveException(ErrorCode.STORAGE_ERROR, "解压失败：" + e.getMessage());
        }
        return Map.of("dirId", dir.id(), "dirName", dir.name(), "files", ok, "skipped", skipped, "bytes", total);
    }

    private Map<String, Object> one(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, name, size, sha256, parent_id, kind from drv_node where id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String unique(long parentId, String name) {
        String candidate = name;
        int n = 0;
        while (true) {
            Integer hit = jdbc.queryForObject(
                    "select count(*) from drv_node where parent_id = ? and name = ? and status <> 'TRASHED'",
                    Integer.class, parentId, candidate);
            if (hit == null || hit == 0) return candidate;
            n++;
            candidate = name + " (" + n + ")";
        }
    }

    static String mimeOf(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".md") || n.endsWith(".markdown")) return "text/markdown";
        if (n.endsWith(".txt") || n.endsWith(".log")) return "text/plain";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".zip")) return "application/zip";
        if (n.endsWith(".jar")) return "application/java-archive";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        return "application/octet-stream";
    }
}
