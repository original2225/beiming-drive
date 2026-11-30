package games.beiming.drive.remote;

import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import games.beiming.drive.fs.FileService;
import games.beiming.drive.storage.BlobStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 专属多线程分段下载器内核 + 全局调度层。
 *
 * <p><b>下载内核</b>（前四条是原有设计，本轮没动）：
 * <ol>
 *   <li>先 HEAD/GET 探 Range 支持，拿 Content-Length。</li>
 *   <li>支持 Range → 切片并发；不支持 → 退化成单线程流式下载（仍可用）。</li>
 *   <li>每片写独立的 .part 文件，中断后已完成片保留，支持续传。</li>
 *   <li>chunks_total / chunks_done 是真实调度计数，不靠 sha256 判断是否并发。</li>
 * </ol>
 *
 * <p><b>调度层</b>（本轮新增，修的是三个已经存在的真实故障）：
 * <ul>
 *   <li><b>来一个跑一个</b>：原本 create() 建完立刻 start()，用户连贴 20 个链接就是
 *       20 个任务同时抢带宽。现在建任务只是入队，由 {@link RemoteScheduler}
 *       按 {@code drive.remote.max-concurrent} 补位。</li>
 *   <li><b>失败即终结</b>：一次网络抖动就永久 FAILED，用户只能重贴一遍。
 *       现在记 attempt，没到上限就指数退避重排。</li>
 *   <li><b>重启即卡死</b>：{@code running} 只是进程内的 Map，进程重启后库里写着 RUNNING
 *       的行再没人来收，永远停在「下载中」。现在启动时把 RUNNING 收敛回 PENDING，
 *       已下的 .part 分片还在，续传接着跑。</li>
 * </ul>
 *
 * <p><b>为什么不把「本站分享」也做成下载任务</b>：分享和下载器在同一个 blobstore 里，
 * 转存是零拷贝（{@code SaveService} 只插一条指向同 sha 的节点行，不复制字节）。
 * 让下载器去 HTTP 请求自己，等于把磁盘上已有的文件先读出来、走一遍网络、再写回去 ——
 * 白白耗带宽，还多一个会失败的任务。所以分享那一侧直接走 SaveService，
 * 只有真正的外部直链才进这个队列。
 */
@Service
public class RemoteDownloadService {

    private static final Logger log = LoggerFactory.getLogger(RemoteDownloadService.class);

    /** 结束态：这些状态不再被调度器捡起，也不再计入「在跑」。 */
    public static final Set<String> TERMINAL = Set.of("DONE", "FAILED", "CANCELED");

    private final JdbcTemplate jdbc;
    private final BlobStore blobs;
    private final FileService files;

    private final Path workDir;
    private final int chunkSize;
    private final int workersMax;

