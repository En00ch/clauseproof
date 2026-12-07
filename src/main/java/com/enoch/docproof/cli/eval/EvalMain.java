package com.enoch.docproof.cli.eval;

import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评测：把抽取结果和人工标注的答案逐条比对。
 * <p>用法：{@code EvalMain <fields.csv> <expected.csv> [输出csv]}
 * <p>为什么分成两步（先跑抽取、再比对）：抽取要调模型、要等；比对是纯计算。
 * 分开之后，标签改了不用重跑模型，同一个 fields.csv 可以反复比对。
 * <p><b>expected.csv 格式</b>：
 * <pre>
 * doc,field,expected,basis,note
 * gov-01.pdf,payment,"0.25,0.25,0.25,0.25",WRITTEN,按季度支付，每季 25%
 * table-01.pdf,payment,ABSENT,ABSENT,原文只写 30%，余款无数字
 * </pre>
 * {@code expected} 取 {@code ABSENT} 表示"原文没有这个字段"。
 * <p><b>两条容易踩的坑</b>：
 * <ul>
 *   <li>引文里可能含换行，CSV 会出现跨行字段——不能逐行读，必须状态机解析</li>
 *   <li>{@code 0.30} 和 {@code 0.3} 是同一个数——数值按数值比</li>
 * </ul>
 */
public final class EvalMain {

    public static final String BASIS_WRITTEN = "WRITTEN";
    public static final String BASIS_INFERRED = "INFERRED";
    public static final String BASIS_ABSENT = "ABSENT";
    public static final String BASIS_PENDING = "PENDING";

