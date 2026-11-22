package com.enoch.docproof.tools;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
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
 * contract/gov-01.pdf,payment,"0.25,0.25,0.25,0.25",WRITTEN,按季度支付，每季 25%
 * contract/table-01.pdf,payment,ABSENT,ABSENT,原文只写 30%，余款无数字
 * </pre>
 * {@code expected} 取 {@code ABSENT} 表示"原文没有这个字段"；{@code basis} 见下方常量。
 */
public final class EvalMain {

    /** 原文明确写出的值 */
    public static final String BASIS_WRITTEN = "WRITTEN";
    /** 需要推断才能得到的值（比如"按季度支付"推出 4 期） */
    public static final String BASIS_INFERRED = "INFERRED";
    /** 原文没有该字段 */
    public static final String BASIS_ABSENT = "ABSENT";
    /** 还没标，跳过 */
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

        // 抽取结果：只认 status=OK 的，且同 (doc,field) 只保留第一个
        Map<String, String> actual = new LinkedHashMap<>();
        Map<String, String> actualStatus = new LinkedHashMap<>();
        try (BufferedReader r = Files.newBufferedReader(fieldsCsv, StandardCharsets.UTF_8)) {
            String header = r.readLine();
            if (header == null) {
                System.out.println("fields.csv 是空的");
                return;
            }
            String[] cols = splitCsv(header.replace("\uFEFF", ""));
            int iDoc = idx(cols, "doc");
            int iField = idx(cols, "field");
            int iValue = idx(cols, "value");
            int iStatus = idx(cols, "status");
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String[] c = splitCsv(line);
                if (c.length <= Math.max(iStatus, Math.max(iDoc, iField))) {
                    continue;
                }
                String key = c[iDoc] + "|" + c[iField];
                // 先记录"见过这个字段"，再决定值
                actualStatus.putIfAbsent(key, c[iStatus]);
                if ("OK".equals(c[iStatus]) && !actual.containsKey(key)) {
                    actual.put(key, c[iValue]);
                }
            }
        }

        List<Row> rows = new ArrayList<>();
        Map<String, int[]> byBasis = new LinkedHashMap<>();
        int labeled = 0;
        int hit = 0;

        try (BufferedReader r = Files.newBufferedReader(expectCsv, StandardCharsets.UTF_8)) {
            String header = r.readLine();
            if (header == null) {
                System.out.println("expected.csv 是空的");
                return;
            }
            String[] cols = splitCsv(header.replace("\uFEFF", ""));
            int iDoc = idx(cols, "doc");
            int iField = idx(cols, "field");
            int iExp = idx(cols, "expected");
            int iBasis = idx(cols, "basis");
            int iNote = idx(cols, "note");
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String[] c = splitCsv(line);
                String doc = at(c, iDoc);
                String field = at(c, iField);
                String exp = at(c, iExp);
                String basis = at(c, iBasis);
                String note = at(c, iNote);

                if (basis == null || basis.isBlank() || BASIS_PENDING.equalsIgnoreCase(basis)) {
                    continue;
                }
                labeled++;

                String key = doc + "|" + field;
                String got = actual.get(key);
                String status = actualStatus.get(key);
                boolean pass = ABSENT.equalsIgnoreCase(exp) ? (got == null) : equalsValue(exp, got);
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
        }

        write(out, rows);

        System.out.println("=== 抽取评测 ===");
        System.out.printf("已标注条数      : %d%n", labeled);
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

    /** 值比较：忽略空白，多值按英文逗号归一 */
    private static boolean equalsValue(String expected, String actual) {
        if (actual == null) {
            return false;
        }
        return norm(expected).equals(norm(actual));
    }

    private static String norm(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace("，", ",").replace(" ", "").replace("\"", "").trim();
        while (t.contains(",,")) {
            t = t.replace(",,", ",");
        }
        return t;
    }

    private static String at(String[] c, int i) {
        return (i >= 0 && i < c.length) ? c[i].trim() : "";
    }

    private static int idx(String[] cols, String name) {
        for (int i = 0; i < cols.length; i++) {
            if (cols[i].trim().equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    /** 够用的 CSV 拆分：支持双引号包裹和 "" 转义 */
    private static String[] splitCsv(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        sb.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    sb.append(ch);
                }
            } else if (ch == '"') {
                quoted = true;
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
