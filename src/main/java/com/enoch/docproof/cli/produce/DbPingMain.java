package com.enoch.docproof.cli.produce;

import com.enoch.docproof.config.AppConfig;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 数据库连通性探针：连上、列个表、数行数。
 *
 * <p>为什么单独一个工具：上 PG 的第一件事是证明"能连、表在、能写"，
 * 而不是等 Spring 起来后在一堆启动日志里猜连接有没有成功。
 *
 * <p>用法：{@code DbPingMain}（连接信息从 application.yml / application-local.yml 读）
 */
public final class DbPingMain {

    public static void main(String[] args) throws Exception {
        AppConfig cfg = AppConfig.get();
        String url = cfg.get("spring.datasource.url", "jdbc:postgresql://127.0.0.1:15432/clauseproof");
        String user = cfg.get("spring.datasource.username", "postgres");
        String pass = cfg.get("spring.datasource.password", "");

        System.out.printf("连接 %s (user=%s, password=%s)%n", url, user,
                pass == null || pass.isEmpty() ? "空" : "已配置");

        try (Connection conn = DriverManager.getConnection(url, user, pass)) {
            System.out.printf("✓ 连上了：%s %s%n",
                    conn.getMetaData().getDatabaseProductName(),
                    conn.getMetaData().getDatabaseProductVersion());
            try (Statement st = conn.createStatement()) {
                try (ResultSet rs = st.executeQuery(
                        "select table_name from information_schema.tables "
                                + "where table_schema='public' order by table_name")) {
                    System.out.print("表: ");
                    while (rs.next()) {
                        System.out.print(rs.getString(1) + " ");
                    }
                    System.out.println();
                }
                for (String t : new String[]{"doc", "page", "task", "task_step", "issue", "review"}) {
                    try (ResultSet rs = st.executeQuery("select count(*) from " + t)) {
                        rs.next();
                        System.out.printf("  %-10s %d 行%n", t, rs.getInt(1));
                    } catch (Exception e) {
                        System.out.printf("  %-10s 读取失败：%s%n", t, e.getMessage());
                    }
                }
                // 写入探针：插一条 pgvector 之外的普通数据再回滚，确认有写权限
                conn.setAutoCommit(false);
                try (Statement w = conn.createStatement()) {
                    w.executeUpdate("insert into doc (doc_id, file_name, file_sha256, page_count, parser, status) "
                            + "values (gen_random_uuid(), '__ping__.pdf', repeat('0',64), 0, 'ping', 'OK')");
                    w.executeUpdate("delete from doc where file_name='__ping__.pdf'");
                }
                conn.rollback();
                System.out.println("✓ 写入探针通过（已回滚）");
            }
        }
    }
}
