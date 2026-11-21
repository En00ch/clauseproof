package com.enoch.docproof.tools;

import com.enoch.docproof.classify.DocTypeClassifier;
import com.enoch.docproof.classify.DocTypeClassifier.Classification;
import com.enoch.docproof.detect.ThresholdDetector;
import com.enoch.docproof.detect.ThresholdDetector.Violation;
import com.enoch.docproof.extract.FieldExtractor;
import com.enoch.docproof.llm.AmbiguityResolver;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.Segment;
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
 * 字段抽取（规则 + 可选模型）+ 越界检测。
 * <p>用法：{@code ExtractMain <样本目录> [输出前缀] [--llm]}
 * <p>加 {@code --llm} 才会创建模型客户端——不加就是纯规则，方便对比。
 * <p><b>模型只在歧义时出场</b>：某字段规则抽到 ≥2 个值、且类型是百分比类，
 * 才把"命中最多"的那个窗口交给模型判断，每个字段最多 1 次调用。
 */
public final class ExtractMain {

    private static final String[] SCHEMAS = {"contract.yaml", "trade-notice.yaml"};

    public static void main(String[] args) throws IOException {
        boolean useLlm = false;
        List<String> pos = new ArrayList<>();
        for (String a : args) {
            if ("--llm".equals(a)) {
                useLlm = true;
            } else {
                pos.add(a);
            }
        }
        Path dir = Path.of(pos.size() > 0 ? pos.get(0) : "samples");
        String prefix = pos.size() > 1 ? pos.get(1) : "extract";

        List<DocSchema> schemas = new ArrayList<>();
        for (String name : SCHEMAS) {
            schemas.add(SchemaLoader.loadResource(name));
        }

        AmbiguityResolver resolver = null;
        if (useLlm) {
            resolver = new AmbiguityResolver(LlmClient.fromConfig());
            System.out.println("模型：已启用（仅在歧义时调用）");
        } else {
            System.out.println("模型：未启用（纯规则）");
        }

        List<Path> pdfs;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            pdfs = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(Path::toString))
                    .collect(Collectors.toList());
        }

        List<FieldRow> fieldRows = new ArrayList<>();
        List<VioRow> vioRows = new ArrayList<>();
        Map<String, Integer> fieldHit = new LinkedHashMap<>();
        Map<String, Integer> vioHit = new LinkedHashMap<>();
        int typedDocs = 0;
        int llmCalls = 0;
        long llmTokens = 0;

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

                Classification c = DocTypeClassifier.classify(schemas, full.toString());
                DocSchema schema = schemas.stream()
                        .filter(s -> s.docType().equals(c.docType()))
                        .findFirst().orElse(null);
                if (schema == null) {
                    continue;
                }
                typedDocs++;

                Map<String, FieldExtractor.Extracted> extracted = new LinkedHashMap<>();
                for (DocSchema.FieldDef def : schema.fields()) {
                    if (!def.ruleBased()) {
                        continue;
                    }
                    List<Segment> segs = new ArrayList<>();
                    for (int i = 0; i < pages.size(); i++) {
                        segs.addAll(SegmentLocator.locate(
                                pages.get(i), i + 1, def.keywords(), def.expandList()));
                    }
                    FieldExtractor.Extracted ex = FieldExtractor.extract(def, segs);
                    if (ex == null || ex.isEmpty()) {
                        continue;
                    }

                    List<FieldExtractor.Value> values = new ArrayList<>(ex.values());
                    String source = "RULE";
                    String status = "OK";

                    // ★ 只在歧义时找模型：百分比类且规则抽到多个值
                    if (resolver != null && needEscalate(def, values)) {
                        Segment best = pickBest(def, segs);
                        if (best != null) {
                            List<String> hint = values.stream()
                                    .map(FieldExtractor.Value::value).toList();
                            AmbiguityResolver.Resolved r = resolver.resolve(def, best, hint);
                            llmCalls++;
                            llmTokens += r.tokens();
                            if (r.found() && "OK".equals(r.status())) {
                                values = List.of(new FieldExtractor.Value(
                                        r.value(), r.quote(), r.page(), r.startIncl(), r.endIncl()));
                                source = "MODEL";
                            } else if ("UNVERIFIED".equals(r.status())) {
                                status = "UNVERIFIED";
                                System.err.printf("  [UNVERIFIED] %s/%s: %s%n", doc, def.name(), r.reason());
                            } else if ("NOT_FOUND".equals(r.status())) {
                                // 模型判断"这份文件里没有该字段"——采信它，丢掉规则的猜测值。
                                // 否则会拿着误抓的百分比去判越界（实测 gov-04/minimal-01 就是这样误报的）。
                                values = List.of();
                                source = "MODEL";
                                status = "NOT_FOUND";
                                System.err.printf("  [NOT_FOUND] %s/%s%n", doc, def.name());
                            } else {
                                System.err.printf("  [%s] %s/%s: %s%n", r.status(), doc, def.name(), r.reason());
                            }
                        }
                    }

                    // 只有"验证通过"的字段才进判定表。
                    // UNVERIFIED / NOT_FOUND 一律不参与越界检测——没验证过的值不该拿去下结论。
                    if ("OK".equals(status)) {
                        extracted.put(def.name(), new FieldExtractor.Extracted(def.name(), source, values));
                    }
                    fieldHit.merge(def.name(), 1, Integer::sum);
                    for (FieldExtractor.Value v : values) {
                        fieldRows.add(new FieldRow(doc, c.docType(), def.name(), v.value(),
                                v.quote(), v.page(), v.startIncl(), v.endIncl(), source, status));
                    }
                }

                for (Violation v : ThresholdDetector.detect(extracted)) {
                    vioHit.merge(v.ruleId() + "(" + v.field() + ")", 1, Integer::sum);
                    vioRows.add(new VioRow(doc, v.ruleId(), v.field(),
                            v.actual().toPlainString(), v.limit().toPlainString(), v.basis(),
                            v.page(), v.startIncl(), v.endIncl()));
                }
            } catch (Exception e) {
                System.err.println("[skip] " + doc + " → " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }

        writeFields(Path.of(prefix + "-fields.csv"), fieldRows);
        writeViolations(Path.of(prefix + "-violations.csv"), vioRows);

        System.out.println("=== 字段抽取 + 越界检测 ===");
        System.out.printf("扫描文档        : %d（可判类型 %d）%n", pdfs.size(), typedDocs);
        System.out.printf("抽出字段次数    : %d 个值%n", fieldRows.size());
        if (useLlm) {
            System.out.printf("模型调用        : %d 次 / %d tokens%n", llmCalls, llmTokens);
        }
        System.out.println("各字段命中文档数:");
        fieldHit.entrySet().stream()
                .sorted((a, b) -> b.getValue() - a.getValue())
                .forEach(e -> System.out.printf("  %-14s %d%n", e.getKey(), e.getValue()));
        System.out.println("越界命中:");
        if (vioHit.isEmpty()) {
            System.out.println("  （无）");
        } else {
            vioHit.forEach((k, v) -> System.out.printf("  %-20s %d%n", k, v));
        }
        System.out.println("输出            : " + prefix + "-fields.csv / " + prefix + "-violations.csv");
    }

    /** 歧义判据：百分比类 + 规则抽到 ≥2 个值 */
    private static boolean needEscalate(DocSchema.FieldDef def, List<FieldExtractor.Value> values) {
        String t = def.type() == null ? "" : def.type().toLowerCase();
        return t.contains("percent") && values.size() >= 2;
    }

    /**
     * 挑最可能包含目标条款的窗口。
     * <p>评分 = <b>关键词命中长度之和</b>（长词更具体：'付款方式' 4 字 &gt; '支付' 2 字），
     * 同分再看正则命中数。
     * <p>不能用"正则命中数"单独排序：违约金那段也可能有好几个百分比，
     * 会和真正的付款条款打平甚至更高（实测 table-02 就是这么挑错的）。
     */
    private static Segment pickBest(DocSchema.FieldDef def, List<Segment> segs) {
        Segment best = null;
        int bestScore = -1;
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(def.pattern());
        for (Segment s : segs) {
            String text = s.normalized();
            int kwScore = 0;
            for (String kw : def.keywords()) {
                if (kw != null && !kw.isBlank() && text.contains(kw)) {
                    kwScore += kw.length();
                }
            }
            var m = p.matcher(text);
            int hits = 0;
            while (m.find()) {
                hits++;
            }
            int score = kwScore * 10 + hits;
            if (score > bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    private record FieldRow(String doc, String docType, String field, String value, String quote,
                            int page, int startIncl, int endIncl, String source, String status) {
    }

    private record VioRow(String doc, String ruleId, String field, String actual, String limit,
                          String basis, int page, int startIncl, int endIncl) {
    }

    private static void writeFields(Path out, List<FieldRow> rows) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write("doc,doc_type,field,value,quote,page,start_incl,end_incl,source,status");
            w.newLine();
            for (FieldRow r : rows) {
                w.write(String.join(",", esc(r.doc()), esc(r.docType()), esc(r.field()),
                        esc(r.value()), esc(r.quote()), String.valueOf(r.page()),
                        String.valueOf(r.startIncl()), String.valueOf(r.endIncl()),
                        r.source(), r.status()));
                w.newLine();
            }
        }
    }

    private static void writeViolations(Path out, List<VioRow> rows) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write("doc,rule_id,field,actual,limit,basis,page,start_incl,end_incl");
            w.newLine();
            for (VioRow r : rows) {
                w.write(String.join(",", esc(r.doc()), r.ruleId(), esc(r.field()),
                        r.actual(), r.limit(), esc(r.basis()), String.valueOf(r.page()),
                        String.valueOf(r.startIncl()), String.valueOf(r.endIncl())));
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
