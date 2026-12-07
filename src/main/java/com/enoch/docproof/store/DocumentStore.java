package com.enoch.docproof.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * 文档与页文本的读写。
 *
 * <p><b>幂等靠 sha256 唯一约束</b>：同一份 PDF 无论传几次、跑几次，库里只有一条 doc。
 * 这是"文件方案要手搓的比较逻辑"在数据库里的自然形态。
 *
 * <p><b>页文本存不存</b>：存。19 份约 700 页 / 1–2 MB，本地库完全承受得起；
 * 换来的是"展示原文高亮时不必重新解析 PDF，也不依赖原文件在磁盘上"。
 */
public final class DocumentStore {

    /** doc 表里一条记录的关键信息 */
    public record Doc(UUID id, String fileName, int pageCount, String docType) {
    }

    private DocumentStore() {
    }

    /**
     * 写入或更新一份文档，返回它的 id。
     * <p>冲突键是 {@code file_sha256}：内容相同就是同一份文档。
     */
    public static UUID upsert(Connection conn, String sha256, String fileName, int pageCount,
                              String parser, String docType) throws SQLException {
        String sql = """
                INSERT INTO doc (doc_id, file_name, file_sha256, page_count, parser, status, doc_type)
                VALUES (gen_random_uuid(), ?, ?, ?, ?, 'OK', ?)
                ON CONFLICT (file_sha256) DO UPDATE
                   SET file_name = EXCLUDED.file_name,
                       page_count = EXCLUDED.page_count,
                       doc_type   = COALESCE(EXCLUDED.doc_type, doc.doc_type)
                RETURNING doc_id
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fileName);
            ps.setString(2, sha256);
            ps.setInt(3, pageCount);
            ps.setString(4, parser);
            ps.setString(5, docType);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return (UUID) rs.getObject(1);
            }
        }
    }

    /**
     * 覆盖式写入页文本。
     * <p>用"先删后插"而不是 upsert：页数可能变（同一份 PDF 换了解析器），
     * 删掉重写才能保证库里不留旧页。
     */
    public static void replacePages(Connection conn, UUID docId, List<String> pages) throws SQLException {
        try (PreparedStatement del = conn.prepareStatement("DELETE FROM page WHERE doc_id = ?")) {
            del.setObject(1, docId);
            del.executeUpdate();
        }
        try (PreparedStatement ins = conn.prepareStatement(
                "INSERT INTO page (doc_id, page_no, text) VALUES (?, ?, ?)")) {
            for (int i = 0; i < pages.size(); i++) {
                ins.setObject(1, docId);
                ins.setInt(2, i + 1);
                ins.setString(3, pages.get(i));
                ins.addBatch();
            }
            ins.executeBatch();
        }
    }

    /** 按 sha256 查文档，不存在返回 null */
    public static Doc find(Connection conn, String sha256) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT doc_id, file_name, page_count, doc_type FROM doc WHERE file_sha256 = ?")) {
            ps.setString(1, sha256);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Doc((UUID) rs.getObject(1), rs.getString(2), rs.getInt(3), rs.getString(4));
            }
        }
    }
}
