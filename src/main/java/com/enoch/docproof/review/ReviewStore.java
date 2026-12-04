package com.enoch.docproof.review;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 复核记录：人对报告里每条结论的表态（接受 / 驳回 + 理由）。
 *
 * <p><b>为什么这是产品的最后一块</b>：报告给出结论只是单向输出。
 * 只有人标了"这条对/不对"，系统才知道自己错在哪，标注集也才有条件长大。
 * 没有这一步，评测集只能靠人从零标注——那是最慢的路径。
 *
 * <p>存储用 JSONL（一行一条），追加写、不覆盖：
 * 复核是流水，任何时候都能中断；用数据库反而要处理并发和迁移。
 */
public final class ReviewStore {

    /**
     * 一条复核记录。
     *
     * @param doc      文档名
     * @param item     清单项 / 字段名（报告里那一行的标识）
     * @param verdict  报告原本给出的结论（ACCEPT 时用来回填标注）
     * @param decision ACCEPT / REJECT
     * @param reason   驳回理由（接受时可为空）
     */
    public record Record(String doc, String item, String verdict, String decision,
                         String reason, String truth, String at) {
    }

    private final Path file;

    public ReviewStore(Path file) {
        this.file = file;
    }

    public synchronized void append(Record r) throws IOException {
        Files.createDirectories(file.getParent());
        String line = "{\"doc\":\"" + esc(r.doc()) + "\",\"item\":\"" + esc(r.item())
                + "\",\"verdict\":\"" + esc(r.verdict()) + "\",\"decision\":\"" + esc(r.decision())
                + "\",\"reason\":\"" + esc(r.reason()) + "\",\"truth\":\"" + esc(r.truth())
                + "\",\"at\":\"" + esc(r.at()) + "\"}\n";
        Files.writeString(file, line, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public List<Record> all() throws IOException {
        List<Record> out = new ArrayList<>();
        if (!Files.exists(file)) {
            return out;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            out.add(new Record(field(line, "doc"), field(line, "item"), field(line, "verdict"),
                    field(line, "decision"), field(line, "reason"), field(line, "truth"),
                    field(line, "at")));
        }
        return out;
    }

    /** 统计：接受多少、驳回多少 */
    public int[] stats() throws IOException {
        int accept = 0;
        int reject = 0;
        for (Record r : all()) {
            if ("ACCEPT".equalsIgnoreCase(r.decision())) {
                accept++;
            } else if ("REJECT".equalsIgnoreCase(r.decision())) {
                reject++;
            }
        }
        return new int[]{accept, reject};
    }

    /** 极简字段提取（我们写的就是扁平 JSON，不引库） */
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

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }

    public static String now() {
        return Instant.now().toString();
    }
}
