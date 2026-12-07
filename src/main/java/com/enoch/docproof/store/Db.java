package com.enoch.docproof.store;

import com.enoch.docproof.config.AppConfig;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * 数据库连接的极简入口。
 *
 * <p><b>为什么不引连接池</b>：这一层的调用方是 CLI（迁移、批量报告），
 * 一次操作开一个连接、用完就关，开销可以忽略。连接池是 Web 层的事，
 * 等 Spring Boot 起来由 Hikari 接管——那时候这里只保留配置读取。
 *
 * <p><b>为什么不用 ORM</b>：五张表、十几条 SQL，手写 JDBC 更透明；
 * 实体映射会隐藏"到底发了哪条 SQL"，而那正是排查这类问题的关键信息。
 */
public final class Db {

    private Db() {
    }

    /** 打开一个连接（调用方负责关闭） */
    public static Connection open() throws SQLException {
        AppConfig cfg = AppConfig.get();
        String url = cfg.get("spring.datasource.url", "jdbc:postgresql://127.0.0.1:5432/clauseproof");
        String user = cfg.get("spring.datasource.username", "postgres");
        String pass = cfg.get("spring.datasource.password", "");
        return DriverManager.getConnection(url, user, pass);
    }

    /** 是否配置了数据库（没配就别硬跑，直接跳过落库） */
    public static boolean configured() {
        return !AppConfig.get().get("spring.datasource.url", "").isBlank();
    }
}
