package games.beiming.drive.fs;

import games.beiming.drive.storage.ThumbService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 启动时回填缩略图（老数据 + 上传时生成失败的）。
 *
 * <p>放在 {@link ApplicationRunner} 而不是 {@code @PostConstruct}：
 * 后者在 bean 初始化阶段跑，此时 Flyway 迁移可能还没完成，
 * {@code drv_node.thumb_state} 这一列还不存在，SQL 直接炸。
 * ApplicationRunner 在所有 bean 就绪、迁移跑完之后才执行。
 * （这和 {@link SearchBootstrap} 是同一个考虑。）
 *
 * <p><b>必须异步</b>：库里图片多时同步会拖慢启动，健康检查超时、容器被判不健康。
 * 这里起一个 daemon 线程慢慢做，做不完也不影响服务可用。
 */
@Component
public class ThumbBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ThumbBootstrap.class);

    /** 每批处理多少条，避免一次把所有图片节点都读进内存 */
    private static final int BATCH = 50;

    private final JdbcTemplate jdbc;
    private final ThumbService thumbs;

    public ThumbBootstrap(JdbcTemplate jdbc, ThumbService thumbs) {
        this.jdbc = jdbc;
        this.thumbs = thumbs;
    }

    @Override
    public void run(ApplicationArguments args) {
        Thread t = new Thread(this::backfill, "thumb-backfill");
        t.setDaemon(true);           // 进程退出不该被它拖住
        t.start();
    }

    private void backfill() {
        try {
            int total = 0, ok = 0;
            while (true) {
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "select id, sha256, mime, name from drv_node " +
                        "where thumb_state is null and kind='file' and status='READY' " +
                        "and sha256 is not null order by id limit " + BATCH);
                if (rows.isEmpty()) break;

                for (Map<String, Object> r : rows) {
                    long id = ((Number) r.get("id")).longValue();
                    String sha = (String) r.get("sha256");
                    String mime = (String) r.get("mime");
                    String name = (String) r.get("name");

                    boolean done = false;
                    if (ThumbService.looksLikeImage(mime, name)) {
                        done = thumbs.generate(sha, mime, name);
                    }
                    // 非图片也标 skip，否则每轮启动都会把它们再扫一遍、白判断一次
                    jdbc.update("update drv_node set thumb_state=? where id=?",
                            done ? "ok" : "skip", id);
                    total++;
                    if (done) ok++;
                }
                if (rows.size() < BATCH) break;
            }
            if (total > 0) {
                log.info("缩略图回填完成：检查 {} 条，生成 {} 张", total, ok);
            }
        } catch (Exception e) {
            // 回填失败不影响服务，响应式补生成仍会在 GET thumb 时兜底
            log.warn("缩略图回填中断: {}", e.toString());
        }
    }
}