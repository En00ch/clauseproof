package com.enoch.docproof.checkpoint;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 断点续跑 / 幂等：记住"哪份文档已经跑完、内容没变过"。
 *
 * <p><b>为什么需要</b>：批量跑 70 份要几分钟，中途接口抖动或断网就得从头再来——
 * 而模型调用是花钱的，重跑一遍等于重复计费。
 *
 * <p><b>判据是内容哈希，不是修改时间</b>：mtime 会被复制/解压改掉，
 * 用哈希才能保证"这份 PDF 真没变"。哈希里还混了<b>流水线版本</b>——
 * 代码改了（比如换了 prompt），旧报告就该作废，不能因为文件没变就复用。
 */
public final class FileCheckpoint {

    /** 一条完成记录 */
    public record Done(String doc, String sha256, String output, long calls, long tokens, String at,
                       String docType, int pages, int values, long missing, long suspect, int violations) {
    }

    private final Path file;
    private final Map<String, Done> cache = new LinkedHashMap<>();

    public FileCheckpoint(Path file) throws IOException {
        this.file = file;
        if (Files.exists(file)) {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                Done d = new Done(field(line, "doc"), field(line, "sha256"), field(line, "output"),
                        num(line, "calls"), num(line, "tokens"), field(line, "at"),
                        field(line, "docType"), (int) num(line, "pages"), (int) num(line, "values"),
                        num(line, "missing"), num(line, "suspect"), (int) num(line, "violations"));
                cache.put(d.doc(), d);
            }
        }
    }

    /**
     * 这份文档是否已经跑完且内容未变。
     *
     * @param doc  文档名
     * @param hash 当前 PDF 的哈希（含流水线版本）
     * @param out  报告输出路径
     */
    public boolean isFresh(String doc, String hash, Path out) {
        Done d = cache.get(doc);
        return d != null && d.sha256().equals(hash) && Files.exists(out);
    }

    /** 记录完成 */
    public synchronized void mark(Done d) throws IOException {
        cache.put(d.doc(), d);
        Files.createDirectories(file.getParent());
        String line = "{\"doc\":\"" + esc(d.doc()) + "\",\"sha256\":\"" + esc(d.sha256())
                + "\",\"output\":\"" + esc(d.output()) + "\",\"calls\":" + d.calls()
                + ",\"tokens\":" + d.tokens() + ",\"at\":\"" + esc(d.at()) + "\""
                + ",\"docType\":\"" + esc(d.docType()) + "\",\"pages\":" + d.pages()
                + ",\"values\":" + d.values() + ",\"missing\":" + d.missing()
                + ",\"suspect\":" + d.suspect() + ",\"violations\":" + d.violations() + "}\n";
        Files.writeString(file, line, StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
    }

    /** 全部完成记录（用于生成汇总页） */
    public java.util.Collection<Done> all() {
        return cache.values();
    }

    /** 已完成条数 */
    public int size() {
        return cache.size();
    }

    /**
     * 计算"内容 + 流水线版本"的哈希。
     * <p>把版本串掺进来：代码或提示词一改，旧结果自动失效——不然会出现
     * "文档没变但逻辑变了，结果还在用旧的"这种最难发现的错误。
     */
    public static String hash(Path pdf, String pipelineVersion) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(Files.readAllBytes(pdf));
            md.update((byte) 0);
            md.update(pipelineVersion.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            throw new IOException("计算哈希失败: " + e.getMessage(), e);
        }
    }

    private static String field(String json, String key) {
        String needle = "\"" + key + "\":\"";
        int i = json.indexOf(needle);
        if (i < 0) {
            return "";
        }
        i += needle.length();
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '\\' && i < json.length()) {
                sb.append(json.charAt(i++));
                continue;
            }
            if (c == '"') {
                break;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static long num(String json, String key) {
        String needle = "\"" + key + "\":";
        int i = json.indexOf(needle);
        if (i < 0) {
            return 0;
        }
        i += needle.length();
        int start = i;
        while (i < json.length() && Character.isDigit(json.charAt(i))) {
            i++;
        }
        try {
            return Long.parseLong(json.substring(start, i));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }
}
