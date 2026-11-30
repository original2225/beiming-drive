package games.beiming.drive.remote;

import games.beiming.drive.auth.CurrentUser;
import games.beiming.drive.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/remote")
public class RemoteController {

    private final RemoteDownloadService service;
    private final CurrentUser currentUser;

    public RemoteController(RemoteDownloadService service, CurrentUser currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    public record CreateReq(@NotBlank String url,
                            @Size(max = 255) String filename,
                            Long targetParentId,
                            Integer workers) {
    }

    /**
     * 建任务 = 入队。**不再**在这里 start()：
     * 什么时候真的开跑由 {@code RemoteScheduler} 按全局并发上限决定。
     * 用户看到的状态会是「排队中」，轮到它才变「下载中」。
     */
    @PostMapping("/jobs")
    public ApiResponse<RemoteDownloadService.Job> create(@Valid @RequestBody CreateReq req) {
        long uid = currentUser.require().userId();
        return ApiResponse.ok(service.create(uid, req.url(), req.filename(),
                req.targetParentId(), req.workers()));
    }

    /** 队列概览：前端拿它显示「排队中 N 个 / 并发上限 M」。 */
    public record QueueInfo(int running, int pending, int maxConcurrent) {
    }

    @GetMapping("/queue")
    public ApiResponse<QueueInfo> queue(@org.springframework.beans.factory.annotation.Value(
            "${drive.remote.max-concurrent:2}") int maxConcurrent) {
        long uid = currentUser.require().userId();
        int running = 0, pending = 0;
        for (RemoteDownloadService.Job j : service.list(uid)) {
            if ("RUNNING".equals(j.status())) running++;
            else if ("PENDING".equals(j.status())) pending++;
        }
        return ApiResponse.ok(new QueueInfo(running, pending, maxConcurrent));
    }

    @GetMapping("/jobs")
    public ApiResponse<List<RemoteDownloadService.Job>> list() {
        return ApiResponse.ok(service.list(currentUser.require().userId()));
    }

    @GetMapping("/jobs/{id}")
    public ApiResponse<RemoteDownloadService.Job> one(@PathVariable String id) {
        return ApiResponse.ok(service.byId(currentUser.require().userId(), id));
    }

    @PostMapping("/jobs/{id}/cancel")
    public ApiResponse<Void> cancel(@PathVariable String id) {
        service.cancel(currentUser.require().userId(), id);
        return ApiResponse.ok(null);
    }

    /** 删除任务记录。只允许删已结束的（DONE/FAILED/CANCELED），运行中的必须先 cancel。
     *  没有这个接口的话，失败的任务会永远堆在列表里清不掉。 */
    @DeleteMapping("/jobs/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
        service.delete(currentUser.require().userId(), id);
        return ApiResponse.ok(null);
    }
}