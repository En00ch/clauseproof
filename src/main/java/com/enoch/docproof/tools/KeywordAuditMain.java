package com.enoch.docproof.tools;

import com.enoch.docproof.classify.DocTypeClassifier;
import com.enoch.docproof.classify.DocTypeClassifier.Classification;
import com.enoch.docproof.extract.FieldExtractor;
import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.Segment;
import com.enoch.docproof.parse.TextNormalizer;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;
import com.enoch.docproof.text.TextSearch;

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
 * 诊断工具（不是产品代码）：摸底关键词覆盖。
 * <p>对每份文档、每个字段/清单项，输出「窗口数 / 抽到的值数 / 关键词命中次数」。
 * <p>用途：找"0 窗口"的字段——那就是关键词没覆盖到的地方。
 */
public final class KeywordAuditMain {

    private static final String[] SCHEMAS = {"contract.yaml", "trade-notice.yaml"};

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args.length > 0 ? args[0] : "samples");
        String prefix = args.length > 1 ? args[1] : "audit";

        List<DocSchema> schemas = new ArrayList<>();
        for (String name : SCHEMAS) {
            schemas.add(SchemaLoader.loadResource(name));
        }

        List<Path> pdfs;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            pdfs = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(Path::toString))
                    .collect(Collectors.toList());
        }

        List<String[]> fieldRows = new ArrayList<>();
        List<String[]> checkRows = new ArrayList<>();
        Map<String, Integer> zeroField = new LinkedHashMap<>();
        Map<String, Integer> zeroCheck = new LinkedHashMap<>();
        Map<String, Integer> docFieldTotal = new LinkedHashMap<>();

        for (Path pdf : pdfs) {
            String doc = dir.relativize(pdf).toString().replace('\\', '/');
            try {
                ParseResult parsed = PdfParser.parse(pdf);
                List<NormalizedText> pages = new ArrayList<>();
                StringBuilder full = new StringBuilder();
                for (var page : parsed.pages()) {
                    NormalizedText nt = TextNormalizer.normalize(page.text());
                    pages.add(nt);
                    full.append(nt.normText()).append('\n');
                }
                String normAll = full.toString();

                Classification c = DocTypeClassifier.classify(schemas, normAll);
                DocSchema schema = schemas.stream()
                        .filter(s -> s.docType().equals(c.docType()))
                        .findFirst().orElse(null);
                if (schema == null) {
                    continue;
                }
                docFieldTotal.merge(c.docType(), 1, Integer::sum);

                for (DocSchema.FieldDef def : schema.fields()) {
                    List<Segment> segs = new ArrayList<>();
                    int kwHits = 0;
                    for (String kw : def.keywords()) {
                        kwHits += TextSearch.count(normAll, kw);
                    }
                    for (int i = 0; i < pages.size(); i++) {
                        segs.addAll(SegmentLocator.locate(pages.get(i), i + 1, def.keywords()));
                    }
                    int values = 0;
                    if (def.ruleBased()) {
                        FieldExtractor.Extracted ex = FieldExtractor.extract(def, segs);
                        values = ex == null ? 0 : ex.values().size();
                    }
                    fieldRows.add(new String[]{doc, c.docType(), def.name(),
                            String.valueOf(segs.size()), String.valueOf(values), String.valueOf(kwHits)});
                    if (segs.isEmpty()) {
                        zeroField.merge(def.name(), 1, Integer::sum);
                    }
                }

                for (DocSchema.ChecklistItem it : schema.missingCheck()) {
                    int hits = TextSearch.countAny(normAll, it.keywords());
                    checkRows.add(new String[]{doc, c.docType(), it.item(), String.valueOf(hits)});
                    if (hits == 0) {
                        zeroCheck.merge(it.item(), 1, Integer::sum);
                    }
                }
            } catch (Exception e) {
                System.err.println("[skip] " + doc + " → " + e.getMessage());
            }
        }

        write(Path.of(prefix + "-fields.csv"),
                List.of("doc", "doc_type", "field", "segments", "values", "keyword_hits"), fieldRows);
        write(Path.of(prefix + "-checks.csv"),
                List.of("doc", "doc_type", "item", "hits"), checkRows);

        int total = docFieldTotal.values().stream().mapToInt(Integer::intValue).sum();
        System.out.println("=== 关键词覆盖摸底 ===");
        System.out.printf("可判类型文档    : %d  分布 %s%n", total, docFieldTotal);
        System.out.println("\n字段「0 窗口」的文档数（越大越说明关键词没覆盖）:");
        if (zeroField.isEmpty()) {
            System.out.println("  （无）");
        } else {
            zeroField.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
                    .forEach(e -> System.out.printf("  %-14s %d / %d%n", e.getKey(), e.getValue(), total));
        }
        System.out.println("\n清单项「0 命中」的文档数:");
        if (zeroCheck.isEmpty()) {
            System.out.println("  （无）");
        } else {
            zeroCheck.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
                    .forEach(e -> System.out.printf("  %-14s %d / %d%n", e.getKey(), e.getValue(), total));
        }
        System.out.println("\n输出: " + prefix + "-fields.csv / " + prefix + "-checks.csv");
    }

    private static void write(Path out, List<String> header, List<String[]> rows) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write(String.join(",", header));
            w.newLine();
            for (String[] r : rows) {
                w.write(String.join(",", r));
                w.newLine();
            }
        }
    }
}
