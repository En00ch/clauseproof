package com.enoch.docproof.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 配对结论的读写：一个主题一行。
 *
 * <p><b>为什么单独一张表</b>：{@code issue} 是"某清单项缺不缺"，
 * {@code pair_topic} 是"某主题改没改、改完还剩什么风险"。硬塞进一张表
 * 会让两边都出现大量空字段。
 *
 * <p>写入用"先删后插"：同一任务重跑时以最新一次为准，不留旧主题。
 */
public final class PairTopicStore {

    /** 一条主题结论 */
    public record Row(String topic, String verdict, String reason, String risk, String caveat,
                      String votes, boolean unanimous,
                      int mainCount, int suppCount,
                      Integer mainPage, String mainQuote,
                      Integer suppPage, String suppQuote,
                      String agentAnswer, String agentTrigger, int agentSteps) {
    }

    private PairTopicStore() {
    }

    /** 覆盖式写入一个任务的全部主题 */
    public static void replace(Connection conn, UUID taskId, List<Row> rows) throws SQLException {
        try (PreparedStatement del = conn.prepareStatement("DELETE FROM pair_topic WHERE task_id = ?")) {
            del.setObject(1, taskId);
            del.executeUpdate();
        }
        String sql = """
                INSERT INTO pair_topic (task_id, topic, verdict, reason, risk, caveat, votes,
                                        unanimous, main_count, supp_count, main_page, main_quote,
                                        supp_page, supp_quote, agent_answer, agent_trigger, agent_steps)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (task_id, topic) DO NOTHING
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (Row r : rows) {
                ps.setObject(1, taskId);
                ps.setString(2, r.topic());
                ps.setString(3, r.verdict());
                ps.setString(4, r.reason());
                ps.setString(5, r.risk());
                ps.setString(6, r.caveat());
                ps.setString(7, r.votes());
                ps.setBoolean(8, r.unanimous());
                ps.setInt(9, r.mainCount());
                ps.setInt(10, r.suppCount());
                setInt(ps, 11, r.mainPage());
                ps.setString(12, r.mainQuote());
                setInt(ps, 13, r.suppPage());
                ps.setString(14, r.suppQuote());
                ps.setString(15, r.agentAnswer());
                ps.setString(16, r.agentTrigger());
                ps.setInt(17, r.agentSteps());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** 读一个任务的全部主题（按"有变化"优先） */
    public static List<Map<String, Object>> list(Connection conn, UUID taskId) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        String sql = """
                SELECT topic, verdict, reason, risk, caveat, votes, unanimous,
                       main_count, supp_count, main_page, main_quote,
                       supp_page, supp_quote, agent_answer, agent_trigger, agent_steps
                  FROM pair_topic
                 WHERE task_id = ?
                 ORDER BY CASE verdict WHEN 'CONFLICT' THEN 0 WHEN 'MODIFIED' THEN 1
                                       WHEN 'NEW' THEN 2 ELSE 3 END, topic
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("topic", rs.getString("topic"));
                    m.put("verdict", rs.getString("verdict"));
                    m.put("reason", rs.getString("reason"));
                    m.put("risk", rs.getString("risk"));
                    m.put("caveat", rs.getString("caveat"));
                    m.put("votes", rs.getString("votes"));
                    m.put("unanimous", rs.getBoolean("unanimous"));
                    m.put("agentAnswer", rs.getString("agent_answer"));
                    m.put("agentTrigger", rs.getString("agent_trigger"));
                    m.put("agentSteps", rs.getInt("agent_steps"));
                    // 证据：页面按 {page, quote} 渲染，这里保持同样的形状
                    m.put("mainEvidence", evidence(rs.getString("main_quote"),
                            (Integer) rs.getObject("main_page")));
                    m.put("suppEvidence", evidence(rs.getString("supp_quote"),
                            (Integer) rs.getObject("supp_page")));
                    out.add(m);
                }
            }
        }
        return out;
    }

    private static List<Map<String, Object>> evidence(String quote, Integer page) {
        if (quote == null || quote.isBlank()) {
            return List.of();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("page", page);
        m.put("quote", quote);
        return List.of(m);
    }

    private static void setInt(PreparedStatement ps, int idx, Integer v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, java.sql.Types.INTEGER);
        } else {
            ps.setInt(idx, v);
        }
    }
}
