package games.beiming.drive.fs;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 文档库目录树。
 *
 * <p>为什么不复用 {@link FileService#list} 一层层往下爬：那是 N+1 次请求，
 * 每次进目录都得重新等待，而且前端要先点开文件夹才知道里面有没有东西。
 * 文档库是「连续读」的场景（左树右正文），一次取回整棵树，点哪个都是瞬时的。
 *
 * <p>为什么不按 path 前缀查：路径会随改名/移动变化，而且共享树里
 * {@code path} 是「谁拥有谁算」的，用 id 关系递归才和权限模型一致。
 * SQL 用递归 CTE 一次查完，不写 Java 递归（那样每层一次查询，深度越深越慢）。
 */
@Service
public class DocTreeService {

    /** 只认这些扩展名 —— 文档库只列「能读的东西」，别把整个网盘搬进来。 */
    private static final Set<String> DOC_EXT =
            Set.of("md", "markdown", "txt", "pdf", "html", "htm");

    private final JdbcTemplate jdbc;
    private final FileService files;
    private final NodePermissionService perms;

    public DocTreeService(JdbcTemplate jdbc, FileService files, NodePermissionService perms) {
        this.jdbc = jdbc;
        this.files = files;
        this.perms = perms;
    }

    /** 树节点。children 为空表示叶子（文件），非空表示目录。 */
    public record TreeNode(long id, String name, String kind, String mime,
                           long size, Instant updatedAt, List<TreeNode> children) {}

    /** 一个目录下能读的文档统计，给前端显示「3 篇文档」而不是让它自己数。 */
    public record DocCount(int dirs, int docs) {}

    /**
     * 从 rootId 开始取整棵子树。
     *
     * <p>权限口径：先要求对 rootId 有 BROWSE，然后整棵子树的可见性用一次
     * {@code effectiveBatch} 判定 —— 逐个节点 require 会是几百次查询。
     */
    public TreeNode tree(long userId, long rootId, boolean admin) {
        perms.require(userId, rootId, NodePermissionService.Right.BROWSE, admin);
        FileService.Node root = files.byId(userId, rootId);
        if (!root.isDir()) {
            // 传了个文件进来：退化成「这棵树只有一个节点」，别报错。
            return new TreeNode(root.id(), root.name(), root.kind(), root.mime(),
                    root.size(), root.updatedAt(), List.of());
        }

        // 递归 CTE 一次拿全子树。depth 只是防环（理论上不该有环，但脏数据会害死查询）
        List<FileService.Node> all = jdbc.query("""
                with recursive sub as (
                    select *, 0 as depth from drv_node where parent_id = ?
                      and status <> 'TRASHED'
                    union all
                    select n.*, s.depth + 1 from drv_node n
                      join sub s on n.parent_id = s.id
                     where n.status <> 'TRASHED' and s.depth < 32
                )
                select * from sub order by kind desc, name
                """, FileService.MAPPER, rootId);

        if (all.isEmpty()) {
            return new TreeNode(root.id(), root.name(), root.kind(), root.mime(),
                    root.size(), root.updatedAt(), List.of());
        }

        // 权限一次性批量判：没有 BROWSE 的目录整支砍掉（子节点就算有权也够不着）
        Map<Long, NodePermissionService.Perm> ok = admin ? Map.of()
                : perms.effectiveBatch(userId, all.stream().map(FileService.Node::id).toList(), false);
        Set<Long> visible = all.stream()
                .filter(n -> admin || ok.getOrDefault(n.id(), NodePermissionService.Perm.NONE).browse())
                .map(FileService.Node::id)
                .collect(Collectors.toSet());

        // 按 parent 分组，自底向上拼树
        Map<Long, List<FileService.Node>> byParent = new LinkedHashMap<>();
        for (FileService.Node n : all) {
            if (!visible.contains(n.id())) continue;
            if (isDoc(n) || n.isDir()) {
                byParent.computeIfAbsent(n.parentId() == null ? -1L : n.parentId(),
                        k -> new ArrayList<>()).add(n);
            }
        }
        return new TreeNode(root.id(), root.name(), root.kind(), root.mime(),
                root.size(), root.updatedAt(), build(byParent, rootId));
    }

    private List<TreeNode> build(Map<Long, List<FileService.Node>> byParent, long pid) {
        List<FileService.Node> kids = byParent.getOrDefault(pid, List.of());
        List<TreeNode> out = new ArrayList<>(kids.size());
        for (FileService.Node n : kids) {
            List<TreeNode> children = n.isDir() ? build(byParent, n.id()) : List.of();
            // 空目录不显示：文档库里放个空壳目录只会让人点进去发现没东西
            if (n.isDir() && children.isEmpty()) continue;
            out.add(new TreeNode(n.id(), n.name(), n.kind(), n.mime(), n.size(), n.updatedAt(), children));
        }
        // 目录在前、文件在后，各自按名字排 —— 和 Files 列表口径一致
        out.sort((a, b) -> {
            boolean da = "dir".equals(a.kind()), db = "dir".equals(b.kind());
            if (da != db) return da ? -1 : 1;
            return a.name().compareToIgnoreCase(b.name());
        });
        return out;
    }

    /**
     * 找「文档库」根目录。
     *
     * <p>不写死层数：实际布局是 根(69) → 花蝉(1) → 文档库(6)，深两层；用户也可能
     * 直接放在根目录下。从用户根目录往下搜到第 3 层，按 文档库 &gt; 文档 优先，
     * 再按层级浅的优先 —— 越靠近根越像「总入口」。
     *
     * <p>找不到返回 -1，前端据此提示「还没有文档库目录」，而不是给个空白页。
     */
    public long docRootOf(long userId) {
        List<Long> ids = jdbc.queryForList("""
                with recursive down as (
                    select id, 0 as depth from drv_node
                     where parent_id is null and owner_id = ? and kind = 'dir'
                    union all
                    select n.id, d.depth + 1 from drv_node n
                      join down d on n.parent_id = d.id
                     where n.kind = 'dir' and n.status <> 'TRASHED' and d.depth < 3
                )
                select n.id
                  from drv_node n join down d on n.id = d.id
                 where d.depth > 0 and n.status <> 'TRASHED'
                   and (n.name = '文档库' or n.name = '文档')
                 order by case n.name when '文档库' then 0 else 1 end, d.depth
                 limit 1
                """, Long.class, userId);
        return ids.isEmpty() ? -1 : ids.get(0);
    }

    /** 文档 = 扩展名在白名单里的文件。 */
    public static boolean isDoc(FileService.Node n) {
        if (n.isDir()) return false;
        String name = n.name() == null ? "" : n.name().toLowerCase();
        int dot = name.lastIndexOf('.');
        return dot > 0 && DOC_EXT.contains(name.substring(dot + 1));
    }
}
