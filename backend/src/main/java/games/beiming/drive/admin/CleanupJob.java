package games.beiming.drive.admin;

import games.beiming.drive.auth.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每日清理（2026-12-01 加）。
 *
 * <p>操作记录保留 30 天是花蝉定死的口径；登录失败记录同理（防爆破只关心最近窗口）。
 * 之前这两张表都是只写不删，跑久了会一直长。
 */
@Component
public class CleanupJob {

    private static final Logger log = LoggerFactory.getLogger(CleanupJob.class);

    private final AuditService audit;
    private final JdbcTemplate jdbc;

    public CleanupJob(AuditService audit, JdbcTemplate jdbc) {
        this.audit = audit;
        this.jdbc = jdbc;
    }

    /** 每天 04:30（访客最少的时候）。 */
    @Scheduled(cron = "0 30 4 * * *")
    public void daily() {
        try {
            int a = audit.purgeOlderThan(30);
            int b = jdbc.update("delete from drv_login_attempt where created_at < now() - interval '30 days'");
            log.info("每日清理：审计 {} 条、登录尝试 {} 条", a, b);
        } catch (Exception e) {
            log.warn("每日清理失败：{}", e.toString());
        }
    }
}
