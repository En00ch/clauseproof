package com.enoch.docproof.tools;

import com.enoch.docproof.classify.DocTypeClassifier;
import com.enoch.docproof.classify.DocTypeClassifier.Classification;
import com.enoch.docproof.detect.MissingDetector;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.TextNormalizer;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * W1 第二段：判类型 + 缺失检测，输出 {@code check-report.csv}。
 * <p>用法：{@code CheckMain <样本目录> [输出csv]}
 * <p>全部 0 次模型调用——这一段的结论完全确定、可复现。
 */
public final class CheckMain {

    private static final String[] SCHEMAS = {"contract.yaml", "trade-notice.yaml"};

    public static void main(String[] args) throws IOException {
        args = new String[]{"F:\\workspace-dsh\\docproof\\test\\contract"};
        Path dir = Path.of(args.length > 0 ? args[0] : "samples");
        Path out = Path.of(args.length > 1 ? args[1] : "check-report.csv");

        List<DocSchema> schemas = new ArrayList<>();
        for (String name : SCHEMAS) {
            schemas.add(SchemaLoader.loadResource(name));
        }
        System.out.println("已加载 schema: " + schemas.stream()
                .map(s -> s.docType() + "(" + s.missingCheck().size() + "项)")
                .collect(Collectors.joining(", ")));

        List<Path> pdfs;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            pdfs = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(p -> p.toString()))
                    .collect(Collectors.toList());
        }

        List<Row> rows = new ArrayList<>();
        Map<String, Integer> typeCount = new LinkedHashMap<>();
        Map<String, Integer> missingFreq = new LinkedHashMap<>();
        int confidentCount = 0;
        int expectedCount = 0;
        int correctCount = 0;
        int confidentWrong = 0;   // 自信地判错 —— 这是最严重的情况
        int safeCount = 0;        // 判对 或 低置信（不自信地判，交给人工）

        for (Path pdf : pdfs) {
            Row row = new Row();
            row.doc = dir.relativize(pdf).toString().replace('\\', '/');
            // 目录名当作"期望类型"，用来算判类型准确率（contract/ → CONTRACT）
            row.expected = expectedFromFolder(pdf, dir);
            try {
                ParseResult parsed = PdfParser.parse(pdf);
                row.pages = parsed.pageCount();

                // 归一化后拼成一篇，用于检索（W1 只要命中次数，不需要跨页偏移）
                StringBuilder norm = new StringBuilder();
                for (var page : parsed.pages()) {
                    NormalizedText nt = TextNormalizer.normalize(page.text());
                    norm.append(nt.normText()).append('\n');
                }
                String normText = norm.toString();

                Classification c = DocTypeClassifier.classify(schemas, normText);
                row.docType = c.docType();
                row.confidence = Math.round(c.confidence() * 100) / 100.0;
                row.confident = c.confident();
                row.evidence = c.evidence().entrySet().stream()
                        .map(e -> e.getKey() + "x" + e.getValue())
                        .collect(Collectors.joining(";"));
                if (c.confident()) {
                    confidentCount++;
                }
                if (!row.expected.isEmpty()) {
                    expectedCount++;
                    // OTHER 类：只要系统"不自信"就算对（拒识成功）
                    boolean ok = "OTHER".equals(row.expected)
                            ? !c.confident()
                            : row.expected.equals(c.docType());
                    row.correct = ok;
                    if (ok) {
                        correctCount++;
                    }
                    if (!ok && c.confident()) {
                        confidentWrong++;
                    }
                    if (ok || !c.confident()) {
                        safeCount++;
                    }
                }
                typeCount.merge(c.docType(), 1, Integer::sum);

                // UNKNOWN 是合法结果（两类闸门都没过）——这时不做缺失检测
                DocSchema schema = schemas.stream()
                        .filter(s -> s.docType().equals(c.docType()))
                        .findFirst().orElse(null);
                if (schema == null) {
                    row.missingCount = 0;
                    row.missingItems = "";
                } else {
                    List<MissingDetector.Finding> missing = MissingDetector.detect(schema, normText);
                    row.missingCount = missing.size();
                    row.missingItems = missing.stream()
                            .map(MissingDetector.Finding::item)
                            .collect(Collectors.joining(";"));
                    for (var f : missing) {
                        missingFreq.merge(f.item(), 1, Integer::sum);
                    }
                }
            } catch (Exception e) {
                row.docType = "ERROR";
                row.evidence = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            rows.add(row);
        }

        writeCsv(out, rows);

        System.out.println("=== W1 类型识别 + 缺失检测 ===");
        System.out.printf("文档数          : %d%n", rows.size());
        System.out.printf("类型分布        : %s%n", typeCount);
        System.out.printf("置信(≥0.6)      : %d / %d%n", confidentCount, rows.size());
        if (expectedCount > 0) {
            System.out.printf("判类型准确率    : %d / %d (%.0f%%)%n",
                    correctCount, expectedCount, 100.0 * correctCount / expectedCount);
            System.out.printf("自信地判错      : %d  ← 必须为 0%n", confidentWrong);
            System.out.printf("判对或低置信兜底: %d / %d (%.0f%%)%n",
                    safeCount, expectedCount, 100.0 * safeCount / expectedCount);
        }
        System.out.printf("平均缺失项      : %.1f 条/份%n",
                rows.stream().mapToInt(r -> r.missingCount).average().orElse(0));
        System.out.println("缺失频次（哪个必备项最常缺）:");
        missingFreq.entrySet().stream()
                .sorted((a, b) -> b.getValue() - a.getValue())
                .forEach(e -> System.out.printf("  %-12s %d / %d%n", e.getKey(), e.getValue(), rows.size()));
        System.out.println("报告已写入      : " + out.toAbsolutePath());
    }

    private static void writeCsv(Path out, List<Row> rows) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write("doc,expected,doc_type,confidence,confident,correct,pages,missing_count,missing_items,evidence");
            w.newLine();
            for (Row r : rows) {
                w.write(String.join(",",
                        esc(r.doc), esc(r.expected), esc(r.docType),
                        String.valueOf(r.confidence), String.valueOf(r.confident),
                        String.valueOf(r.correct),
                        String.valueOf(r.pages), String.valueOf(r.missingCount),
                        esc(r.missingItems), esc(r.evidence)));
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

    /** 目录名 → 期望类型；用于算判类型准确率 */
    private static String expectedFromFolder(Path pdf, Path root) {
        for (Path part : root.relativize(pdf)) {
            String s = part.toString().toLowerCase();
            if (s.equals("contract") || s.equals("contracts")) {
                return "CONTRACT";
            }
            if (s.equals("notice") || s.equals("notices")) {
                return "TRADE_NOTICE";
            }
            if (s.equals("other")) {
                // 第三种类型：不该被自信地判成合同或公告
                return "OTHER";
            }
        }
        return "";
    }

    private static final class Row {
        String doc;
        String expected = "";
        boolean correct;
        int pages;
        String docType = "";
        double confidence;
        boolean confident;
        int missingCount;
        String missingItems = "";
        String evidence = "";
    }
}
