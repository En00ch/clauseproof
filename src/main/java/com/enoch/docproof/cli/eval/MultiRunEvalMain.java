package com.enoch.docproof.cli.eval;

import com.enoch.docproof.llm.AmbiguityResolver;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.pipeline.DocExtractor;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 多次运行取众数的评测。
 * <p>为什么需要：同一个模型、同一份 prompt，跑三次的结果会差 ±1 条。
 * 单次运行的准确率里混了噪声，**任何小于噪声的改进都测不出来**。
 * <p>做法：
 * <ol>
 *   <li>解析 + 判类型只做一次（不调模型），然后对同一份 Prepared 反复抽取 N 次</li>
 *   <li>每个 (文档, 字段) 取 N 次里出现最多的那个值（众数）</li>
 *   <li>同时报告"稳定率"——N 次里结果完全一致的字段占比</li>
 * </ol>
 * 用法：{@code MultiRunEvalMain <目录> <expected.csv> [次数=3]}
 */
public final class MultiRunEvalMain {

    private static final String[] SCHEMAS = {"contract.yaml", "trade-notice.yaml"};

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args.length > 0 ? args[0] : "samples");
        Path expected = Path.of(args.length > 1 ? args[1] : "eval/expected.csv");
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 3;

        List<DocSchema> schemas = new ArrayList<>();
        for (String name : SCHEMAS) {
            schemas.add(SchemaLoader.loadResource(name));
        }
        DocExtractor extractor = new DocExtractor(schemas,
                new AmbiguityResolver(LlmClient.fromConfig()));

        List<Path> pdfs;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            pdfs = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(Path::toString))
                    .collect(Collectors.toList());
        }

        // key = doc|field → 每次运行的取值
        Map<String, List<String>> history = new TreeMap<>();
        long totalMs = 0;
        int calls = 0;

        for (Path pdf : pdfs) {
            String docId = dir.relativize(pdf).toString().replace('\\', '/');
            DocExtractor.Prepared prepared;
            try {
                prepared = extractor.prepare(pdf);   // 只解析一次
            } catch (Exception e) {
                System.err.println("[skip] " + docId + " → " + e.getMessage());
                continue;
            }
            if (prepared.schema() == null) {
                continue;
            }
            List<String> fields = prepared.schema().fields().stream()
                    .filter(DocSchema.FieldDef::ruleBased)
                    .map(DocSchema.FieldDef::name)
                    .toList();

            for (int r = 0; r < runs; r++) {
                DocExtractor.Result res = extractor.extractFrom(prepared, docId);
                totalMs += res.llmMs();
                calls += res.llmCalls();
                Map<String, String> perField = summarize(res, fields);
                for (Map.Entry<String, String> e : perField.entrySet()) {
                    history.computeIfAbsent(docId + "|" + e.getKey(), k -> new ArrayList<>())
                            .add(e.getValue());
                }
                System.out.printf("  %-24s run %d/%d 完成%n", docId, r + 1, runs);
            }
        }

        // 众数
        Map<String, String> majority = new LinkedHashMap<>();
        int stable = 0;
        List<String> unstable = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : history.entrySet()) {
            List<String> vals = e.getValue();
            Map<String, Integer> freq = new LinkedHashMap<>();
            for (String v : vals) {
                freq.merge(v, 1, Integer::sum);
            }
            String best = freq.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey).orElse("ABSENT");
            majority.put(e.getKey(), best);
            if (freq.size() == 1) {
                stable++;
            } else {
                unstable.add(e.getKey() + " → " + vals);
            }
        }

        System.out.printf("%n调用 %d 次 / %.1f 秒 / 字段 %d 个%n",
                calls, totalMs / 1000.0, history.size());
        System.out.printf("稳定率: %d / %d (%.0f%%)%n",
                stable, history.size(), 100.0 * stable / Math.max(1, history.size()));
        if (!unstable.isEmpty()) {
            System.out.println("不稳定字段:");
            unstable.forEach(u -> System.out.println("  " + u));
        }

        // 与标注对比
        // dev / holdout 分开：holdout 只在里程碑跑，避免"用调参的数据考试"
        List<String> header = readHeader(expected);
        int iSplit = header.indexOf("split");
        String mode = args.length > 3 ? args[3] : "dev";
        int total = 0;
        int hit = 0;
        for (String[] c : readCsv(expected)) {
            String basis = c.length > 3 ? c[3].trim() : "";
            if (basis.isEmpty() || basis.equalsIgnoreCase("PENDING")) {
                continue;
            }
            String split = (iSplit >= 0 && iSplit < c.length) ? c[iSplit].trim() : "dev";
            if (!matchesMode(mode, split)) {
                continue;
            }
            String key = c[0].trim() + "|" + c[1].trim();
            if (!majority.containsKey(key)) {
                continue;
            }
            total++;
            String got = majority.get(key);
            boolean pass = "ABSENT".equalsIgnoreCase(c[2].trim())
                    ? "ABSENT".equals(got)
                    : sameValues(c[2].trim(), got);
            if (pass) {
                hit++;
            } else {
                System.out.printf("  ✗ %-34s 期望=%-20s 众数=%s%n", key, c[2].trim(), got);
            }
        }
        System.out.printf("%n众数命中[%s]: %d / %d (%.0f%%)%n", mode,
                hit, total, total == 0 ? 0 : 100.0 * hit / total);
    }

    /** 把一次抽取结果压成"每字段一个值"：WRITTEN 值按顺序拼接，没有就是 ABSENT */
    private static Map<String, String> summarize(DocExtractor.Result res, List<String> fields) {
        Map<String, List<String>> written = new LinkedHashMap<>();
        for (DocExtractor.FieldValue v : res.values()) {
            if ("OK".equals(v.status()) && v.written()) {
                written.computeIfAbsent(v.field(), k -> new ArrayList<>()).add(v.value());
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (String f : fields) {
            List<String> vals = written.get(f);
            out.put(f, (vals == null || vals.isEmpty()) ? "ABSENT" : canon(String.join(",", vals)));
        }
        return out;
    }

    /**
     * 数值规范化：{@code 0.30} 与 {@code 0.3}、{@code 1.0} 与 {@code 1.00} 是同一个值。
     * <p>不做这一步，稳定性统计会把纯粹格式差异算成"模型不稳定"（实测 5 个字段被误报）。
     */
    private static String canon(String value) {
        List<String> parts = split(value);
        if (parts.isEmpty()) {
            return "ABSENT";
        }
        List<String> out = new ArrayList<>(parts.size());
        for (String p : parts) {
            try {
                out.add(new java.math.BigDecimal(p).stripTrailingZeros().toPlainString());
            } catch (NumberFormatException e) {
                out.add(p);
            }
        }
        return String.join(",", out);
    }

    private static boolean sameValues(String exp, String got) {
        List<String> a = split(exp);
        List<String> b = split(got);
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            try {
                if (new java.math.BigDecimal(a.get(i)).compareTo(new java.math.BigDecimal(b.get(i))) != 0) {
                    return false;
                }
            } catch (NumberFormatException e) {
                if (!a.get(i).equals(b.get(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        for (String p : s.replace("，", ",").split(",")) {
            String t = p.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** 读表头（第一行） */
    private static List<String> readHeader(Path p) throws IOException {
        String content = Files.readString(p, StandardCharsets.UTF_8);
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }
        String first = content.split("\r?\n", 2)[0];
        List<String> out = new ArrayList<>();
        for (String s : parseLine(first)) {
            out.add(s.trim());
        }
        return out;
    }

    /** dev 模式跳过 holdout；holdout 模式只跑 holdout；all 全跑 */
    private static boolean matchesMode(String mode, String split) {
        boolean isHoldout = "holdout".equalsIgnoreCase(split);
        if ("all".equalsIgnoreCase(mode)) {
            return true;
        }
        if ("holdout".equalsIgnoreCase(mode)) {
            return isHoldout;
        }
        return !isHoldout;
    }

    private static List<String[]> readCsv(Path p) throws IOException {
        List<String[]> rows = new ArrayList<>();
        String content = Files.readString(p, StandardCharsets.UTF_8);
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }
        for (String line : content.split("\r?\n")) {
            if (line.isBlank()) {
                continue;
            }
            rows.add(parseLine(line));
        }
        if (!rows.isEmpty()) {
            rows.remove(0);   // 去表头
        }
        return rows;
    }

    private static String[] parseLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (q) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        sb.append('"');
                        i++;
                    } else {
                        q = false;
                    }
                } else {
                    sb.append(ch);
                }
            } else if (ch == '"') {
                q = true;
            } else if (ch == ',') {
                out.add(sb.toString());
                sb.setLength(0);
            } else {
                sb.append(ch);
            }
        }
        out.add(sb.toString());
        return out.toArray(new String[0]);
    }
}
