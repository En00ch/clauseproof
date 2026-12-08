package com.enoch.docproof.web;

import com.enoch.docproof.store.Db;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;

/**
 * 启动时清扫"悬空任务"。
 *
 * <p><b>为什么必须有</b>：任务状态存在库里，执行却在内存线程池里。
 * 进程被 kill 或崩溃时，那些 {@code QUEUED / PARSING / CHECKING …} 的任务
 * 会永远停在那个状态——用户看到的是一个"永远运行中"的任务，而且没有任何报错。
 *
 * <p><b>为什么标 FAILED 而不是重跑</b>：重跑要重新花钱调模型，而且用户可能
 * 已经不再关心那份文档。标失败 + 明确原因，让用户自己决定要不要重传，比
 * 悄悄替他把钱再花一遍更诚实。
 */
@Component
public class StartupCleanup implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupCleanup.class);

    @Override
    public void run(ApplicationArguments args) {
        String sql = """
                UPDATE task
                   SET status = 'FAILED',
                       error = '进程重启，任务中断；可重新上传同一文件重跑',
                       updated_at = now()
                 WHERE status IN ('QUEUED','PARSING','CHECKING','INVESTIGATING','REVIEWING')
                """;
        try (Connection conn = Db.open();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int n = ps.executeUpdate();
            if (n > 0) {
                log.warn("清扫悬空任务 {} 个（进程重启导致）", n);
            }
        } catch (Exception e) {
            // 清扫失败不该阻止服务启动——但要留下痕迹
            log.warn("清扫悬空任务失败：{}", e.getMessage());
        }
    }
}
