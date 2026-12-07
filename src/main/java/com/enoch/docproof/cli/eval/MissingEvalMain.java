package com.enoch.docproof.cli.eval;

import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.missing.MissingInvestigator;
import com.enoch.docproof.missing.MissingInvestigator.Finding;
import com.enoch.docproof.missing.MissingInvestigator.Status;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L3 缺失检测评测：与人工标注比对。
 * <p>用法：{@code MissingEvalMain <目录> <标注csv> [每项轮数=3]}
 * <p>三分类（MISSING / SUSPECT / PRESENT），输出准确率、混淆矩阵、错判明细。
 * <p><b>为什么 MISSING 与 SUSPECT 要分开看</b>：两者的报告措辞不同
 *（"缺失" vs "疑似缺失"），混淆的代价也不同——把 SUSPECT 说成 MISSING 是过度断言，
 * 反过来是漏报。
 */
public final class MissingEvalMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: MissingEvalMain <目录> <标注csv> [每项轮数=3]");
            return;
        }
        Path dir = Path.of(args[0]);
        Path labels = Path.of(args[1]);
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 3;

        DocSchema schema = SchemaLoader.loadResource("contract.yaml");
        LlmClient llm = LlmClient.fromConfig();
        int[] calls = new int[1];
        MissingInvestigator inv = new MissingInvestigator(llm, calls, runs);

        // 按文档分组，一份只索引一次
        Map<String, List<String[]>> byDoc = new LinkedHashMap<>();
        for (String[] r : readCsv(labels)) {
            byDoc.computeIfAbsent(r[0].trim(), k -> new ArrayList<>()).add(r);
        }

        int total = 0;
        int hit = 0;
        int[][] matrix = new int[3][3];
        List<String> errors = new ArrayList<>();

        for (var e : byDoc.entrySet()) {
            String doc = e.getKey();
            DocSearcher searcher = DocSearcher.index(dir, List.of(doc));
            List<Finding> findings = inv.check(schema, searcher, doc);
            Map<String, Finding> byItem = new LinkedHashMap<>();
            for (Finding f : findings) {
                byItem.put(f.item(), f);
            }
            for (String[] r : e.getValue()) {
                String item = r[1].trim();
                Status truth = Status.valueOf(r[2].trim());
                String note = r.length > 3 ? r[3].trim() : "";
                Finding f = byItem.get(item);
                if (f == null) {
                    System.out.printf("[skip] %s / %s 不在清单里%n", doc, item);
                    continue;
                }
                total++;
                matrix[truth.ordinal()][f.status().ordinal()]++;
                if (truth == f.status()) {
                    hit++;
                } else {
                    errors.add(String.format("  %s / %-10s 期望=%-8s 判成=%-8s | %s",
                            doc, item, truth, f.status(), trim(f.reason(), 70)));
                }
            }
        }

        System.out.printf("%n样本 %d 条，每项 %d 轮%n", total, runs);
        System.out.printf("准确率: %d / %d (%.0f%%)   模型调用 %d 次%n",
                hit, total, total == 0 ? 0 : 100.0 * hit / total, calls[0]);
        System.out.println("混淆矩阵（行=标注，列=判出）:");
        System.out.println("              MISSING  SUSPECT  PRESENT");
        String[] names = {"MISSING", "SUSPECT", "PRESENT"};
        for (int i = 0; i < 3; i++) {
            System.out.printf("  %-10s %8d %8d %8d%n", names[i], matrix[i][0], matrix[i][1], matrix[i][2]);
        }
        if (!errors.isEmpty()) {
            System.out.println("错判 " + errors.size() + " 条:");
            errors.forEach(System.out::println);
        }
    }

    private static String trim(String s, int n) {
        if (s == null) {
            return "";
        }
        String t = s.replace("\n", " ").strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    private static List<String[]> readCsv(Path p) throws Exception {
        List<String[]> rows = new ArrayList<>();
        for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            rows.add(split(line));
        }
        if (!rows.isEmpty() && rows.get(0)[0].contains("doc")) {
            rows.remove(0);
        }
        return rows;
    }

    /** 支持引号包裹与 "" 转义（note 里有逗号） */
    private static String[] split(String line) {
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
