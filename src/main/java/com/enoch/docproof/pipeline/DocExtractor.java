package com.enoch.docproof.pipeline;

import com.enoch.docproof.classify.DocTypeClassifier;
import com.enoch.docproof.classify.DocTypeClassifier.Classification;
import com.enoch.docproof.detect.ThresholdDetector;
import com.enoch.docproof.detect.ThresholdDetector.Violation;
import com.enoch.docproof.extract.FieldExtractor;
import com.enoch.docproof.llm.AmbiguityResolver;
import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.Segment;
import com.enoch.docproof.parse.TextNormalizer;
import com.enoch.docproof.schema.DocSchema;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 单文档抽取：把一份 PDF 从"解析"一路做到"字段值 + 越界"。
 * <p>
 * 它<b>只管一个文档</b>——不碰统计、不碰 CSV、不碰目录遍历。那些留在 {@code ExtractMain}。
 * <p>
 * 处理顺序（也是读代码的顺序）：
 * <ol>
 *   <li>解析 + 归一化 → 每页一个 {@link NormalizedText}</li>
 *   <li>判类型 → 选中一个 {@link DocSchema}</li>
 *   <li>逐字段：定位窗口 → 规则抽取 → 歧义时找模型</li>
 *   <li>对抽到的字段跑越界规则</li>
 * </ol>
 */
public final class DocExtractor {

    /** 一个字段的一个值（具体到某页某段） */
    public record FieldValue(String doc, String field, String value, String quote, int page,
                             int startIncl, int endIncl, String source, String status) {
    }

    /** 一份文档的处理结果 */
    public record Result(String doc,
                         String docType,
                         int pages,
                         List<FieldValue> values,
                         List<Violation> violations,
                         Set<String> fieldsSeen,
                         int llmCalls,
                         long llmTokens) {

        /** 未识别类型（两类闸门都没过）时返回的空结果 */
        static Result unknown(String doc, int pages) {
            return new Result(doc, "UNKNOWN", pages, List.of(), List.of(), Set.of(), 0, 0);
        }
    }

    private final List<DocSchema> schemas;
    private final AmbiguityResolver resolver;

    public DocExtractor(List<DocSchema> schemas, AmbiguityResolver resolver) {
        this.schemas = schemas;
        this.resolver = resolver;
    }

    public Result extract(Path pdf, String docId) throws IOException {
        // ① 解析 + 归一化
        ParseResult parsed = PdfParser.parse(pdf);
        List<NormalizedText> pages = new ArrayList<>(parsed.pageCount());
        StringBuilder whole = new StringBuilder();
        for (PageText page : parsed.pages()) {
            NormalizedText nt = TextNormalizer.normalize(page.text());
            pages.add(nt);
            whole.append(nt.normText()).append('\n');
        }

        // ② 判类型
        Classification type = DocTypeClassifier.classify(schemas, whole.toString());
        DocSchema schema = schemas.stream()
                .filter(s -> s.docType().equals(type.docType()))
                .findFirst().orElse(null);
        if (schema == null) {
            return Result.unknown(docId, parsed.pageCount());
        }

        // ③ 逐字段抽取
        List<FieldValue> values = new ArrayList<>();
        Map<String, FieldExtractor.Extracted> accepted = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        int[] usage = new int[1];      // [0] = llmCalls
        long[] tokens = new long[1];   // [0] = llmTokens

        for (DocSchema.FieldDef def : schema.fields()) {
            if (!def.ruleBased()) {
                continue;   // 没有正则的字段（甲方/乙方这类）留给模型档，W1 不处理
            }
            List<Segment> segs = locate(pages, def);
            FieldExtractor.Extracted raw = FieldExtractor.extract(def, segs);
            if (raw == null || raw.isEmpty()) {
                continue;
            }

            FieldOutcome out = resolveField(docId, def, segs, raw, usage, tokens);
            if (out.status().equals("OK")) {
                // 只有验证通过的字段才进入判定表
                accepted.put(def.name(),
                        new FieldExtractor.Extracted(def.name(), out.source(), out.values()));
            }
            seen.add(def.name());
            for (FieldExtractor.Value v : out.values()) {
                values.add(new FieldValue(docId, def.name(), v.value(), v.quote(), v.page(),
                        v.startIncl(), v.endIncl(), out.source(), out.status()));
            }
        }

        // ④ 越界
        List<Violation> violations = ThresholdDetector.detect(accepted);
        return new Result(docId, type.docType(), parsed.pageCount(),
                values, violations, seen, usage[0], tokens[0]);
    }

