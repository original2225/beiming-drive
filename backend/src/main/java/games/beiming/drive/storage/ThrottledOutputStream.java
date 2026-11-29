package games.beiming.drive.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * 下载限速的流包装器。
 *
 * <p><b>为什么不是「每写一块就 sleep 固定时间」</b>：
 * 那样限出来的速率会随块大小和系统调度漂移，而且一旦某次 sleep 被调度器多拖了 10ms，
 * 后续就永久变慢（误差会累积）。正确做法是**按「应耗时间」对账**：
 * 记下开始时刻，每写 N 字节就算「到现在为止本应只允许写多少」，写超了就 sleep 补齐差额。
 * 这样误差不会累积，也不会因为调度抖动永久偏慢。
 *
 * <p><b>为什么允许一个突发额度</b>：
 * 严格到字节的话，第一个块写完必须立刻睡，用户会看到「点了下载，0.5 秒后才开始动」。
 * 给 1 秒的信用额度后，小文件直接秒过、大文件起步也快，稳态速率仍然准确。
 *
 * <p><b>为什么块大小是 64KB</b>：
 * {@code Thread.sleep} 的实际精度约 10–15ms（Windows 更差）。块太小会让 sleep 次数爆炸，
 * 线程大部分时间在睡眠/唤醒切换上。64KB 在 1MB/s 下是 64ms、在 100KB/s 下是 640ms，
 * 两种典型场景都远大于 sleep 精度。
 *
 * <p><b>限速不影响正确性</b>：只改「写得快慢」，不丢字节、不改顺序。
 * 客户端断开时 write 会抛 IOException，自然退出，不会留一个还在睡的线程。
 */
public class ThrottledOutputStream extends FilterOutputStream {

    private static final Logger log = LoggerFactory.getLogger(ThrottledOutputStream.class);

    /** 突发额度：允许一口气先写这么多（秒 × 速率），避免开头卡顿。 */
    private static final double BURST_SECONDS = 1.0;

    /** kbps = 0 表示不限速，直接透传。 */
    private final long bytesPerSecond;
    private long startedNanos;
    private long written;

    public ThrottledOutputStream(OutputStream out, int kbps) {
        super(out);
        this.bytesPerSecond = Math.max(0, kbps) * 1024L;
        this.startedNanos = System.nanoTime();
        this.written = 0;
    }

    /** 不限速时不要包这一层，返回原始流（少一次虚调用）。 */
    public static OutputStream wrap(OutputStream out, int kbps) {
        if (kbps <= 0) return out;
        return new ThrottledOutputStream(out, kbps);
    }

    @Override
    public void write(int b) throws IOException {
        out.write(b);
        written++;
        throttleIfNeeded();
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        // 切块写：一次 len 可能是 256KB，一口气全会超过突发额度，
        // 分批写才能让限速在中途生效，而不是「写完了才开始睡」。
        int pos = 0;
        while (pos < len) {
            int chunk = Math.min(64 * 1024, len - pos);
            out.write(b, off + pos, chunk);
            written += chunk;
            pos += chunk;
            throttleIfNeeded();
        }
    }

    private void throttleIfNeeded() throws IOException {
        if (bytesPerSecond <= 0) return;

        double elapsedSec = (System.nanoTime() - startedNanos) / 1_000_000_000.0;
        // 到此刻为止「按限速最多允许写多少」，再给一秒的突发额度
        double allowed = (elapsedSec + BURST_SECONDS) * bytesPerSecond;
        if (written <= allowed) return;

        double overBytes = written - allowed;
        long sleepMs = (long) Math.ceil(overBytes / bytesPerSecond * 1000.0);
        if (sleepMs <= 0) return;
        // 别睡太久：单次上限 1 秒，防止某次算错导致连接挂死
        sleepMs = Math.min(sleepMs, 1000);

        try {
            Thread.sleep(sleepMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("下载被中断", e);
        }
    }

    @Override
    public void close() throws IOException {
        out.close();
    }
}