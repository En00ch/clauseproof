package com.enoch.docproof.web;

import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 上传文件的落盘规则。
 *
 * <p><b>按内容哈希命名</b>：同一个 PDF 传十次只占一份空间，而且和幂等键天然对齐
 * （doc 表的 `file_sha256` 唯一约束就是靠它去重）。
 *
 * <p><b>分两级目录</b>：`uploads/ab/abcdef…pdf`，避免单目录塞几万个文件时
 * 文件系统变慢。
 */
public final class UploadStore {

    private final Path root;

    public UploadStore(String root) {
        this.root = Path.of(root);
    }

    /** 保存上传文件，返回 (落盘路径, sha256) */
    public Saved save(MultipartFile file) throws IOException {
        byte[] bytes = file.getBytes();
        String sha = sha256(bytes);
        Path dir = root.resolve(sha.substring(0, 2));
        Files.createDirectories(dir);
        Path target = dir.resolve(sha + ".pdf");
        if (!Files.exists(target)) {
            Files.write(target, bytes);
        }
        return new Saved(target, sha, file.getOriginalFilename(), bytes.length);
    }

    public record Saved(Path path, String sha256, String originalName, long size) {
    }

    private static String sha256(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
