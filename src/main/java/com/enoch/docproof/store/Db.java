package com.enoch.docproof.store;

import com.enoch.docproof.config.AppConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 数据库连接入口：<b>进程内共享一个连接池</b>。
 *
 * <p><b>为什么改成池</b>：之前每次操作 {@code DriverManager.getConnection}，
 * 一个报告要开 6 次连接、批量跑 19 份就是上百次 TCP 握手。
 * 并发上来之后这既是延迟也是稳定性问题。
 *
 * <p><b>为什么放在这里而不是 Spring 的 DataSource</b>：这一层的调用方既有
 * Spring 的 Service，也有纯 CLI 工具（迁移、批量报告）。用静态池，
 * 两边都能用，调用点一处不改。
 *
 * <p>池默认很小（4）：模型调用是瓶颈，数据库不是。
 */
public final class Db {

    private static volatile HikariDataSource pool;

    private Db() {
    }

    private static HikariDataSource pool() {
        HikariDataSource p = pool;
        if (p == null) {
            synchronized (Db.class) {
                if (pool == null) {
                    pool = build();
                }
                p = pool;
            }
        }
        return p;
    }

    private static HikariDataSource build() {
        AppConfig cfg = AppConfig.get();
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(cfg.get("spring.datasource.url",
                "jdbc:postgresql://127.0.0.1:15432/clauseproof"));
        hc.setUsername(cfg.get("spring.datasource.username", "postgres"));
        hc.setPassword(cfg.get("spring.datasource.password", ""));
        hc.setMaximumPoolSize(4);
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(10_000);
        hc.setPoolName("docproof-pool");
        return new HikariDataSource(hc);
    }

    /** 借一个连接（调用方 close 即归还池，不会真的断开） */
    public static Connection open() throws SQLException {
        return pool().getConnection();
    }

    /** 是否配置了数据库 */
    public static boolean configured() {
        return !AppConfig.get().get("spring.datasource.url", "").isBlank();
    }

    /** 健康检查用：执行一次 SELECT 1 */
    public static boolean alive() {
        try (Connection c = open(); var st = c.createStatement()) {
            try (var rs = st.executeQuery("select 1")) {
                return rs.next();
            }
        } catch (Exception e) {
            return false;
        }
    }
}
