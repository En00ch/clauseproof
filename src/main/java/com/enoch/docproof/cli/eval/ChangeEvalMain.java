package com.enoch.docproof.cli.eval;

import com.enoch.docproof.clause.ClauseType;
import com.enoch.docproof.investigate.ChangeJudge;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.retrieve.DocSearcher.PairHits;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * L5 变更审查评测：按 (pair, topic) 逐条跑链路，与期望结论比对。
 * <p>用法：{@code ChangeEvalMain <pair目录> <期望csv> [每侧条数=3]}
 * <p>期望 csv 字段：pair,topic,expected,note；expected ∈ NEW / MODIFIED / CONFLICT / PENDING。
 * <p>只统计带期望的条目（PENDING 跳过），输出准确率与错判明细。
 */
public final class ChangeEvalMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: ChangeEvalMain <pair目录> <期望csv> [每侧条数=3]");
            return;
        }
        Path dir = Path.of(args[0]);
        Path expectedCsv = Path.of(args[1]);
        int perSide = args.length > 2 ? Integer.parseInt(args[2]) : 3;

        DocSearcher searcher = DocSearcher.index(dir);
        LlmClient llm = LlmClient.fromConfig();
        ClauseType clauseType = new ClauseType(llm);
        ChangeJudge judge = new ChangeJudge(llm);

        List<String[]> rows = readCsv(expectedCsv);
        int total = 0;
        int hit = 0;
        int calls = 0;
        List<String> errors = new ArrayList<>();

        for (String[] r : rows) {
            String pair = r[0].trim();
            String topic = r[1].trim();
            String expected = r[2].trim().toUpperCase();
            String note = r.length > 3 ? r[3].trim() : "";
            if ("PENDING".equals(expected)) {
                continue;
            }
            String mainDoc = pair + "-main.pdf";
            String suppDoc = pair + "-supp.pdf";
            if (!searcher.docs().contains(mainDoc) || !searcher.docs().contains(suppDoc)) {
                System.out.printf("[skip] %s 不在索引里%n", pair);
                continue;
            }

            PairHits ph = searcher.searchPair(topic, mainDoc, suppDoc, perSide);
            List<Hit> mainClauses = keepClauses(clauseType, ph.a());
            List<Hit> suppClauses = keepClauses(clauseType, ph.b());
            calls += 2;
            ChangeJudge.Judgement j = judge.judge(topic, mainClauses, suppClauses);
            calls++;

            total++;
            boolean ok = j.verdict().name().equals(expected);
            if (ok) {
                hit++;
            } else {
                errors.add(String.format("  %s / %s 期望=%s 判成=%s | %s",
                        pair, topic, expected, j.verdict(), j.reason()));
            }
            System.out.printf("%s %-9s %-12s 期望=%-9s 判成=%-10s 主%d/补%d%s%n",
                    ok ? "√" : "×", pair, topic, expected, j.verdict(),
                    mainClauses.size(), suppClauses.size(),
                    note.isEmpty() ? "" : "  (" + note + ")");
        }

        System.out.printf("%n准确率: %d / %d (%.0f%%)   模型调用 %d 次%n",
                hit, total, total == 0 ? 0 : 100.0 * hit / total, calls);
        if (!errors.isEmpty()) {
            System.out.println("错判明细:");
            errors.forEach(System.out::println);
        }
    }

    private static List<Hit> keepClauses(ClauseType clauseType, List<Hit> hits) {
        if (hits.isEmpty()) {
            return List.of();
        }
        List<String> quotes = hits.stream().map(Hit::quote).toList();
        List<ClauseType.Verdict> verdicts = clauseType.classify(quotes);
        List<Hit> out = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            if (i < verdicts.size() && verdicts.get(i).type() == ClauseType.Type.CLAUSE) {
                out.add(hits.get(i));
            }
        }
        return out;
    }

    private static List<String[]> readCsv(Path p) throws Exception {
        List<String[]> rows = new ArrayList<>();
        for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            rows.add(parseLine(line));
        }
        if (!rows.isEmpty() && rows.get(0)[0].contains("pair")) {
            rows.remove(0);
        }
        return rows;
    }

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
