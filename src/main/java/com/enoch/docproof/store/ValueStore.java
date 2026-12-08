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
 * 字段抽取结果的读写。
 *
 * <p><b>为什么单独一张表</b>：字段是"事实"，issue 是"问题"。
 * 一张干净合同会抽出 3–5 个字段却 0 条问题——混在 issue 里会让
 * "没问题"看起来像"没数据"。
 */
public final class ValueStore {

    /** 一条字段值 */
    public record Value(String field, String value, String kind, String status, String source,
                        Integer page, Integer startIncl, Integer endIncl, String quote) {
    }

    private ValueStore() {
    }

    /** 覆盖式写入：同一份文档重跑时，字段值以最新一次为准 */
    public static void replace(Connection conn, UUID docId, List<Value> values) throws SQLException {
        try (PreparedStatement del = conn.prepareStatement("DELETE FROM doc_value WHERE doc_id = ?")) {
            del.setObject(1, docId);
            del.executeUpdate();
        }
        try (PreparedStatement ins = conn.prepareStatement(
                "INSERT INTO doc_value (doc_id, field, value, kind, status, source, page, "
                        + "start_incl, end_incl, quote) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (doc_id, field) DO UPDATE SET "
                        + "value = EXCLUDED.value, kind = EXCLUDED.kind, status = EXCLUDED.status, "
                        + "quote = EXCLUDED.quote")) {
            for (Value v : values) {
                ins.setObject(1, docId);
                ins.setString(2, v.field());
                ins.setString(3, v.value());
                ins.setString(4, v.kind());
                ins.setString(5, v.status());
                ins.setString(6, v.source());
                if (v.page() == null) {
                    ins.setNull(7, java.sql.Types.INTEGER);
                } else {
                    ins.setInt(7, v.page());
                }
                if (v.startIncl() == null) {
                    ins.setNull(8, java.sql.Types.INTEGER);
                } else {
                    ins.setInt(8, v.startIncl());
                }
                if (v.endIncl() == null) {
                    ins.setNull(9, java.sql.Types.INTEGER);
                } else {
                    ins.setInt(9, v.endIncl());
                }
                ins.setString(10, v.quote());
                ins.addBatch();
            }
            ins.executeBatch();
        }
    }

    /** 读一份文档的字段值（按插入顺序，前端直接渲染） */
    public static List<Map<String, Object>> list(Connection conn, UUID docId) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT field, value, kind, status, source, page, start_incl, end_incl, quote FROM doc_value "
                        + "WHERE doc_id = ? ORDER BY value_id")) {
            ps.setObject(1, docId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("field", rs.getString("field"));
                    m.put("value", rs.getString("value"));
                    m.put("kind", rs.getString("kind"));
                    m.put("status", rs.getString("status"));
                    m.put("source", rs.getString("source"));
                    m.put("page", rs.getObject("page"));
                    m.put("startIncl", rs.getObject("start_incl"));
                    m.put("endIncl", rs.getObject("end_incl"));
                    m.put("quote", rs.getString("quote"));
                    out.add(m);
                }
            }
        }
        return out;
    }
}