    /** 字段处理结果：来源（RULE/MODEL）、状态（OK/UNVERIFIED/NOT_FOUND）、最终值 */
    private record FieldOutcome(String source, String status, List<FieldExtractor.Value> values) {
    }

    /**
     * 规则抽到的值要不要交给模型复核。
     * <p>顺序：规则先给一版 → 有歧义才升级 → 模型的结论按可信度分三种处理。
     */
    private FieldOutcome resolveField(String docId, DocSchema.FieldDef def, List<Segment> segs,
                                      FieldExtractor.Extracted raw, int[] usage, long[] tokens) {
        List<FieldExtractor.Value> ruleValues = new ArrayList<>(raw.values());
        if (!needEscalate(def, ruleValues)) {
            return new FieldOutcome("RULE", "OK", ruleValues);
        }
        Segment best = pickBest(def, segs);
        if (best == null) {
            return new FieldOutcome("RULE", "OK", ruleValues);
        }

        List<String> hint = ruleValues.stream().map(FieldExtractor.Value::value).toList();
        AmbiguityResolver.Resolved r = resolver.resolve(def, best, hint);
        usage[0]++;
        tokens[0] += r.tokens();

        if (r.found() && "OK".equals(r.status())) {
            return new FieldOutcome("MODEL", "OK",
                    List.of(new FieldExtractor.Value(r.value(), r.quote(),
                            r.page(), r.startIncl(), r.endIncl())));
        }
        if ("UNVERIFIED".equals(r.status())) {
            // 引文对不上：保留规则值，但标记为"不采信"，不参与越界判定
            System.err.printf("  [UNVERIFIED] %s/%s: %s%n", docId, def.name(), r.reason());
            return new FieldOutcome("RULE", "UNVERIFIED", ruleValues);
        }
        if ("NOT_FOUND".equals(r.status())) {
            // 模型明确说"没有这个字段"：丢掉规则瞎猜的值
            System.err.printf("  [NOT_FOUND] %s/%s%n", docId, def.name());
            return new FieldOutcome("MODEL", "NOT_FOUND", List.of());
        }
        System.err.printf("  [%s] %s/%s: %s%n", r.status(), docId, def.name(), r.reason());
        return new FieldOutcome("RULE", "OK", ruleValues);
    }

    /** 逐页定位，汇总成文档级窗口列表（按页码升序） */
    private static List<Segment> locate(List<NormalizedText> pages, DocSchema.FieldDef def) {
        List<Segment> segs = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            segs.addAll(SegmentLocator.locate(pages.get(i), i + 1, def.keywords(), def.expandList()));
        }
        return segs;
    }

    /** 歧义判据：百分比类 + 规则抽到 ≥2 个值 */
    private static boolean needEscalate(DocSchema.FieldDef def, List<FieldExtractor.Value> values) {
        String t = def.type() == null ? "" : def.type().toLowerCase();
        return t.contains("percent") && values.size() >= 2;
    }

    /**
     * 挑最可能包含目标条款的窗口。
     * <p>评分 = 关键词命中长度之和（长词更具体：'付款方式' 4 字 &gt; '支付' 2 字），
     * 同分再看正则命中数。
     * <p>不能只看正则命中数：违约金那段也可能有好几个百分比，会和真正的付款条款打平甚至更高。
     */
    private static Segment pickBest(DocSchema.FieldDef def, List<Segment> segs) {
        Segment best = null;
        int bestScore = -1;
        Pattern p = Pattern.compile(def.pattern());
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
}
