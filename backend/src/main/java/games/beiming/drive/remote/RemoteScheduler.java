package games.beiming.drive.remote;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 远程下载的全局调度器。
 *
 * <p><b>为什么需要它</b>：{@link RemoteDownloadService} 原本是「建完任务立刻 start()」，
 * 没有全局上限 —— 连贴 20 个链接就是 20 个任务同时跑，每个任务自己还开 8~32 路分片，
 * 带宽和文件句柄都会被吃穿。调度器把「想跑」和「真的在跑」拆开：
 * 建任务是入队，这里是唯一的放行口。
 *
 * <p><b>轮询间隔为什么是 2 秒</b>：太密（200ms）会在没任务时白刷数据库；
 * 太疏（30 秒）用户点完「开始下载」要干等。2 秒是「人感觉不到延迟、
 * 空跑时每小时 1800 次轻查询」的折中。查询带 {@code (status, next_run_at)} 索引，代价很小。
 *
 * <p><b>为什么用 {@code @Scheduled} 而不是自建线程</b>：项目已有
 * {@code @EnableScheduling}（见 DriveApplication / TrashCleanupJob），沿用它就不用管
 * 线程池生命周期和优雅停机。
 */
@Component
public class RemoteScheduler {

    private static final Logger log = LoggerFactory.getLogger(RemoteScheduler.class);

    private final RemoteDownloadService service;
    private final boolean enabled;
    private final int maxConcurrent;
    /** 超过这么多分钟还在 RUNNING 就认定是僵尸。默认 3 小时，
     *  比单文件下载的最长超时（2 小时）留了余量。 */
    private final long staleMinutes;

    /** 执行任务的线程池。和下载内核内部的「分片线程池」是两层：
     *  这层管「同时有几个任务」，内层管「一个任务用几路」。
     *  上限设成 maxConcurrent 的 2 倍，留出余量给瞬时波动。 */
    private final ExecutorService workers;

    /** 本进程当前派出去的任务数。只用于避免重复派发同一个 job，
     *  「能不能再开一个」的判断仍以数据库的 RUNNING 计数为准。 */
    private final AtomicInteger inflight = new AtomicInteger();

    public RemoteScheduler(RemoteDownloadService service,
                           @Value("${drive.remote.scheduler-enabled:true}") boolean enabled,
                           @Value("${drive.remote.max-concurrent:2}") int maxConcurrent,
                           @Value("${drive.remote.stale-minutes:180}") long staleMinutes) {
        this.service = service;
        this.enabled = enabled;
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.staleMinutes = Math.max(1, staleMinutes);
        this.workers = Executors.newFixedThreadPool(this.maxConcurrent * 2, r -> {
            Thread t = new Thread(r, "remote-scheduler");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 启动后先收敛再开调度。
     *
     * <p>顺序很重要：如果先跑 {@link #tick()}，那些「库里写着 RUNNING、其实没人跑」
     * 的行会被当成在跑，占满并发名额，队列就一直不动。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled) {
            log.info("远程下载调度器已关闭（drive.remote.scheduler-enabled=false）");
            return;
        }
        int recovered = service.recoverInterrupted();
        log.info("远程下载调度器启动：并发上限 {}，收回 {} 个中断任务", maxConcurrent, recovered);
    }

    /**
     * 每 2 秒补位一次：只要在跑的数没到上限，就继续从队列里取。
     *
     * <p>用 while 而不是「每次 tick 只取一个」：上限是 2、队列里有 5 个时，
     * 一次 tick 就能把 2 个名额填满，不用等 4 秒。
     */
    @Scheduled(fixedDelayString = "${drive.remote.poll-millis:2000}")
    public void tick() {
        if (!enabled) return;
        try {
            while (service.countRunning() < maxConcurrent) {
                Optional<RemoteDownloadService.Job> claimed = service.claimNext();
                if (claimed.isEmpty()) break;
                RemoteDownloadService.Job job = claimed.get();
                inflight.incrementAndGet();
                workers.submit(() -> {
                    try {
                        service.runClaimed(job);
                    } catch (Exception e) {
                        // runClaimed 内部已经处理了业务异常，这里是兜底：
                        // 万一它自己抛了，别让异常吞掉线程、也别让任务永远 RUNNING
                        log.error("调度执行任务 {} 时发生未捕获异常", job.id(), e);
                    } finally {
                        inflight.decrementAndGet();
                    }
                });
            }
        } catch (Exception e) {
            // 数据库瞬断时不能让定时任务把自己停掉（Spring 会停掉抛异常的 @Scheduled）
            log.warn("调度 tick 异常，下一轮继续", e);
        }
    }

    /** 每 10 分钟收一次僵尸任务。和补位分开，避免下载失败时把重试逻辑搅在一起。 */
    @Scheduled(fixedDelayString = "${drive.remote.reap-millis:600000}")
    public void reap() {
        if (!enabled) return;
        try {
            service.reapStale(staleMinutes);
        } catch (Exception e) {
            log.warn("僵尸任务收割异常", e);
        }
    }
}
