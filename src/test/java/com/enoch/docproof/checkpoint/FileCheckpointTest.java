package com.enoch.docproof.checkpoint;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FileCheckpoint} 的幂等语义锁。
 *
 * <p>幂等做错的代价是<b>重复计费</b>或<b>复用旧结果</b>，两种都不会报错，
 * 只会安静地把钱花掉或给出过期结论——所以必须有测试盯着。
 */
class FileCheckpointTest {

    @Test
    @DisplayName("同样的内容 + 同样的版本 → 哈希相同")
    void sameContentSameVersion(@TempDir Path dir) throws Exception {
        Path pdf = dir.resolve("a.pdf");
        Files.writeString(pdf, "hello", StandardCharsets.UTF_8);
        assertEquals(FileCheckpoint.hash(pdf, "v1"), FileCheckpoint.hash(pdf, "v1"));
    }

    @Test
    @DisplayName("版本一变，哈希就变（防止「代码改了却复用旧结果」）")
    void versionAffectsHash(@TempDir Path dir) throws Exception {
        Path pdf = dir.resolve("a.pdf");
        Files.writeString(pdf, "hello", StandardCharsets.UTF_8);
        assertNotEquals(FileCheckpoint.hash(pdf, "v1"), FileCheckpoint.hash(pdf, "v2"));
    }

    @Test
    @DisplayName("内容一变，哈希就变")
    void contentAffectsHash(@TempDir Path dir) throws Exception {
        Path a = dir.resolve("a.pdf");
        Path b = dir.resolve("b.pdf");
        Files.writeString(a, "hello", StandardCharsets.UTF_8);
        Files.writeString(b, "hellp", StandardCharsets.UTF_8);
        assertNotEquals(FileCheckpoint.hash(a, "v1"), FileCheckpoint.hash(b, "v1"));
    }

    @Test
    @DisplayName("标记完成后重新加载仍是 fresh；输出文件不在则不算 fresh")
    void markAndReload(@TempDir Path dir) throws Exception {
        Path store = dir.resolve("ckpt.jsonl");
        Path pdf = dir.resolve("a.pdf");
        Path out = dir.resolve("a-report.html");
        Files.writeString(pdf, "hello", StandardCharsets.UTF_8);
        String hash = FileCheckpoint.hash(pdf, "v1");

        FileCheckpoint ckpt = new FileCheckpoint(store);
        assertFalse(ckpt.isFresh("a.pdf", hash, out), "还没跑过，不该 fresh");

        Files.writeString(out, "<html></html>", StandardCharsets.UTF_8);
        ckpt.mark(new FileCheckpoint.Done("a.pdf", hash, "a-report.html", 3, 100,
                "2026-01-01T00:00:00Z", "CONTRACT", 2, 3, 0, 0, 0));

        FileCheckpoint reloaded = new FileCheckpoint(store);
        assertTrue(reloaded.isFresh("a.pdf", hash, out), "跑过且内容没变，应 fresh");
        assertFalse(reloaded.isFresh("a.pdf", FileCheckpoint.hash(pdf, "v2"), out),
                "版本变了就不该 fresh");
        assertEquals(1, reloaded.size());
    }
}
