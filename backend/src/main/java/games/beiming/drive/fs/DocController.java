package games.beiming.drive.fs;

import games.beiming.drive.auth.CurrentUser;
import games.beiming.drive.common.ApiResponse;
import org.springframework.web.bind.annotation.*;

/**
 * 文档库接口。
 *
 * <p>只有两个端点，刻意保持窄：
 * <ul>
 *   <li>{@code GET /docs/tree} 取整棵树（左栏）</li>
 *   <li>正文直接用已有的 {@code /api/v1/files/{id}/preview} —— 它已经做了
 *       PREVIEW 权限校验、Range、MIME 白名单，md 和图片都在白名单里。
 *       另开一个「读 md 正文」的接口等于把同一套权限和流式逻辑再抄一遍，
 *       抄漏一处就是越权。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/docs")
public class DocController {

    private final CurrentUser currentUser;
    private final DocTreeService docTree;

    public DocController(CurrentUser currentUser, DocTreeService docTree) {
        this.currentUser = currentUser;
        this.docTree = docTree;
    }

    /** 树的根：默认找「文档库」目录；也可以显式传 rootId 看任意目录下的文档。 */
    @GetMapping("/tree")
    public ApiResponse<DocTreeService.TreeNode> tree(@RequestParam(required = false) Long rootId) {
        CurrentUser.Auth who = currentUser.require();
        long root = rootId != null ? rootId : docTree.docRootOf(who.userId());
        if (root < 0) {
            // 返回 null 让前端显示「没有文档库」引导，而不是 404 —— 404 会被当成故障
            return ApiResponse.ok(null);
        }
        return ApiResponse.ok(docTree.tree(who.userId(), root,
                NodePermissionService.bypass(who.role())));
    }
}
