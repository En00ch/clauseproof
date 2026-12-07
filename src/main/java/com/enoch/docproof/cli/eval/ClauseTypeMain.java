package com.enoch.docproof.cli.eval;

import com.enoch.docproof.clause.ClauseType;
import com.enoch.docproof.clause.ClauseType.Type;
import com.enoch.docproof.clause.ClauseType.Verdict;
import com.enoch.docproof.llm.LlmClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评测评�：判断"这段文字是不是约定"。
 * <p>用法：{@code ClauseTypeMain <句子csv> <标注csv>}
 * <p>句子 csv 由 {@link PairSampleDump} 产出（doc,page,startIncl,endIncl,quote）；
 * 标注 csv 是 idx,label,note，按句子 csv 的行序对应。
 * <p>输出：准确率 + 混淆矩阵 + 错判明细（带原文），便于人工看"为什么错"。
 */
public final class ClauseTypeMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: ClauseTypeMain <句子csv> <标注csv>");
            return;
        }
        List<String[]> segs = readCsv(Path.of(args[0]));
        List<String[]> labels = readCsv(Path.of(args[1]));

        Map<Integer, String> labelByIdx = new LinkedHashMap<>();
        for (String[] row : labels) {
            if (row.length < 2) {
                continue;
            }
            try {
                labelByIdx.put(Integer.parseInt(row[0].trim()), row[1].trim());
            } catch (NumberFormatException ignored) {
                // 表头
            }
        }

        List<String> quotes = new ArrayList<>();
        List<String> gold = new ArrayList<>();
        for (int i = 0; i < segs.size(); i++) {
            String label = labelByIdx.get(i + 1);
            if (label == null) {
                continue;
            }
            quotes.add(segs.get(i)[4]);
            gold.add(label);
        }

        System.out.printf("样本 %d 条（约定 %d / 非约定 %d）%n",
                gold.size(),
                gold.stream().filter("CLAUSE"::equals).count(),
                gold.stream().filter("NON_CLAUSE"::equals).count());

        long t0 = System.nanoTime();
        List<Verdict> pred = new ClauseType(LlmClient.fromConfig()).classify(quotes);
        long ms = (System.nanoTime() - t0) / 1_000_000L;

        int hit = 0;
        int[][] matrix = new int[2][2];
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < gold.size(); i++) {
            Type g = "CLAUSE".equals(gold.get(i)) ? Type.CLAUSE : Type.NON_CLAUSE;
            Type p = pred.get(i).type();
            matrix[g.ordinal()][p.ordinal()]++;
            if (g == p) {
                hit++;
            } else {
                String q = quotes.get(i).replace("\n", " ");
                if (q.length() > 90) {
                    q = q.substring(0, 90) + "…";
                }
                errors.add(String.format("  期望=%s 判成=%s | %s", g, p, q));
            }
        }

        System.out.printf("耗时 %d ms%n", ms);
        System.out.printf("准确率: %d / %d (%.0f%%)%n", hit, gold.size(), 100.0 * hit / gold.size());
        System.out.println("混淆矩阵（行=期望，列=判出）:");
        System.out.println("            CLAUSE  NON_CLAUSE");
        System.out.printf("  CLAUSE      %4d       %4d%n", matrix[0][0], matrix[0][1]);
        System.out.printf("  NON_CLAUSE  %4d       %4d%n", matrix[1][0], matrix[1][1]);

        if (errors.isEmpty()) {
            System.out.println("错判: 无");
        } else {
            System.out.println("错判 " + errors.size() + " 条:");
            errors.forEach(System.out::println);
        }
    }

    private static List<String[]> readCsv(Path p) throws Exception {
        List<String[]> rows = new ArrayList<>();
        for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            rows.add(parseLine(line));
        }
        if (!rows.isEmpty()) {
            rows.remove(0);   // 表头
        }
        return rows;
    }

    /** 极简 CSV 解析：支持双引号包裹与 "" 转义（句子里有逗号） */
    private static String[] parseLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuote) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuote = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                inQuote = true;
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out.toArray(new String[0]);
    }
}