    private static final String ABSENT = "ABSENT";

    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            System.out.println("用法: EvalMain <fields.csv> <expected.csv> [out.csv]");
            return;
        }
        Path fieldsCsv = Path.of(args[0]);
        Path expectCsv = Path.of(args[1]);
        Path out = Path.of(args.length > 2 ? args[2] : "eval-report.csv");

        Csv fcsv = readCsv(fieldsCsv);
        // 只把「原文写出」的值算进对比；「推断」的值单独计数，不参与命中判定
        Map<String, List<String>> writtenByKey = new LinkedHashMap<>();
        Map<String, Integer> derivedByKey = new LinkedHashMap<>();
        Map<String, String> actualStatus = new LinkedHashMap<>();
        for (String[] c : fcsv.rows()) {
            String doc = fcsv.col(c, "doc");
            String field = fcsv.col(c, "field");
            if (doc == null || field == null) {
                continue;
            }
            String key = doc + "|" + field;
            String st = fcsv.col(c, "status");
            if (st != null) {
                actualStatus.putIfAbsent(key, st);
            }
            if (!"OK".equals(st)) {
                continue;
            }
            String kind = fcsv.col(c, "kind");
            String value = fcsv.col(c, "value");
            if ("DERIVED".equals(kind)) {
                derivedByKey.merge(key, 1, Integer::sum);
            } else if (value != null && !value.isBlank()) {
                writtenByKey.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
            }
        }

        Csv ecsv = readCsv(expectCsv);
        List<Row> rows = new ArrayList<>();
        Map<String, int[]> byBasis = new LinkedHashMap<>();
        int labeled = 0;
        int hit = 0;
        int totalDerived = 0;

        String mode = args.length > 3 ? args[3] : "dev";
        for (String[] c : ecsv.rows()) {
            String doc = ecsv.col(c, "doc");
            String field = ecsv.col(c, "field");
            String exp = ecsv.col(c, "expected");
            String basis = ecsv.col(c, "basis");
            String note = ecsv.col(c, "note");
            if (basis == null || basis.isBlank() || BASIS_PENDING.equalsIgnoreCase(basis)) {
                continue;
            }
            String split = ecsv.col(c, "split");
            if (!matchesMode(mode, split)) {
                continue;
            }
            labeled++;

            String key = doc + "|" + field;
            List<String> wl = writtenByKey.getOrDefault(key, List.of());
            String got = wl.isEmpty() ? null : String.join(",", wl);
            int derivedCount = derivedByKey.getOrDefault(key, 0);
            if (derivedCount > 0) {
                totalDerived += derivedCount;
            }
            String status = actualStatus.get(key);
            boolean pass = ABSENT.equalsIgnoreCase(exp)
                    ? (got == null && derivedCount == 0)
                    : equalsValue(exp, got);
            if (pass) {
                hit++;
            }
            int[] bucket = byBasis.computeIfAbsent(basis.toUpperCase(), k -> new int[2]);
            bucket[0]++;
            if (pass) {
                bucket[1]++;
            }
            rows.add(new Row(doc, field, exp, got == null ? "(无)" : got,
                    status == null ? "(未抽)" : status, pass ? "PASS" : "FAIL", basis, note));
        }

        write(out, rows);

        System.out.println("=== 抽取评测 [" + mode + "] ===");
        System.out.printf("已标注条数      : %d%n", labeled);
        System.out.printf("推断值(不计分)  : %d 个%n", totalDerived);
        System.out.printf("命中            : %d / %d (%.0f%%)%n",
                hit, labeled, labeled == 0 ? 0 : 100.0 * hit / labeled);
        if (!byBasis.isEmpty()) {
            System.out.println("按标注依据拆开:");
            byBasis.forEach((k, v) -> System.out.printf("  %-9s %d / %d%n", k, v[1], v[0]));
        }
        List<Row> fails = rows.stream().filter(x -> !"PASS".equals(x.result)).toList();
        if (!fails.isEmpty()) {
            System.out.println("未通过:");
            for (Row f : fails) {
                System.out.printf("  %s / %s  期望=%s  实际=%s%n", f.doc, f.field, f.expected, f.actual);
            }
        }
        System.out.println("报告已写入      : " + out.toAbsolutePath());
    }

    /** dev 跳过 holdout；holdout 只跑 holdout；all 全跑 */
    private static boolean matchesMode(String mode, String split) {
        boolean isHoldout = "holdout".equalsIgnoreCase(split == null ? "" : split.trim());
        if ("all".equalsIgnoreCase(mode)) {
            return true;
        }
        if ("holdout".equalsIgnoreCase(mode)) {
            return isHoldout;
        }
        return !isHoldout;
    }

    private static boolean equalsValue(String expected, String actual) {
        if (actual == null) {
            return false;
        }
        List<String> e = splitList(expected);
        List<String> a = splitList(actual);
        if (e.size() != a.size()) {
            return false;
        }
        for (int i = 0; i < e.size(); i++) {
            if (!sameToken(e.get(i), a.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameToken(String x, String y) {
        String a = x.trim();
        String b = y.trim();
        if (a.equals(b)) {
            return true;
        }
        try {
            return new BigDecimal(a).compareTo(new BigDecimal(b)) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static List<String> splitList(String s) {
        List<String> out = new ArrayList<>();
        for (String part : s.replace("，", ",").split(",")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** 一个 CSV 文件：表头 + 数据行 */
    private record Csv(List<String> header, List<String[]> rows) {
        String col(String[] row, String name) {
            for (int i = 0; i < header.size(); i++) {
                if (header.get(i).equalsIgnoreCase(name)) {
                    return i < row.length ? row[i].trim() : null;
                }
            }
            return null;
        }
    }

    /** 状态机解析：支持引号包裹、"" 转义、引号内换行 */
    private static Csv readCsv(Path p) throws IOException {
        String content = Files.readString(p, StandardCharsets.UTF_8);
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }
        List<String> header = new ArrayList<>();
        List<String[]> rows = new ArrayList<>();
        List<String> field = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        boolean any = false;

        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < content.length() && content.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cur.append(ch);
                }
                continue;
            }
            if (ch == '"') {
                quoted = true;
                any = true;
            } else if (ch == ',') {
                field.add(cur.toString());
                cur.setLength(0);
                any = true;
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < content.length() && content.charAt(i + 1) == '\n') {
                    i++;
                }
                if (any || cur.length() > 0) {
                    field.add(cur.toString());
                    cur.setLength(0);
                    any = false;
                    if (header.isEmpty()) {
                        for (String h : field) {
                            header.add(h.trim());
                        }
                    } else {
                        rows.add(field.toArray(new String[0]));
                    }
                    field.clear();
                }
            } else {
                cur.append(ch);
                any = true;
            }
        }
        if (any || cur.length() > 0) {
            field.add(cur.toString());
            rows.add(field.toArray(new String[0]));
        }
        return new Csv(header, rows);
    }

    private record Row(String doc, String field, String expected, String actual,
                       String status, String result, String basis, String note) {
    }

    private static void write(Path out, List<Row> rows) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write("doc,field,expected,actual,status,result,basis,note");
            w.newLine();
            for (Row r : rows) {
                w.write(String.join(",", esc(r.doc), esc(r.field), esc(r.expected), esc(r.actual),
                        esc(r.status), r.result, esc(r.basis), esc(r.note)));
                w.newLine();
            }
        }
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return (s.contains(",") || s.contains("\"") || s.contains("\n"))
                ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }
}
