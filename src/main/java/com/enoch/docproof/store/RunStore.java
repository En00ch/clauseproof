package com.enoch.docproof.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.UUID;

/**
 * 跑批（task）与步骤（task_step）的读写。
 *
 * <p><b>task_step 就是"数据库版 checkpoint"</b>：{@code idem_key} 唯一约束保证
 * 同一步骤在同一个文档+版本下只记一次。和文件方案的区别不在"记不记"，
 * 而在<b>并发安全</b>（唯一约束 vs 无锁追加写）和<b>可查询</b>（SQL vs grep）。
 *
 * <p>恢复策略仍然是"整份文档重跑"：我们只记"哪一步跑完了"用于观测，
 * 不保存每一步的完整 state——因为重跑一份只要 1–2 分钟，不值得那套复杂度。
 */
public final class RunStore {

    /** 任务状态，对应 task.status 的 CHECK 约束 */
    public enum Status {
        QUEUED, PARSING, CHECKING, INVESTIGATING, REVIEWING, DONE, FAILED
    }

    private RunStore() {
    }

    /**
     * 建任务；同 (doc_ids, pipeline_version) 已存在且未失败时直接复用。
     *
     * @return 任务 id
     */
    public static UUID createOrGet(Connection conn, UUID docId, String version, String kind)
            throws SQLException {
        UUID[] docIds = new UUID[]{docId};
        try (PreparedStatement find = conn.prepareStatement(
                "SELECT task_id FROM task WHERE doc_ids = ? AND pipeline_version = ? AND status <> 'FAILED'")) {
            find.setArray(1, conn.createArrayOf("uuid", docIds));
            find.setString(2, version);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    return (UUID) rs.getObject(1);
                }
            }
        }
        try (PreparedStatement ins = conn.prepareStatement(
                "INSERT INTO task (task_id, status, doc_ids, pipeline_version, kind) "
                        + "VALUES (gen_random_uuid(), 'QUEUED', ?, ?, ?) RETURNING task_id")) {
            ins.setArray(1, conn.createArrayOf("uuid", docIds));
            ins.setString(2, version);
            ins.setString(3, kind);
            try (ResultSet rs = ins.executeQuery()) {
                rs.next();
                return (UUID) rs.getObject(1);
            }
        }
    }

    /** 更新状态与进度（progress 0..1，message 给人看） */
    public static void progress(Connection conn, UUID taskId, Status status, double progress,
                                String message) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE task SET status = ?, progress = ?, message = ?, updated_at = now() "
                        + "WHERE task_id = ?")) {
            ps.setString(1, status.name());
            ps.setDouble(2, progress);
            ps.setString(3, message);
            ps.setObject(4, taskId);
            ps.executeUpdate();
        }
    }

    /** 完成：写成本与耗时 */
    public static void finish(Connection conn, UUID taskId, int calls, int tokens, int elapsedMs)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE task SET status = 'DONE', progress = 1, calls = ?, tokens = ?, "
                        + "elapsed_ms = ?, finished_at = now(), updated_at = now() WHERE task_id = ?")) {
            ps.setInt(1, calls);
            ps.setInt(2, tokens);
            ps.setInt(3, elapsedMs);
            ps.setObject(4, taskId);
            ps.executeUpdate();
        }
    }

    /** 失败 */
    public static void fail(Connection conn, UUID taskId, String error) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE task SET status = 'FAILED', error = ?, updated_at = now() WHERE task_id = ?")) {
            ps.setString(1, error);
            ps.setObject(2, taskId);
            ps.executeUpdate();
        }
    }

    /**
     * 记一个步骤完成。
     * <p>{@code idem_key} 唯一：同一个文档+版本的同一步骤只会记一次，
     * 重复跑不会堆垃圾行。
     */
    public static void step(Connection conn, UUID taskId, int seq, String name, String idemKey,
                            String stateJson, double cost) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO task_step (task_id, seq, name, idem_key, state, cost) "
                        + "VALUES (?, ?, ?, ?, ?::jsonb, ?) ON CONFLICT (idem_key) DO NOTHING")) {
            ps.setObject(1, taskId);
            ps.setInt(2, seq);
            ps.setString(3, name);
            ps.setString(4, idemKey);
            ps.setString(5, stateJson == null ? "{}" : stateJson);
            ps.setBigDecimal(6, java.math.BigDecimal.valueOf(cost));
            ps.executeUpdate();
        }
    }

    /** 该文档+版本是否已经完整跑过（用于跨进程幂等） */
    public static boolean alreadyDone(Connection conn, UUID docId, String version) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM task WHERE doc_ids = ? AND pipeline_version = ? AND status = 'DONE'")) {
            ps.setArray(1, conn.createArrayOf("uuid", new UUID[]{docId}));
            ps.setString(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** 任务关联的文档 id（单文档任务取第一个） */
    public static UUID docIdOf(Connection conn, UUID taskId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT doc_ids[1] FROM task WHERE task_id = ?")) {
            ps.setObject(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? (UUID) rs.getObject(1) : null;
            }
        }
    }

    /**
     * 建配对任务：doc_ids 里放两份文档（主合同 + 补充协议）。
     * <p>task.doc_ids 本来就是数组，配对不需要新表。
     */
    public static UUID createOrGetPair(Connection conn, UUID mainDoc, UUID suppDoc, String version)
            throws SQLException {
        UUID[] ids = new UUID[]{mainDoc, suppDoc};
        try (PreparedStatement find = conn.prepareStatement(
                "SELECT task_id FROM task WHERE doc_ids = ? AND pipeline_version = ? "
                        + "AND kind = 'PAIR' AND status <> 'FAILED'")) {
            find.setArray(1, conn.createArrayOf("uuid", ids));
            find.setString(2, version);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    return (UUID) rs.getObject(1);
                }
            }
        }
        try (PreparedStatement ins = conn.prepareStatement(
                "INSERT INTO task (task_id, status, doc_ids, pipeline_version, kind) "
                        + "VALUES (gen_random_uuid(), 'QUEUED', ?, ?, 'PAIR') RETURNING task_id")) {
            ins.setArray(1, conn.createArrayOf("uuid", ids));
            ins.setString(2, version);
            try (ResultSet rs = ins.executeQuery()) {
                rs.next();
                return (UUID) rs.getObject(1);
            }
        }
    }

    /** 任务的成本与耗时（给页面显示"这次跑了多久、花了多少"） */
    public static double[] costOf(Connection conn, UUID taskId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT calls, tokens, elapsed_ms FROM task WHERE task_id = ?")) {
            ps.setObject(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new double[]{0, 0, 0};
                }
                return new double[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)};
            }
        }
    }

    /** 读任务当前状态（没有则返回 null） */
    public static String status(Connection conn, UUID taskId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status FROM task WHERE task_id = ?")) {
            ps.setObject(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** 调试用：任务里记了哪些步骤 */
    public static String stepsOf(Connection conn, UUID taskId) throws SQLException {
        StringBuilder sb = new StringBuilder();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT seq, name, idem_key FROM task_step WHERE task_id = ? ORDER BY seq")) {
            ps.setObject(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sb.append(rs.getInt(1)).append(':').append(rs.getString(2)).append(' ');
                }
            }
        }
        return sb.toString().trim();
    }

    /** 只用于日志：把 doc_ids 数组打成可读字符串 */
    public static String describe(UUID[] ids) {
        return Arrays.toString(ids);
    }
}