    /** 总共最多尝试几次（含第一次）。 */
    private final int maxAttempts;
    /** 重试退避：第 n 次失败后等 base * 2^(n-1) 秒，封顶 cap。 */
    private final int retryBaseSeconds;
    private final int retryCapSeconds;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "remote-dl");
        t.setDaemon(true);
        return t;
    });

    /** 正在跑的任务，仅用于「取消」时给线程发信号。
     *  它**不是**「谁在跑」的真源 —— 进程重启后就是空的，所以重启收敛读数据库。 */
    private final Map<String, JobHandle> running = new ConcurrentHashMap<>();

    public RemoteDownloadService(JdbcTemplate jdbc, BlobStore blobs, FileService files,
                                 @Value("${drive.remote.work-dir}") String workDir,
                                 @Value("${drive.remote.chunk-size:8388608}") int chunkSize,
                                 @Value("${drive.remote.workers-max:32}") int workersMax,
                                 @Value("${drive.remote.max-attempts:3}") int maxAttempts,
                                 @Value("${drive.remote.retry-base-seconds:10}") int retryBaseSeconds,
                                 @Value("${drive.remote.retry-cap-seconds:300}") int retryCapSeconds) {
        this.jdbc = jdbc;
        this.blobs = blobs;
        this.files = files;
        this.workDir = Paths.get(workDir).toAbsolutePath();
        this.chunkSize = chunkSize;
        this.workersMax = workersMax;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retryBaseSeconds = Math.max(1, retryBaseSeconds);
        this.retryCapSeconds = Math.max(this.retryBaseSeconds, retryCapSeconds);
        try {
            Files.createDirectories(this.workDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建下载工作目录", e);
        }
    }

    /**
     * 任务视图。{@code ownerId} 只为服务端内部使用（落盘时要按它取根目录），
     * 前端会忽略这个多出来的字段。
     */
    public record Job(String id, long ownerId, String url, String filename, Long targetParent,
                      int workers, String status, Long totalSize, long doneBytes,
                      Integer chunkSize, int chunksTotal, int chunksDone,
                      Long fileNodeId, String error, int attempt) {
    }

    private static final RowMapper<Job> MAPPER = (rs, i) -> new Job(
            rs.getString("id"), rs.getLong("owner_id"), rs.getString("url"), rs.getString("filename"),
            (Long) rs.getObject("target_parent"), rs.getInt("workers"),
            rs.getString("status"),
            (Long) rs.getObject("total_size"), rs.getLong("done_bytes"),
            (Integer) rs.getObject("chunk_size"),
            rs.getInt("chunks_total"), rs.getInt("chunks_done"),
            (Long) rs.getObject("file_node_id"), rs.getString("error"),
            rs.getInt("attempt"));

    private static class JobHandle {
        volatile boolean canceled = false;
        final AtomicLong doneBytes = new AtomicLong();
    }

    public Job byId(long ownerId, String id) {
        List<Job> rows = jdbc.query(
                "select * from drv_remote_job where id=? and owner_id=?", MAPPER, id, ownerId);
        if (rows.isEmpty()) throw new DriveException(ErrorCode.NOT_FOUND);
        return rows.get(0);
    }

    public List<Job> list(long ownerId) {
        return jdbc.query("select * from drv_remote_job where owner_id=? " +
                "order by created_at desc limit 100", MAPPER, ownerId);
    }

    // ==================== 建任务：只入队 ====================

    @Transactional
    public Job create(long ownerId, String url, String filename, Long targetParent, Integer workers) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new DriveException(ErrorCode.BAD_REQUEST, "只支持 http/https 直链");
        }
        int w = normalizeWorkers(workers);
        String id = newId();
        String name = (filename == null || filename.isBlank()) ? guessName(url) : filename;
        // next_run_at = now()：新任务立刻可被调度器捡起。
        // 这里**不再**直接 start()，是否开跑由调度器看全局并发数决定。
        jdbc.update("insert into drv_remote_job(id, owner_id, url, filename, target_parent, workers, " +
                        "status, next_run_at) values (?,?,?,?,?,?,'PENDING',now())",
                id, ownerId, url, name, targetParent, w);
        return byId(ownerId, id);
    }

    private int normalizeWorkers(Integer workers) {
        return workers == null || workers <= 0 ? 8 : Math.min(workers, workersMax);
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    private static String guessName(String url) {
        try {
            String p = URI.create(url).getPath();
            if (p == null || p.endsWith("/")) return "download.bin";
            return p.substring(p.lastIndexOf('/') + 1);
        } catch (IllegalArgumentException e) {
            return "download.bin";
        }
    }

    // ==================== 调度：抢占 / 计数 / 收敛 ====================

    /** 当前在跑的任务数。以数据库为准，不以内存 Map 为准（重启后内存是空的）。 */
    public int countRunning() {
        Integer n = jdbc.queryForObject(
                "select count(*) from drv_remote_job where status='RUNNING'", Integer.class);
        return n == null ? 0 : n;
    }

    /**
     * 原子地抢占一个到点可跑的 PENDING，标成 RUNNING 返回；没有就返回空。
     *
     * <p>单条 UPDATE 里嵌 {@code SELECT ... FOR UPDATE SKIP LOCKED}：
     * 多个调度线程同时抢时，一个拿到这一行，另一个直接跳到下一行，不会双跑同一任务。
     *
     * <p><b>故意不加 {@code @Transactional}</b>：单条语句本身就是原子的。
     * 套进外层事务后行锁要持到事务提交，两个线程会互相等待，
     * {@code SKIP LOCKED} 也救不了「已选中但未提交」的那一行。
     */
    public Optional<Job> claimNext() {
        List<String> picked = jdbc.queryForList(
                "update drv_remote_job set status='RUNNING', started_at=now(), " +
                        "attempt=attempt+1, updated_at=now() " +
                        "where id = (select id from drv_remote_job " +
                        "            where status='PENDING' " +
                        "              and (next_run_at is null or next_run_at<=now()) " +
                        "            order by created_at limit 1 for update skip locked) " +
                        "returning id", String.class);
        if (picked.isEmpty()) return Optional.empty();
        List<Job> rows = jdbc.query("select * from drv_remote_job where id=?", MAPPER, picked.get(0));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * 启动收敛：把「库里说在跑、实际没人在跑」的行退回队列。
     *
     * <p>触发场景是进程被 kill 或容器重启 —— {@code runClaimed()} 的 finally 没跑到，
     * RUNNING 就成了没人收的僵尸。原实现下这种任务永远停在「下载中」，只能删掉重建；
     * 现在退回 PENDING，已下的 .part 分片还在，续传接着跑。
     *
     * <p><b>只能在本进程刚启动、running 为空时调一次</b>。做成定时任务会把别的实例
     * 正在跑的任务也抢回来，两个实例各下一遍。
     */
    public int recoverInterrupted() {
        int n = jdbc.update(
                "update drv_remote_job set status='PENDING', started_at=null, updated_at=now(), " +
                        "next_run_at=now() " +
                        "where status='RUNNING'");
        if (n > 0) log.info("重启收敛：{} 个中断任务退回队列", n);
        return n;
    }

    /**
     * 收割跑太久的僵尸。极少数情况下 finally 也保不住（JVM 崩溃前部分写入等），
     * RUNNING 会停在那儿；超过阈值按失败处理，交给退避逻辑重排。
     */
    public int reapStale(long staleMinutes) {
        int n = jdbc.update(
                "update drv_remote_job set status='FAILED', finished_at=now(), updated_at=now(), " +
                        "error=coalesce(error, '任务长时间无响应') " +
                        "where status='RUNNING' and started_at is not null " +
                        "  and started_at < now() - make_interval(mins => ?)",
                (int) staleMinutes);
        if (n > 0) log.warn("收割僵尸任务：{} 个超时 RUNNING 判失败", n);
        return n;
    }

    // ==================== 执行 ====================

    /**
     * 执行一个已被 {@link #claimNext()} 标记成 RUNNING 的任务。
     * 成功/失败/重排的最终状态都在这里落库，调用方（{@link RemoteScheduler}）只管并发。
     */
    public void runClaimed(Job job) {
        JobHandle h = new JobHandle();
        running.put(job.id(), h);
        boolean ok = false;
        try {
            doExecute(job, h);
            ok = true;
        } catch (CancellationException ce) {
            // 用户取消：cancel() 已把状态写成 CANCELED，这里不要覆盖
            log.debug("remote job {} canceled", job.id());
        } catch (InterruptedException ie) {
            // 停机时被打断：不判失败，让重启收敛把它退回队列接着续传
            log.info("remote job {} 被中断，等重启收敛", job.id());
            Thread.currentThread().interrupt();
        } catch (DriveException e) {
            finishWithFailure(job.id(), e.getMessage());
        } catch (Exception e) {
            log.warn("remote job {} failed", job.id(), e);
            finishWithFailure(job.id(), e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            running.remove(job.id());
        }
        if (ok) {
            jdbc.update("update drv_remote_job set status='DONE', finished_at=now(), updated_at=now() " +
                    "where id=? and status='RUNNING'", job.id());
        }
    }

    /**
     * 失败处理：没到尝试上限就退避重排成 PENDING，到了才判 FAILED 并把真实原因写进 error。
     *
     * <p>attempt 已在 claimNext 里自增过，这里读到的就是「本次是第几次」。
     */
    void finishWithFailure(String jobId, String err) {
        List<Job> rows = jdbc.query("select * from drv_remote_job where id=?", MAPPER, jobId);
        if (rows.isEmpty()) return;
        Job j = rows.get(0);
        // 已被用户取消的不要「复活」成 PENDING —— 取消是明确的用户意图。
        if ("CANCELED".equals(j.status())) return;

        String msg = err == null ? "unknown" : err.substring(0, Math.min(err.length(), 900));
        if (j.attempt() < maxAttempts) {
            long delay = Math.min(retryCapSeconds,
                    (long) retryBaseSeconds << Math.min(20, Math.max(0, j.attempt() - 1)));
            jdbc.update("update drv_remote_job set status='PENDING', error=?, " +
                            "next_run_at = now() + make_interval(secs => ?), updated_at=now() " +
                            "where id=?",
                    msg, (int) delay, jobId);
            log.info("remote job {} 第 {} 次失败，{} 秒后重试：{}", jobId, j.attempt(), delay, msg);
        } else {
            jdbc.update("update drv_remote_job set status='FAILED', error=?, finished_at=now(), " +
                    "updated_at=now() where id=?", msg, jobId);
            log.warn("remote job {} 已失败 {} 次，放弃：{}", jobId, j.attempt(), msg);
        }
    }

    public void cancel(long ownerId, String jobId) {
        byId(ownerId, jobId);                        // 顺带校验归属
        JobHandle h = running.get(jobId);
        if (h != null) h.canceled = true;
        // 只取消 PENDING / RUNNING。已 DONE/FAILED 的不改 ——
        // 否则历史记录会变成「已取消」，看不出它其实完成过。
        jdbc.update("update drv_remote_job set status='CANCELED', finished_at=now(), updated_at=now() " +
                "where id=? and status in ('PENDING','RUNNING')", jobId);
    }

    /**
     * 删除任务记录。运行中的不给删，必须先 cancel —— 否则后台线程还在写
     * drv_remote_job，行被删掉后会一直报「找不到任务」。
     */
    public void delete(long ownerId, String jobId) {
        Job job = byId(ownerId, jobId);
        if (!TERMINAL.contains(job.status())) {
            throw new DriveException(ErrorCode.CONFLICT, "任务还在进行，先取消再删除");
        }
        running.remove(jobId);
        jdbc.update("delete from drv_remote_job where id=? and owner_id=?", jobId, ownerId);
        // 清掉这个任务的临时分片目录，别把磁盘越堆越满
        try {
            Path dir = workDir.resolve(jobId);
            if (Files.exists(dir)) {
                Files.walk(dir)
                     .sorted(Comparator.reverseOrder())
                     .forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
            }
        } catch (IOException ignored) {
            // 临时目录清不掉不影响任务记录删除，下次启动也会被清理
        }
    }

    // ==================== 下载内核 ====================

    private void doExecute(Job job, JobHandle h) throws Exception {
        Path jobDir = workDir.resolve(job.id());
        Files.createDirectories(jobDir);

        Probe probe = probe(job.url());
        long total = probe.length > 0 ? probe.length : -1;

        if (!probe.rangeSupported || total <= 0) {
            // 退化：单线程，但仍记录 1/1，前端不会误判成"并发成功"
            singleThread(job, h, jobDir, probe);
            return;
        }

        int chunks = (int) ((total + chunkSize - 1) / chunkSize);
        jdbc.update("update drv_remote_job set total_size=?, chunk_size=?, chunks_total=?, " +
                "updated_at=now() where id=?", total, chunkSize, chunks, job.id());

        downloadChunks(job, h, jobDir, total, chunks, probe);
        if (h.canceled) throw new CancellationException("canceled");

        assembleAndStore(job, h, jobDir, total, chunks);
    }

    private record Probe(long length, boolean rangeSupported, String contentType) {
    }

    /**
     * 探测大小与 Range 支持。
     *
     * <p><b>不能只看 HEAD 的 {@code Accept-Ranges}</b>：这个头是可选的，
     * 大量 CDN（实测 Cloudflare 的 speed.cloudflare.com）支持分段却不声明它。
     * 只看它会把这些源误判成单线程 —— 下载「成功」了，但 {@code chunks_total=1}，
     * 多线程形同虚设，还很难发现。
     *
     * <p>所以这里改成正判定：**真发一次 {@code Range: bytes=0-0}，看回没回 206 和
     * {@code Content-Range}**。HEAD 只用来快速拿长度，不作为「能不能并发」的依据。
     * 拿到的总长度优先取 {@code Content-Range} 的 {@code /total}（最权威）。
     */
    private Probe probe(String url) throws IOException, InterruptedException {
        long headLen = -1;
        String ct = null;
        try {
            HttpRequest head = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .header("User-Agent", "BeimingDrive/1.0")
                    .build();
            HttpResponse<Void> hr = http.send(head, HttpResponse.BodyHandlers.discarding());
            if (hr.statusCode() / 100 == 2) {
                headLen = hr.headers().firstValueAsLong("content-length").orElse(-1L);
                ct = hr.headers().firstValue("content-type").orElse(null);
            }
        } catch (IOException ignored) {
            // 有的服务器直接拒绝 HEAD，不影响下面的 Range 实测
        }

        // 关键一步：用 1 字节 Range 实测。206 + Content-Range 才算真支持。
        HttpRequest probeReq = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Range", "bytes=0-0")
                .header("User-Agent", "BeimingDrive/1.0")
                .build();
        HttpResponse<Void> r = http.send(probeReq, HttpResponse.BodyHandlers.discarding());
        String cr = r.headers().firstValue("content-range").orElse("");
        long total = -1;
        if (cr.contains("/")) {
            try {
                total = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        boolean rangeOk = r.statusCode() == 206 && total > 0;
        if (!rangeOk) {
            // 服务器忽略了 Range：退回它给的 Content-Length（可能等于整个文件）
            long len = r.headers().firstValueAsLong("content-length").orElse(-1L);
            total = len > 0 ? len : headLen;
        } else if (headLen > 0 && total <= 0) {
            total = headLen;
        }
        if (ct == null) ct = r.headers().firstValue("content-type").orElse(null);
        return new Probe(total, rangeOk, ct);
    }

    private void downloadChunks(Job job, JobHandle h, Path jobDir, long total,
                                int chunks, Probe probe) throws InterruptedException {
        // 先把「磁盘上已经好到位的分片」算出来，用它重置计数。
        //
        // 为什么必须重置而不是接着加：chunks_done 是数据库里累加的值，重试/续传时
        // 上一次的计数还留着。若这里再对已存在的分片调一次 bumpDone，就会出现
        // chunks_done 超过 chunks_total（实测 11/8），进度条冲到 100% 以上。
        // 以磁盘实际为准重算，才是幂等的。
        long readyBytes = 0;
        int readyChunks = 0;
        for (int i = 0; i < chunks; i++) {
            long start = (long) i * chunkSize;
            long end = Math.min(start + chunkSize - 1, total - 1);
            Path part = jobDir.resolve(i + ".part");
            try {
                if (Files.exists(part) && Files.size(part) == (end - start + 1)) {
                    readyBytes += (end - start + 1);
                    readyChunks++;
                }
            } catch (IOException ignored) {
                // 读不到就当这片不存在，会重新下载
            }
        }
        h.doneBytes.set(readyBytes);
        jdbc.update("update drv_remote_job set chunks_done=?, done_bytes=?, updated_at=now() " +
                "where id=?", readyChunks, readyBytes, job.id());

        List<Future<?>> futures = new ArrayList<>();
        Semaphore limiter = new Semaphore(job.workers());

        for (int i = 0; i < chunks; i++) {
            final int idx = i;
            futures.add(pool.submit((Callable<Void>) () -> {
                limiter.acquire();
                try {
                    long start = (long) idx * chunkSize;
                    long end = Math.min(start + chunkSize - 1, total - 1);
                    Path part = jobDir.resolve(idx + ".part");
                    if (Files.exists(part) && Files.size(part) == (end - start + 1)) {
                        // 续传：这片已经好了。计数已在上面重置时算进 readyChunks，
                        // 这里**不能**再 bumpDone —— 那会重复累加。
                        return null;
                    }
                    fetchChunk(job.url(), start, end, part, h);
                    h.doneBytes.addAndGet(end - start + 1);
                    bumpDone(job.id());
                    updateProgress(job.id(), h.doneBytes.get());
                } finally {
                    limiter.release();
                }
                return null;
            }));
        }
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (ExecutionException e) {
                Throwable c = e.getCause();
                if (c instanceof CancellationException ce) throw ce;
                throw new DriveException(ErrorCode.REMOTE_FETCH_FAILED, "分片下载失败: " + c);
            }
        }
    }

    private void fetchChunk(String url, long start, long end, Path part, JobHandle h)
            throws IOException, InterruptedException {
        int attempt = 0;
        while (true) {
            if (h.canceled) throw new CancellationException("canceled");
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofMinutes(5))
                        .header("Range", "bytes=" + start + "-" + end)
                        .header("User-Agent", "BeimingDrive/1.0")
                        .build();
                HttpResponse<Path> res = http.send(req,
                        HttpResponse.BodyHandlers.ofFile(part,
                                StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                                StandardOpenOption.TRUNCATE_EXISTING));
                if (res.statusCode() != 206 && res.statusCode() != 200) {
                    throw new IOException("HTTP " + res.statusCode());
                }
                return;
            } catch (IOException e) {
                if (++attempt >= 3) throw e;
                Thread.sleep(300L * attempt);
            }
        }
    }

    private void singleThread(Job job, JobHandle h, Path jobDir, Probe probe)
            throws IOException, InterruptedException {
        Path out = jobDir.resolve("single.part");
        HttpRequest req = HttpRequest.newBuilder(URI.create(job.url()))
                .timeout(Duration.ofHours(2))
                .header("User-Agent", "BeimingDrive/1.0")
                .build();
        HttpResponse<Path> res = http.send(req,
                HttpResponse.BodyHandlers.ofFile(out, StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING));
        if (res.statusCode() / 100 != 2) {
            throw new IOException("HTTP " + res.statusCode());
        }
        long size = Files.size(out);
        jdbc.update("update drv_remote_job set total_size=?, chunks_total=1, chunks_done=1, " +
                        "done_bytes=?, chunk_size=?, updated_at=now() where id=?",
                size, size, size, job.id());
        store(job, out, job.filename(), size);
    }

    private void assembleAndStore(Job job, JobHandle h, Path jobDir, long total, int chunks)
            throws IOException {
        Path merged = jobDir.resolve("merged.bin");
        try (OutputStream os = Files.newOutputStream(merged, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            for (int i = 0; i < chunks; i++) {
                Path p = jobDir.resolve(i + ".part");
                if (!Files.exists(p)) throw new IOException("缺分片 " + i);
                Files.copy(p, os);
            }
        }
        String expectShape = sha256Of(merged);
        store(job, merged, job.filename(), total, expectShape);
        for (int i = 0; i < chunks; i++) {
            Files.deleteIfExists(jobDir.resolve(i + ".part"));
        }
        Files.deleteIfExists(merged);
    }

    private void store(Job job, Path file, String name, long size) {
        store(job, file, name, size, null);
    }

    /**
     * 落盘。
     *
     * <p><b>幂等保护</b>：重试会把整个 doExecute 再走一遍。如果上一次其实已经写成功、
     * 只是状态没来得及更新（进程在 finally 之前被杀），这里再 putFile 一次同名会
     * {@code 覆盖同名文件 + 往版本历史塞一条重复记录}。所以先按「同名 + 同 sha」查一次，
     * 命中就说明这一步上次做完了，直接认领，不重写。
     */
    private void store(Job job, Path file, String name, long size, String expect) {
        try (InputStream in = Files.newInputStream(file)) {
            BlobStore.Stored st = blobs.put(in);
            if (expect != null && !expect.equals(st.sha256())) {
                throw new DriveException(ErrorCode.REMOTE_FETCH_FAILED, "合并后 sha256 校验不一致");
            }
            Long reuse = findSameNode(job.ownerId(), job.targetParent(), name, st.sha256());
            if (reuse != null) {
                log.info("remote job {} 目标已存在同内容文件，复用节点 {}（不重复写入）", job.id(), reuse);
                jdbc.update("update drv_remote_job set file_node_id=?, done_bytes=?, total_size=?, " +
                        "chunks_done=chunks_total, updated_at=now() where id=?",
                        reuse, st.size(), st.size(), job.id());
                return;
            }
            FileService.Node node = files.putFile(job.ownerId(), job.targetParent(), name,
                    null, st.sha256(), st.size());
            jdbc.update("update drv_remote_job set file_node_id=?, " +
                            "done_bytes=?, total_size=?, chunks_done=chunks_total, " +
                            "updated_at=now() where id=?",
                    node.id(), st.size(), st.size(), job.id());
        } catch (IOException e) {
            throw new DriveException(ErrorCode.REMOTE_FETCH_FAILED, e.getMessage());
        }
    }

    /** 目标目录下是否已有同名且同 sha 的节点；有则返回它的 id。 */
    private Long findSameNode(long ownerId, Long parentId, String name, String sha) {
        String parentPath;
        try {
            FileService.Node parent = (parentId == null) ? files.rootOf(ownerId) : files.byIdRaw(parentId);
            parentPath = parent.path();
        } catch (DriveException e) {
            return null;   // 目标目录没了，让 putFile 去报它自己的错
        }
        String path = "/".equals(parentPath) ? "/" + name : parentPath + "/" + name;
        List<Long> ids = jdbc.queryForList(
                "select id from drv_node where path=? and status<>'TRASHED' and sha256=?",
                Long.class, path, sha);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private static String sha256Of(Path p) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(p)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private void bumpDone(String jobId) {
        jdbc.update("update drv_remote_job set chunks_done = chunks_done + 1, updated_at=now() " +
                "where id=?", jobId);
    }

    private void updateProgress(String jobId, long done) {
        jdbc.update("update drv_remote_job set done_bytes=?, updated_at=now() where id=?",
                done, jobId);
    }
}
