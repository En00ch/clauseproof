package com.enoch.docproof.tools;

import com.enoch.docproof.detect.ThresholdDetector.Violation;
import com.enoch.docproof.llm.AmbiguityResolver;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.pipeline.DocExtractor;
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
 * 字段抽取 + 越界检测的命令行入口。
 * <p>用法：{@code ExtractMain <样本目录> [输出前缀]}
 * <p>输出两个文件：{@code <前缀>-fields.csv}、{@code <前缀>-violations.csv}。
 * <p>
 * 这里<b>只做四件事</b>：找文件 → 逐份调用 {@link DocExtractor} → 汇总统计 → 写 CSV。
 * 真正的业务逻辑在 {@code pipeline.DocExtractor} 里。
 */
public final class ExtractMain {

    private static final String[] SCHEMAS = {"contract.yaml", "trade-notice.yaml"};

    public static void main(String[] args) throws IOException {
        args = new String[]{"F:\\workspace-dsh\\docproof\\test\\contract"};
        Path dir = Path.of(args.length > 0 ? args[0] : "samples");
        String prefix = args.length > 1 ? args[1] : "extract";

        List<DocSchema> schemas = new ArrayList<>();
        for (String name : SCHEMAS) {
            schemas.add(SchemaLoader.loadResource(name));
        }
        DocExtractor extractor = new DocExtractor(schemas, new AmbiguityResolver(LlmClient.fromConfig()));

        List<Path> pdfs = listPdfs(dir);
        List<DocExtractor.FieldValue> allValues = new ArrayList<>();
        List<VioRow> allViolations = new ArrayList<>();
        Map<String, Integer> fieldHits = new LinkedHashMap<>();
        Map<String, Integer> violationHits = new LinkedHashMap<>();
        int typedDocs = 0;
        int llmCalls = 0;
        long llmTokens = 0;
        long llmMs = 0;

        for (Path pdf : pdfs) {
            String docId = dir.relativize(pdf).toString().replace('\\', '/');
            DocExtractor.Result r;
            try {
                r = extractor.extract(pdf, docId);
            } catch (Exception e) {
                System.err.println("[skip] " + docId + " → " + e.getClass().getSimpleName() + ": " + e.getMessage());
                continue;
            }
            if (!"UNKNOWN".equals(r.docType())) {
                typedDocs++;
            }
            allValues.addAll(r.values());
            r.violations().forEach(v -> allViolations.add(new VioRow(docId, v)));
            r.fieldsSeen().forEach(f -> fieldHits.merge(f, 1, Integer::sum));
            for (Violation v : r.violations()) {
                violationHits.merge(v.ruleId() + "(" + v.field() + ")", 1, Integer::sum);
            }
            llmCalls += r.llmCalls();
            llmTokens += r.llmTokens();
            llmMs += r.llmMs();
        }

        writeFields(Path.of(prefix + "-fields.csv"), allValues);
        writeViolations(Path.of(prefix + "-violations.csv"), allViolations);

        System.out.println("=== 字段抽取 + 越界检测 ===");
        System.out.printf("扫描文档        : %d（可判类型 %d）%n", pdfs.size(), typedDocs);
        System.out.printf("抽出字段次数    : %d 个值%n", allValues.size());
        System.out.printf("模型调用        : %d 次 / %d tokens / %.1f 秒%n", llmCalls, llmTokens, llmMs / 1000.0);
        System.out.println("各字段命中文档数:");
        fieldHits.entrySet().stream()
                .sorted((a, b) -> b.getValue() - a.getValue())
                .forEach(e -> System.out.printf("  %-14s %d%n", e.getKey(), e.getValue()));
        System.out.println("越界命中:");
        if (violationHits.isEmpty()) {
            System.out.println("  （无）");
        } else {
            violationHits.forEach((k, v) -> System.out.printf("  %-20s %d%n", k, v));
        }
        System.out.println("输出            : " + prefix + "-fields.csv / " + prefix + "-violations.csv");
    }

    private static List<Path> listPdfs(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir, 4)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(Path::toString))
                    .collect(Collectors.toList());
        }
    }

    private static void writeFields(Path out, List<DocExtractor.FieldValue> rows) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write("doc,field,value,quote,page,start_incl,end_incl,source,status,kind");
            w.newLine();
            for (DocExtractor.FieldValue r : rows) {
                w.write(String.join(",", esc(r.doc()), esc(r.field()), esc(r.value()), esc(r.quote()),
                        String.valueOf(r.page()), String.valueOf(r.startIncl()),
                        String.valueOf(r.endIncl()), r.source(), r.status(), r.kind()));
                w.newLine();
            }
        }
    }

    private record VioRow(String doc, Violation v) {
    }

    private static void writeViolations(Path out, List<VioRow> rows) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write("doc,rule_id,field,actual,limit,basis,page,start_incl,end_incl");
            w.newLine();
            for (VioRow row : rows) {
                Violation r = row.v();
                w.write(String.join(",", esc(row.doc()), r.ruleId(), esc(r.field()),
                        r.actual().toPlainString(), r.limit().toPlainString(), esc(r.basis()),
                        String.valueOf(r.page()), String.valueOf(r.startIncl()),
                        String.valueOf(r.endIncl())));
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
