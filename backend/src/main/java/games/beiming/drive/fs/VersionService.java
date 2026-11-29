package games.beiming.drive.fs;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 文件历史版本。
 *
 * <p><b>只负责表</b>：存档、列出版本、按上限裁剪。不碰权限、不碰节点、不碰搜索索引 ——
 * 那些是 {@link FileService} 的事。这样 {@code FileService} 可以单向依赖本类
 * （putFile 覆盖前存档），不会绕成循环依赖。
 *
 * <p><b>一条 {@code drv_version} 行 = 一份对 blob 的引用</b>。
 * {@code BlobGcService} 的引用集已经把这张表算进去了，
 * 所以只要版本记录还在，实体就不会被当孤儿清掉。
 * 反过来说：裁剪掉的行如果没人再引用，那个 blob 就交给全盘 GC 收走。
 */
@Service
public class VersionService {

    private final JdbcTemplate jdbc;

    /** 每个文件保留多少个历史版本。超出的从最老的开始删。 */
    private final int keepPerFile;

    public VersionService(JdbcTemplate jdbc,
                          @Value("${drive.versions.keep-per-file:20}") int keepPerFile) {
        this.jdbc = jdbc;
        this.keepPerFile = Math.max(1, keepPerFile);
    }

    /** 一条历史版本。{@code current=true} 表示它和文件当前内容一致（恢复过后会出现）。 */
    public record VersionView(long id, long nodeId, String sha256, long size, String mime,
                              Long savedBy, String savedByName, Instant savedAt,
                              String note, boolean current) {
    }

    /**
     * 把一份内容记进历史。调用方负责判断「值不值得记」。
     *
     * <p>为什么不在 SQL 里去重同 sha：同一个内容在两个时刻被用过，就是两条历史，
     * 用「内容相同」去重会把时间线抹平成一条，用户看不出中间被改回去过。
     * 去重放在 {@code putFile} 那一层做（新 sha == 旧 sha 说明内容压根没变，不必记）。
     */
    @Transactional
    public void archive(long nodeId, String sha256, long size, String mime,
                        Long savedBy, String note) {
        if (sha256 == null || sha256.isBlank()) return;
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "insert into drv_version(node_id,sha256,size,mime,saved_by,note) " +
                            "values (?,?,?,?,?,?)",
                    new String[]{"id"});
            ps.setLong(1, nodeId);
            ps.setString(2, sha256);
            ps.setLong(3, size);
            ps.setString(4, mime);
            if (savedBy == null) ps.setNull(5, java.sql.Types.BIGINT);
            else ps.setLong(5, savedBy);
            ps.setString(6, note);
            return ps;
        }, new GeneratedKeyHolder());
        trim(nodeId);
    }

    /**
     * 裁剪：只留最近 {@code keepPerFile} 条。
     *
     * <p>用 {@code not in (select ... order by saved_at desc limit ?)} 而不是
     * 「查出 id 列表再逐条删」：一次 SQL 干净，也不会因为并发存档多删。
     */
    @Transactional
    public void trim(long nodeId) {
        jdbc.update(
                "delete from drv_version where node_id=? and id not in (" +
                        "  select id from drv_version where node_id=? " +
                        "  order by saved_at desc, id desc limit ?)",
                nodeId, nodeId, keepPerFile);
    }

    /** 某个文件的全部历史，新的在前。「当前内容」单独标出来，前端好区分。 */
    public List<VersionView> list(long nodeId, String currentSha) {
        List<VersionView> out = new ArrayList<>();
        jdbc.query(
                "select v.id, v.node_id, v.sha256, v.size, v.mime, v.saved_by, " +
                        "       v.saved_at, v.note, u.nickname " +
                        "from drv_version v left join drv_user u on u.id = v.saved_by " +
                        "where v.node_id=? order by v.saved_at desc, v.id desc",
                rs -> {
                    String sha = rs.getString("sha256");
                    out.add(new VersionView(
                            rs.getLong("id"), rs.getLong("node_id"), sha,
                            rs.getLong("size"), rs.getString("mime"),
                            (Long) rs.getObject("saved_by"), rs.getString("nickname"),
                            rs.getTimestamp("saved_at").toInstant(),
                            rs.getString("note"),
                            Objects.equals(sha, currentSha)));
                },
                nodeId);
        return out;
    }

    /** 取单条版本（恢复时用）。不属于该文件就返回 null，调用方当 404。 */
    public VersionView find(long nodeId, long versionId) {
        List<VersionView> hit = jdbc.query(
                "select v.id, v.node_id, v.sha256, v.size, v.mime, v.saved_by, " +
                        "       v.saved_at, v.note, u.nickname " +
                        "from drv_version v left join drv_user u on u.id = v.saved_by " +
                        "where v.node_id=? and v.id=?",
                (rs, i) -> new VersionView(
                        rs.getLong("id"), rs.getLong("node_id"), rs.getString("sha256"),
                        rs.getLong("size"), rs.getString("mime"),
                        (Long) rs.getObject("saved_by"), rs.getString("nickname"),
                        rs.getTimestamp("saved_at").toInstant(),
                        rs.getString("note"), false),
                nodeId, versionId);
        return hit.isEmpty() ? null : hit.get(0);
    }

    /** 历史条数，给前端在文件行上显示「N 个历史版本」。 */
    public int count(long nodeId) {
        Integer n = jdbc.queryForObject(
                "select count(*) from drv_version where node_id=?", Integer.class, nodeId);
        return n == null ? 0 : n;
    }
}
