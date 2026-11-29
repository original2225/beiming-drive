package games.beiming.drive.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.OutputStream;

/**
 * 带宽策略：决定某个用户下载时该限到多少。
 *
 * <p><b>规则</b>（按优先级）：
 * <ol>
 *   <li>管理员 / 超管 **不限速** —— 他们要做备份、导数据，限速只会碍事。</li>
 *   <li>用户自己的 {@code download_kbps}，非空且 &gt; 0 时用它（单独覆盖）。</li>
 *   <li>否则用全站默认 {@code drive.limits.default-download-kbps}（默认 0 = 不限）。</li>
 * </ol>
 *
 * <p><b>游客</b>（不登录，走公开链接）：用全站默认值。没有「游客账户」可配，
 * 但公网开放下载不限额本身就是被刷光带宽的最短路径。
 *
 * <p><b>为什么每次下载都查一次库</b>：这个查询走主键索引、返回一个整数，
 * 相对一次几 MB 的下载可以忽略。好处是管理员改完配额/限速**立即生效**，
 * 不用重启、不用等缓存过期。真到高并发再考虑加本地缓存。
 */
@Service
public class BandwidthService {

    private static final Logger log = LoggerFactory.getLogger(BandwidthService.class);

    private final JdbcTemplate jdbc;
    private final int defaultKbps;

    public BandwidthService(JdbcTemplate jdbc,
                            @Value("${drive.limits.default-download-kbps:0}") int defaultKbps) {
        this.jdbc = jdbc;
        this.defaultKbps = Math.max(0, defaultKbps);
        log.info("下载限速：全站默认 {} KB/s（0=不限）", this.defaultKbps);
    }

    /** 管理员不限速；用户有自己的值用自己的，否则用全站默认。 */
    public int kbpsForUser(long userId, boolean isAdmin) {
        if (isAdmin) return 0;
        try {
            Integer own = jdbc.queryForObject(
                    "select download_kbps from drv_user where id=?", Integer.class, userId);
            if (own != null && own > 0) return own;
        } catch (Exception e) {
            // 查不到就退回默认，绝不因为限速配置让下载失败
            log.debug("读取用户限速失败 uid={}: {}", userId, e.toString());
        }
        return defaultKbps;
    }

    /** 游客（未登录）用全站默认。 */
    public int kbpsForGuest() {
        return defaultKbps;
    }

    /**
     * 给下载响应包一层限速。返回的流可能是原始流（不限速时不额外包装）。
     *
     * <p>调用方式统一成 {@code out = bandwidth.throttle(res.getOutputStream(), kbps);}
     * 这样四个下载出口（普通下载/预览、公开下载、分享下载、打包下载）代码形态一致，
     * 将来加规则只改这一个方法。
     */
    public OutputStream throttle(OutputStream raw, int kbps) {
        return ThrottledOutputStream.wrap(raw, kbps);
    }
}