package games.beiming.drive.auth;

import games.beiming.drive.common.DriveException;
import games.beiming.drive.common.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 登录防爆破。
 *
 * <p><b>为什么按邮箱记而不是按 user_id</b>：攻击者会填不存在的邮箱。若只按 user_id 记，
 * 「这个邮箱没被锁」就直接暴露「这个邮箱不存在」—— 白送一个账号枚举器。
 * 所以计数键是**小写归一的邮箱字符串本身**，不管账号在不在。
 *
 * <p><b>为什么这段绝不能加 @Transactional</b>：失败记录必须随异常一起提交（不回滚）。
 * 本项目在 {@code PasswordResetService.verify()} 上踩过：加了事务后
 * {@code bumpFail} 插入的失败行跟着抛出的异常一起回滚，计数器永远是 0，
 * 限速完全失效，而接口照样回「还可以试 5 次」，看起来一切正常。
 *
 * <p><b>双层限速</b>：邮箱维度挡「盯着一个账号打」，IP 维度挡「轮换大量邮箱撞库」。
 * 两者任一超限即拒，但阈值不同（IP 的更宽，因为办公室共用出口会误伤）。
 */
@Service
public class LoginGuardService {

    private static final Logger log = LoggerFactory.getLogger(LoginGuardService.class);

    /** 同一个邮箱，窗口内允许失败几次 */
    static final int MAX_FAILS_PER_EMAIL = 5;
    /** 同一个邮箱的冷却时长 */
    static final int EMAIL_LOCK_MINUTES = 15;

    /** 同一个 IP 窗口内允许失败几次（更宽：共用出口会误伤） */
    static final int MAX_FAILS_PER_IP = 30;
    static final int IP_LOCK_MINUTES = 15;

    private final JdbcTemplate jdbc;

    public LoginGuardService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 归一化：和 AuthService 里查用户用的同一套规则（小写 + trim） */
    public static String normEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase();
    }

    /**
     * 登录前调用：超限就抛。
     *
     * <p>错误信息刻意**不说还能试几次** —— 说了等于告诉攻击者「你还有 3 次机会」，
     * 也等于向正常用户泄露内部阈值。统一的冷却提示即可。
     */
    public void checkAllowed(String email, String ip) {
        String mail = normEmail(email);
        int emailFails = emailFails(mail);
        if (emailFails >= MAX_FAILS_PER_EMAIL) {
            log.warn("登录被限速（邮箱维度）：email={} fails={}", mail, emailFails);
            throw new DriveException(ErrorCode.TOO_MANY_ATTEMPTS,
                    "尝试次数过多，请 " + EMAIL_LOCK_MINUTES + " 分钟后再试");
        }
        if (ip != null && !ip.isBlank()) {
            int ipFails = ipFails(ip);
            if (ipFails >= MAX_FAILS_PER_IP) {
                log.warn("登录被限速（IP 维度）：ip={} fails={}", ip, ipFails);
                throw new DriveException(ErrorCode.TOO_MANY_ATTEMPTS,
                        "尝试次数过多，请 " + IP_LOCK_MINUTES + " 分钟后再试");
            }
        }
    }

    /**
     * 记一次失败。**故意不加事务**（见类注释）。
     * 顺序：先记失败，再抛 —— 由调用方在抛之前调本方法。
     */
    public void recordFailure(String email, String ip) {
        jdbc.update("insert into drv_login_attempt(email, ip, result) values (?,?,'fail')",
                normEmail(email), ip);
        int n = emailFails(normEmail(email));
        if (n == MAX_FAILS_PER_EMAIL) {
            // 只在这一刻提醒一次，别每次失败都刷
            log.warn("邮箱 {} 登录失败达到上限，进入 {} 分钟冷却", normEmail(email), EMAIL_LOCK_MINUTES);
        }
    }

    /** 登录成功：记一行 ok（便于事后看是否被撞开），并清掉该邮箱的失败记录。 */
    public void recordSuccess(String email, String ip) {
        String mail = normEmail(email);
        jdbc.update("insert into drv_login_attempt(email, ip, result) values (?,?,'ok')", mail, ip);
        // 成功即清零该邮箱的失败常见阈值 —— 用户自己想起来了不该继续被锁
        jdbc.update("delete from drv_login_attempt where email=? and result='fail'", mail);
    }

    private int emailFails(String mail) {
        Integer n = jdbc.queryForObject(
                "select count(*) from drv_login_attempt where email=? and result='fail' " +
                        "and at > now() - interval '" + EMAIL_LOCK_MINUTES + " minutes'",
                Integer.class, mail);
        return n == null ? 0 : n;
    }

    private int ipFails(String ip) {
        Integer n = jdbc.queryForObject(
                "select count(*) from drv_login_attempt where ip=? and result='fail' " +
                        "and at > now() - interval '" + IP_LOCK_MINUTES + " minutes'",
                Integer.class, ip);
        return n == null ? 0 : n;
    }

    /** 定期清理：这张表会积累不存在的邮箱，30 天前的全部删掉。 */
    public int purgeOld() {
        return jdbc.update("delete from drv_login_attempt where at < now() - interval '30 days'");
    }
}