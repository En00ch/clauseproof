package com.enoch.docproof.config;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * 流水线版本：<b>编译产物的内容指纹</b>。
 *
 * <p><b>为什么不能用常量</b>：幂等键 = 文档哈希 + 流水线版本。版本写死成 {@code "w7-1"}，
 * 改了 prompt 或解析逻辑却忘了改版本号，就会<b>静默复用旧结果</b>——
 * 这是最难发现的一类错误（结果看起来"对"，只是因为代码没生效）。
 *
 * <p><b>为什么不用 pom 版本</b>：pom 版本按发版走，一次提交改不了它，同样会漏。
 *
 * <p><b>为什么用 class 文件指纹</b>：提示词就写在 Java 代码里，所以"代码变了"与
 * "行为变了"高度一致；而 class 内容对无意义的重编译（改注释、调格式）不敏感。
 * 代价是启动时扫一遍 class 文件——200 来个文件，毫秒级。
 */
public final class Version {

    private static volatile String cached;

    private Version() {
    }

    /**
     * 当前流水线版本，形如 {@code c3a1f0e2}（8 位十六进制）。
     * <p>取不到编译产物时返回 {@code "dev"}——宁可让缓存全部失效，也不要复用可能的旧结果。
     */
    public static String pipeline() {
        // 显式覆盖：开发时反复重编译会让指纹一直变、缓存全部失效（等于重复计费）。
        // 明确知道"只改了注释/版式"时，用 -Ddocproof.pipeline.version=xxx 指定旧值复用。
        String override = System.getProperty("docproof.pipeline.version", "").trim();
        if (!override.isEmpty()) {
            return override;
        }
        String v = cached;
        if (v != null) {
            return v;
        }
        synchronized (Version.class) {
            if (cached == null) {
                cached = compute();
            }
            return cached;
        }
    }

    private static String compute() {
        try {
            Path root = codeSource();
            if (root == null || !Files.exists(root)) {
                return "dev";
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            if (Files.isDirectory(root)) {
                // 按路径排序后逐个喂内容：顺序稳定，结果才可复现
                List<Path> files = new ArrayList<>();
                try (Stream<Path> st = Files.walk(root)) {
                    st.filter(p -> p.toString().endsWith(".class")
                                    // schema/*.yaml 定义字段与提示词，改了同样改变行为，
                                    // 必须进指纹——否则改 schema 会静默复用旧结果（实测踩过）
                                    || isSchemaResource(root, p))
                            .forEach(files::add);
                }
                files.sort(Path::compareTo);
                for (Path p : files) {
                    md.update(root.relativize(p).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    md.update(Files.readAllBytes(p));
                }
            } else {
                md.update(Files.readAllBytes(root));
            }
            return HexFormat.of().formatHex(md.digest()).substring(0, 8);
        } catch (IOException | URISyntaxException | java.security.NoSuchAlgorithmException e) {
            return "dev";
        }
    }

    /** 当前代码的来源目录（target/classes）或 jar */
    private static Path codeSource() throws URISyntaxException {
        var src = Version.class.getProtectionDomain().getCodeSource();
        if (src == null || src.getLocation() == null) {
            return null;
        }
        return Path.of(src.getLocation().toURI());
    }

    /** 是否是要计入指纹的 schema 资源 */
    private static boolean isSchemaResource(Path root, Path p) {
        String rel = root.relativize(p).toString().replace('\\', '/');
        return rel.startsWith("schema/") && !Files.isDirectory(p);
    }
}
