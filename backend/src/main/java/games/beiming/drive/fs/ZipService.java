package games.beiming.drive.fs;

import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import games.beiming.drive.storage.BlobStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 打包下载（把目录或多个文件打成 zip 流出去）。
 *
 * <p><b>为什么用 STORE（不压缩）而不是 DEFLATE</b>：
 * <ol>
 *   <li>网盘里存的多数是图片/视频/压缩包，本身已压缩，再 deflate 只烧 CPU 不省空间；</li>
 *   <li>STORE 可以直接把 blob 按块搬进 zip，不需要把条目缓冲到内存；
 *       DEFLATE 要经过压缩器，边写边算虽然也行，但 CPU 成本高得多。</li>
 * </ol>
 *
 * <p><b>为什么不设 Content-Length</b>：zip 边算边写，总长度事先不知道。
 * 用 chunked 让 Tomcat 自己分块。想算长度就得先扫一遍所有文件大小，
 * 目录大时等于把一次遍历变成两次，不值。
 *
 * <p><b>权限</b>：用当前用户身份逐层调 {@code FileService.list}，它会做 BROWSE 过滤；
 * 单个文件还要额外验 DOWNLOAD 权。所以「他看不到的文件不会被误打包」，
 * 而「他能看到但没下载权的文件」会被跳过而不是让整个包失败。
 *
 * <p><b>数量上限</b>：{@link #MAX_ENTRIES} 防止一次打包几十万文件把服务拖死。
 */
@Service
public class ZipService {

    private static final Logger log = LoggerFactory.getLogger(ZipService.class);

    /** 一次打包最多多少个条目。超出直接拒，不要边打包边发现。 */
    static final int MAX_ENTRIES = 2000;

    private final FileService files;
    private final BlobStore blobs;
    private final NodePermissionService perms;

    public ZipService(FileService files, BlobStore blobs, NodePermissionService perms) {
        this.files = files;
        this.blobs = blobs;
        this.perms = perms;
    }

    /**
     * 只做校验，不写一个字节。
     *
     * <p>为什么必须单独暴露：controller 一旦 {@code res.setStatus(200)} 并拿了
     * {@code getOutputStream()}，响应就提交了 —— 之后校验抛异常也改不回 400，
     * 客户端收到的是「200 + 空响应体」。空 ids、超上限这些本该报错的情况
     * 就变成静默的空下载，看起来像「点了没反应」。
     * 所以 controller 必须在设响应头之前先调这个方法。
     */
    public void validate(long userId, boolean admin, List<Long> nodeIds) {
        if (nodeIds == null || nodeIds.isEmpty()) {
            throw new DriveException(ErrorCode.BAD_REQUEST, "没有选中任何文件");
        }
        if (nodeIds.size() > MAX_ENTRIES) {
            throw new DriveException(ErrorCode.BAD_REQUEST,
                    "一次最多打包 " + MAX_ENTRIES + " 项，请分批下载");
        }
        // 顺带把每个 id 过一遍 byId（无权在这里就 404），
        // 免得流已经开了才发现某个文件看不见。
        for (Long id : nodeIds) {
            files.byId(userId, id);
        }
    }

    /**
     * 把给定节点打包写入 out。
     *
     * @param userId    当前用户（权限判定基准）
     * @param admin     是否管理员（走 ACL 旁路，与其它接口一致）
     * @param nodeIds   要打包的节点 id（文件或目录都可）
     * @param zipName   压缩包基名，用于决定内层前缀（单文件时不加前缀）
     */
    public void writeZip(long userId, boolean admin, List<Long> nodeIds,
                         String zipName, OutputStream out) throws IOException {
        if (nodeIds == null || nodeIds.isEmpty()) {
            throw new DriveException(ErrorCode.BAD_REQUEST, "没有选中任何文件");
        }
        if (nodeIds.size() > MAX_ENTRIES) {
            throw new DriveException(ErrorCode.BAD_REQUEST,
                    "一次最多打包 " + MAX_ENTRIES + " 项，请分批下载");
        }

        // ZipOutputStream 用 UTF-8 写文件名 —— 中文不乱码的关键。
        // （Java 的 ZipOutputStream 默认就是 UTF-8，这里显式声明意图）
        ZipOutputStream zos = new ZipOutputStream(out, java.nio.charset.StandardCharsets.UTF_8);
        zos.setMethod(ZipOutputStream.STORED);

        // 先校验全部 id 再开写 —— 一旦开始写 zip 流，再抛异常就是「客户端收到半个包」
        // 然后连接被掐断（实测会 IncompleteRead）。权限问题必须在动流之前暴露。
        java.util.List<FileService.Node> roots = new java.util.ArrayList<>();
        for (Long id : nodeIds) {
            roots.add(files.byId(userId, id));   // 顺带校验 BROWSE，无权在这里就抛
        }

        int[] count = {0};
        try {
            for (FileService.Node n : roots) {
                addNode(userId, admin, n, "", zos, count);
            }
            zos.finish();
        } finally {
            zos.flush();
        }
        log.info("打包下载完成：entry={} zip={}", count[0], zipName);
    }

    /**
     * @param parentPath 这个节点在 zip 里所处的目录路径前缀（以 "/" 结尾或为空）。
     *                   文件条目 = parentPath + 自身名；
     *                   目录则把自己的名字接上去，作为子项的 parentPath。
     *                   这样「文件夹打包总是保留自己的名字」，和资源管理器/所有主流网盘一致。
     */
    private void addNode(long userId, boolean admin, FileService.Node n, String parentPath,
                         ZipOutputStream zos, int[] count) throws IOException {
        if (n.isDir()) {
            // 目录内递归。list 已按当前用户权限过滤，无权看的子项不会出现在结果里。
            List<FileService.Node> children = files.list(userId, n.id());
            String childPath = parentPath + n.name() + "/";
            for (FileService.Node c : children) {
                addNode(userId, admin, c, childPath, zos, count);
            }
            return;
        }

        if (n.sha256() == null) return;

        // 单个文件要 DOWNLOAD 权。没权就跳过 —— 让整个包失败对用户更糟
        // （用户可能只是勾了一个自己没有下载权的东西）。
        if (!perms.can(userId, n.id(), NodePermissionService.Right.DOWNLOAD, admin)) {
            log.debug("打包跳过无下载权的文件 id={} name={}", n.id(), n.name());
            return;
        }
        if (count[0] >= MAX_ENTRIES) {
            throw new DriveException(ErrorCode.BAD_REQUEST,
                    "条目过多（超过 " + MAX_ENTRIES + "），请分批下载");
        }

        String entryName = safeName(parentPath + n.name());
        long size = blobs.sizeOf(n.sha256());
        // STORED 条目必须显式给 size 和 crc —— 这是 Java ZipOutputStream 的硬要求，
        // 不给会抛 ZipException: STORED entry missing size, compressed size, or crc-32
        ZipEntry e = new ZipEntry(entryName);
        e.setMethod(ZipEntry.STORED);
        e.setSize(size);
        e.setCompressedSize(size);
        e.setCrc(crc32(n.sha256()));
        zos.putNextEntry(e);
        try (FileChannel ch = blobs.openChannel(n.sha256())) {
            ByteBuffer buf = ByteBuffer.allocate(256 * 1024);
            long left = size;
            while (left > 0) {
                buf.clear();
                buf.limit((int) Math.min(buf.capacity(), left));
                int r = ch.read(buf);
                if (r <= 0) break;
                zos.write(buf.array(), 0, r);
                left -= r;
            }
        }
        zos.closeEntry();
        count[0]++;
    }

    /**
     * CRC32 必须提前算（STORED 模式要求）。
     * 这里读一遍 blob 算 CRC —— 代价是每个文件多读一次磁盘。
     * 备选方案是缓存 sha256→crc32 到表里，但当前数据量（几十 MB）不值得，
     * 数据量上来后再考虑加一列。
     */
    private long crc32(String sha256) throws IOException {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        try (FileChannel ch = blobs.openChannel(sha256)) {
            ByteBuffer buf = ByteBuffer.allocate(256 * 1024);
            while (ch.read(buf) > 0) {
                buf.flip();
                crc.update(buf);
                buf.clear();
            }
        }
        return crc.getValue();
    }

    /** zip 内路径：去掉会让解压器越界的成分。 */
    private static String safeName(String name) {
        String s = name.replace('\\', '/');
        while (s.startsWith("/")) s = s.substring(1);
        // zip-slip 防护：不允许 .. 段
        if (s.contains("..")) s = s.replace("..", "__");
        return s.isEmpty() ? "unnamed" : s;
    }
}