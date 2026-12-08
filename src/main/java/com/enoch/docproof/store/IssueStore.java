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
 * 结论（issue）与复核（review）的读写。
 *
 * <p><b>issue 是"事实层"</b>：一条结论包含判定、页码、字符区间、原文引文。
 * 有了这四项，"可验证"才不是口号——页面能高亮，审计能回原文。
 *
 * <p><b>review 是"反馈层"</b>：人工的接受/驳回写这里，通过 {@code review_state}
 * 回写到 issue，评测集才有资格长大。
 */
public final class IssueStore {

    /** 写入一条结论所需的最小信息；type 是问题类别（MISSING/THRESHOLD/CONFLICT），verdict 是三档判定 */
    public record NewIssue(String type, String item, String label, String tier, String field,
                           String verdict, String evidenceState, Integer page,
                           Integer startIncl, Integer endIncl, String quote,
                           String votes, boolean evidenceVerified, String reason) {
    }

    private IssueStore() {
    }

    /**
     * 写入结论。同一任务里同一清单项只保留一条（唯一索引 uq_issue_task_item）。
     *
     * @return 实际写入的条数（0 表示已存在被跳过）
     */
    public static int insert(Connection conn, UUID taskId, UUID docId, NewIssue i) throws SQLException {
        String sql = """
                INSERT INTO issue (issue_id, task_id, doc_id, type, field, item, label, tier,
                                   page, start_incl, end_incl, quote, votes, evidence_state,
                                   evidence_verified, review_state, verdict, reason)
                VALUES (gen_random_uuid(), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                        ?, 'PENDING', ?, ?)
                ON CONFLICT (task_id, item) DO NOTHING
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, taskId);
            ps.setObject(2, docId);
            ps.setString(3, i.type());
            ps.setString(4, i.field());
            ps.setString(5, i.item());
            ps.setString(6, i.label());
            ps.setString(7, i.tier());
            if (i.page() == null) {
                ps.setNull(8, java.sql.Types.INTEGER);
            } else {
                ps.setInt(8, i.page());
            }
            if (i.startIncl() == null) {
                ps.setNull(9, java.sql.Types.INTEGER);
            } else {
                ps.setInt(9, i.startIncl());
            }
            if (i.endIncl() == null) {
                ps.setNull(10, java.sql.Types.INTEGER);
            } else {
                ps.setInt(10, i.endIncl());
            }
            ps.setString(11, i.quote());
            ps.setString(12, i.votes());
            // evidence_state 是 NOT NULL：WRITTEN 表示引文逐字来自原文，UNVERIFIED 表示没对上
            // evidence_state 的取值域是 OK / UNVERIFIED / NOT_FOUND（表上的 CHECK）
            ps.setString(13, i.evidenceState() == null
                    ? (i.evidenceVerified() ? "OK" : "UNVERIFIED")
                    : i.evidenceState());
            ps.setBoolean(14, i.evidenceVerified());
            ps.setString(15, i.verdict());
            ps.setString(16, i.reason());
            return ps.executeUpdate();
        }
    }

    /** 记一条复核；同时更新 issue 的 review_state */
    public static void review(Connection conn, UUID issueId, String action, String reasonCode,
                              String note, String reviewer) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO review (review_id, issue_id, action, reason_code, note, reviewer) "
                        + "VALUES (gen_random_uuid(), ?, ?, ?, ?, ?)")) {
            ps.setObject(1, issueId);
            ps.setString(2, action);
            ps.setString(3, reasonCode);
            ps.setString(4, note);
            ps.setString(5, reviewer);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE issue SET review_state = ? WHERE issue_id = ?")) {
            ps.setString(1, "REJECT".equalsIgnoreCase(action) ? "REJECTED" : "CONFIRMED");
            ps.setObject(2, issueId);
            ps.executeUpdate();
        }
    }

    /**
     * 把 chain_json 里的"歧义读法"解析出来。
     * <p>空/非法 JSON 一律当作"没有歧义"，不让一条坏数据毁掉整个列表。
     */
    private static List<Map<String, Object>> parseAmbiguities(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            var node = tools.jackson.databind.json.JsonMapper.builder().build().readTree(json);
            var arr = node.path("readings");
            if (!arr.isArray()) {
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (var r : arr) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("reading", r.path("reading").asString());
                m.put("impact", r.path("impact").asString());
                out.add(m);
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 把歧义读法写进 chain_json（这列之前一直空着） */
    public static void saveAmbiguities(Connection conn, UUID taskId, String item, String json)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE issue SET chain_json = ?::jsonb WHERE task_id = ? AND item = ?")) {
            ps.setString(1, json);
            ps.setObject(2, taskId);
            ps.setString(3, item);
            ps.executeUpdate();
        }
    }

    /** 读一个任务的全部结论（给接口/页面用） */
    public static List<Map<String, Object>> listByTask(Connection conn, UUID taskId) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT issue_id, item, label, tier, type, verdict, page, start_incl, end_incl, quote, votes, reason, chain_json, "
                        + "evidence_state, evidence_verified, review_state "
                        + "FROM issue WHERE task_id = ? ORDER BY tier, item")) {
            ps.setObject(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("issueId", rs.getString("issue_id"));
                    m.put("item", rs.getString("item"));
                    m.put("label", rs.getString("label"));
                    m.put("tier", rs.getString("tier"));
                    m.put("type", rs.getString("type"));
                    m.put("verdict", rs.getString("verdict"));
                    m.put("page", rs.getObject("page"));
                    m.put("startIncl", rs.getObject("start_incl"));
                    m.put("endIncl", rs.getObject("end_incl"));
                    m.put("quote", rs.getString("quote"));
                    m.put("votes", rs.getString("votes"));
                    m.put("reason", rs.getString("reason"));
                    m.put("ambiguities", parseAmbiguities(rs.getString("chain_json")));
                    m.put("evidenceState", rs.getString("evidence_state"));
                    m.put("evidenceVerified", rs.getBoolean("evidence_verified"));
                    m.put("reviewState", rs.getString("review_state"));
                    out.add(m);
                }
            }
        }
        return out;
    }

    /** 统计：某任务下缺失/疑似各几条 */
    public static int[] counts(Connection conn, UUID taskId) throws SQLException {
        int missing = 0;
        int suspect = 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT verdict, count(*) FROM issue WHERE task_id = ? GROUP BY verdict")) {
            ps.setObject(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    // 按 verdict 统计，不是 type：type 恒为 MISSING（问题类别），三档在 verdict
                    String verdict = rs.getString(1);
                    if ("MISSING".equals(verdict)) {
                        missing = rs.getInt(2);
                    } else if ("SUSPECT".equals(verdict)) {
                        suspect = rs.getInt(2);
                    }
                }
            }
        }
        return new int[]{missing, suspect};
    }
}
