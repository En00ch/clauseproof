package com.enoch.docproof.pipeline;

import com.enoch.docproof.classify.DocTypeClassifier;
import com.enoch.docproof.classify.DocTypeClassifier.Classification;
import com.enoch.docproof.detect.ThresholdDetector;
import com.enoch.docproof.detect.ThresholdDetector.Violation;
import com.enoch.docproof.extract.FieldExtractor;
import com.enoch.docproof.extract.ValueSplitter;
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
                             int startIncl, int endIncl, String source, String status, String kind) {

        public boolean written() {
            return "WRITTEN".equals(kind);
        }
    }

    /** 一份文档的处理结果 */
    public record Result(String doc,
                         String docType,
                         int pages,
                         List<FieldValue> values,
                         List<Violation> violations,
                         Set<String> fieldsSeen,
                         int llmCalls,
                         long llmTokens,
                         long llmMs) {

        /** 未识别类型（两类闸门都没过）时返回的空结果 */
        static Result unknown(String doc, int pages) {
            return new Result(doc, "UNKNOWN", pages, List.of(), List.of(), Set.of(), 0, 0, 0);
        }
    }

    /** 跨页续接：窗口贴到页尾时，把下一页开头这么多字也纳入候选 */
    private static final int CROSS_PAGE_CHARS = 250;

    private final List<DocSchema> schemas;
    private final AmbiguityResolver resolver;

    public DocExtractor(List<DocSchema> schemas, AmbiguityResolver resolver) {
        this.schemas = schemas;
        this.resolver = resolver;
    }

    /** 预解析结果：解析和判类型只做一次，抽取可以反复跑（评测/重试时用） */
    public record Prepared(List<NormalizedText> pages, DocSchema schema, String docType, int pageCount) {
    }

    /** 解析 + 归一化 + 判类型。不调模型，可缓存。 */
    public Prepared prepare(Path pdf) throws IOException {
        ParseResult parsed = PdfParser.parse(pdf);
        List<NormalizedText> pages = new ArrayList<>(parsed.pageCount());
        StringBuilder whole = new StringBuilder();
        for (PageText page : parsed.pages()) {
            NormalizedText nt = TextNormalizer.normalize(page.text());
            pages.add(nt);
            whole.append(nt.normText()).append('\n');
        }
        Classification type = DocTypeClassifier.classify(schemas, whole.toString());
        DocSchema schema = schemas.stream()
                .filter(s -> s.docType().equals(type.docType()))
                .findFirst().orElse(null);
        return new Prepared(pages, schema, type.docType(), parsed.pageCount());
    }

    public Result extract(Path pdf, String docId) throws IOException {
        Prepared p = prepare(pdf);
        if (p.schema() == null) {
            return Result.unknown(docId, p.pageCount());
        }
        return extractFrom(p, docId);
    }

    /** 在已解析的结果上跑抽取（会调模型） */
    public Result extractFrom(Prepared p, String docId) {
        List<NormalizedText> pages = p.pages();
        DocSchema schema = p.schema();
        if (schema == null) {
            return Result.unknown(docId, p.pageCount());
        }

        // ③ 逐字段抽取
        List<FieldValue> rows = new ArrayList<>();
        Map<String, FieldExtractor.Extracted> accepted = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        int[] usage = new int[1];
        long[] tokens = new long[1];
        long[] elapsed = new long[1];

        for (DocSchema.FieldDef def : schema.fields()) {
            if (!def.ruleBased()) {
                continue;   // 没有正则的字段（甲方/乙方这类）留给模型档
            }
            List<Segment> segs = locate(pages, def);
            if (segs.isEmpty() || suppressedByMarkers(def, segs)) {
                continue;
            }
            FieldExtractor.Extracted raw = FieldExtractor.extract(def, segs);
            boolean ruleEmpty = raw == null || raw.isEmpty();
            List<FieldExtractor.Value> ruleValues = ruleEmpty ? List.of() : raw.values();

            // 规则没抽到不代表原文没有：很多合同写「合同总价(元) 36000.00」这种
            // 不带 ¥ 前缀的金额，正则匹配不到。关键词命中了就交给模型看。
            FieldOutcome out = resolveField(docId, def, segs, ruleValues, ruleEmpty,
                    usage, tokens, elapsed);
            List<Item> items = keepSingleIfScalar(def, collapseAdjacent(out.items()));
            out = new FieldOutcome(out.source(), out.status(), items);
            seen.add(def.name());

            for (Item it : out.items()) {
                rows.add(new FieldValue(docId, def.name(), it.value(), it.quote(), it.page(),
                        it.startIncl(), it.endIncl(), out.source(), out.status(), it.kind()));
            }

            // 只有"验证通过 + 原文写出"的值才进入判定表：
            // 推断出来的数没有引文可以核对，不该拿它下"越界"这种结论。
            List<FieldExtractor.Value> written = out.items().stream()
                    .filter(i -> "WRITTEN".equals(i.kind()))
                    .map(i -> new FieldExtractor.Value(i.value(), i.quote(), i.page(),
                            i.startIncl(), i.endIncl()))
                    .toList();
            if ("OK".equals(out.status()) && !written.isEmpty()) {
                accepted.put(def.name(),
                        new FieldExtractor.Extracted(def.name(), out.source(), written));
            }
        }

        // ④ 越界
        List<Violation> violations = ThresholdDetector.detect(accepted);
        return new Result(docId, p.docType(), p.pageCount(),
                rows, violations, seen, usage[0], tokens[0], elapsed[0]);
    }

    /** 一个值（带"是不是原文写出来的"标记） */
    private record Item(String value, String quote, int page, int startIncl, int endIncl, String kind) {
    }

    /** 字段处理结果：来源（RULE/MODEL）、状态（OK/UNVERIFIED/NOT_FOUND）、值列表 */
    private record FieldOutcome(String source, String status, List<Item> items) {
    }

    /**
     * 规则抽到的值要不要交给模型复核。
     * <p>顺序：规则先给一版 → 有歧义才升级 → 模型的结论按可信度分三种处理。
     */
    private FieldOutcome resolveField(String docId, DocSchema.FieldDef def, List<Segment> segs,
                                      List<FieldExtractor.Value> ruleValues, boolean force,
                                      int[] usage, long[] tokens, long[] elapsed) {
        List<FieldExtractor.Value> hintValues = new ArrayList<>(ruleValues);
        if (!force && !needEscalate(def, hintValues)) {
            // 规则是从原文里直接抓的，天然是 written
            return new FieldOutcome("RULE", "OK", toItems(hintValues, "WRITTEN"));
        }
        List<Segment> top = pickTop(def, segs, AmbiguityResolver.MAX_WINDOWS);
        if (top.isEmpty()) {
            return new FieldOutcome("RULE", "OK", toItems(hintValues, "WRITTEN"));
        }

        List<String> hint = hintValues.stream().map(FieldExtractor.Value::value).toList();
        long t0 = System.nanoTime();
        AmbiguityResolver.Resolved r = resolver.resolve(docId, def, top, hint);
        elapsed[0] += (System.nanoTime() - t0) / 1_000_000L;
        usage[0]++;
        tokens[0] += r.tokens();

        if (r.found() && "OK".equals(r.status())) {
            List<String> modelTokens = splitTokens(r.value());
            // 判断"这个数是否原文写出"时，把所有候选窗口拼起来看——值可能来自任何一个
            StringBuilder allWindows = new StringBuilder();
            for (Segment s : top) {
                allWindows.append(s.original()).append('\n');
            }
            ValueSplitter.Split sp = ValueSplitter.split(def.type(), modelTokens, allWindows.toString());
            List<Item> items = new ArrayList<>();
            for (String w : sp.written()) {
                items.add(new Item(w, r.quote(), r.page(), r.startIncl(), r.endIncl(), "WRITTEN"));
            }
            for (String d : sp.derived()) {
                items.add(new Item(d, r.quote(), r.page(), r.startIncl(), r.endIncl(), "DERIVED"));
            }
            return new FieldOutcome("MODEL", "OK", items);
        }
        if ("UNVERIFIED".equals(r.status())) {
            System.err.printf("  [UNVERIFIED] %s/%s: %s%n", docId, def.name(), r.reason());
            return new FieldOutcome("RULE", "UNVERIFIED", toItems(hintValues, "WRITTEN"));
        }
        if ("NOT_FOUND".equals(r.status())) {
            System.err.printf("  [NOT_FOUND] %s/%s%n", docId, def.name());
            return new FieldOutcome("MODEL", "NOT_FOUND", List.of());
        }
        // 模型调用失败：不能把规则值当成"验证通过"。
        // 之所以要问模型，正是因为规则值不可信（比如把保证金当成违约金）。
        System.err.printf("  [%s] %s/%s: %s%n", r.status(), docId, def.name(), r.reason());
        return new FieldOutcome("RULE", "UNVERIFIED", toItems(hintValues, "WRITTEN"));
    }

    /**
     * 折叠"连续重复"的值。
     * <p>同一个数在文档里出现多次（封面、正文、落款各一次），是同一件事，不是一个多值字段。
     * <p><b>只折叠相邻的</b>：{@code 0.30,0.40,0.30} 里两个 0.30 是真的一头一尾两期，不能合并。
     */
    /**
     * 单值字段只留一个值。
     * <p>{@code penalty} 的语义是"违约金<b>上限</b>"，一份合同只有一个上限；
     * 但如果窗口里混进了保证金、滞纳金、税率，规则会抽出好几个百分比。
     * <p>处理：数值型单值字段取<b>最大值</b>（"上限"就是最大的那个约束）。
     * {@code list<percent>} 这类多值字段不处理。
     * <p><b>优先在 WRITTEN 里取</b>：推断值（DERIVED）没有可核对的引文，
     * 如果它恰好比原文写出的值大，就会把"可验证的结论"换成"不可验证的"——
     * 方向反了。只有在没有任何 WRITTEN 值时才退回 DERIVED。
     */
    private static List<Item> keepSingleIfScalar(DocSchema.FieldDef def, List<Item> items) {
        if (items.size() <= 1) {
            return items;
        }
        String type = def.type() == null ? "" : def.type().trim().toLowerCase();
        if (type.startsWith("list")) {
            return items;
        }
        if (!type.contains("percent") && !type.contains("decimal")) {
            return items;
        }
        // 有原文写出的值，就只在其中挑；全是推断值才退而求其次
        List<Item> pool = items.stream().anyMatch(i -> "WRITTEN".equals(i.kind()))
                ? items.stream().filter(i -> "WRITTEN".equals(i.kind())).toList()
                : items;

        Item best = null;
        java.math.BigDecimal bestVal = null;
        for (Item it : pool) {
            try {
                java.math.BigDecimal v = new java.math.BigDecimal(it.value().replace(",", ""));
                if (bestVal == null || v.compareTo(bestVal) > 0) {
                    bestVal = v;
                    best = it;
                }
            } catch (NumberFormatException ignored) {
                // 不是数值就跳过
            }
        }
        return best == null ? items : List.of(best);
    }

    private static List<Item> collapseAdjacent(List<Item> items) {
        List<Item> out = new ArrayList<>(items.size());
        for (Item it : items) {
            if (!out.isEmpty() && out.get(out.size() - 1).value().equals(it.value())) {
                continue;
            }
            out.add(it);
        }
        return out;
    }

    private static List<Item> toItems(List<FieldExtractor.Value> values, String kind) {
        List<Item> out = new ArrayList<>(values.size());
        for (FieldExtractor.Value v : values) {
            out.add(new Item(v.value(), v.quote(), v.page(), v.startIncl(), v.endIncl(), kind));
        }
        return out;
    }

    private static List<String> splitTokens(String value) {
        List<String> out = new ArrayList<>();
        if (value == null) {
            return out;
        }
        for (String part : value.replace("，", ",").split(",")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /**
     * 逐页定位，汇总成文档级窗口列表（按页码升序）。
     * <p><b>跨页续接</b>：条款跨页是常态（"2、付款方式："在页尾，比例在下一页开头）。
     * 所以窗口贴到页尾时，额外把下一页开头一段也加进来当候选——
     * 值仍然带自己的页码和偏移，引用不受影响。
     */
    private static List<Segment> locate(List<NormalizedText> pages, DocSchema.FieldDef def) {
        List<Segment> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < pages.size(); i++) {
            List<Segment> segs = SegmentLocator.locate(pages.get(i), i + 1, def.keywords(), def.expandList());
            for (Segment s : segs) {
                addUnique(out, seen, s);
                if (i + 1 < pages.size() && s.normEnd() >= pages.get(i).normText().length() - 1) {
                    NormalizedText next = pages.get(i + 1);
                    int end = Math.min(next.normText().length(), CROSS_PAGE_CHARS);
                    if (end > 0) {
                        addUnique(out, seen, new Segment(i + 2, next, 0, end));
                    }
                }
            }
        }
        return out;
    }

    private static void addUnique(List<Segment> out, Set<String> seen, Segment s) {
        String key = s.page() + ":" + s.normStart() + ":" + s.normEnd();
        if (seen.add(key)) {
            out.add(s);
        }
    }

    /**
     * 用"排除词 / 必需词"挡掉明显不是该字段的值。
     * <p>典型场景：{@code penalty} 是"违约金上限"，但窗口里有"每逾期 7 天按 1%"这种
     * <b>按期比率</b>。规则：只要所有候选窗口都含排除词、且都不含"不超过/上限"这类必需词，
     * 就认为该字段在本合同里没有上限约定，整字段跳过。
     * <p>这条规则故意写得很窄——只挡"全是按期比率、一个上限都没有"的情况。
     */
    private static boolean suppressedByMarkers(DocSchema.FieldDef def, List<Segment> segs) {
        if (def.excludeIf() == null || def.excludeIf().isEmpty()) {
            return false;
        }
        boolean sawExclude = false;
        for (Segment s : segs) {
            String t = s.normalized();
            boolean hasRequire = def.requireIf() != null
                    && def.requireIf().stream().anyMatch(t::contains);
            if (hasRequire) {
                return false;
            }
            if (def.excludeIf().stream().anyMatch(t::contains)) {
                sawExclude = true;
            }
        }
        return sawExclude;
    }

    /**
     * 要不要把规则结果交给模型复核。
     * <p>判据只有一个：<b>百分比类字段一律问模型</b>。
     * <p>早期版本要求"规则抽到 ≥2 个值"才升级，结果两个真实错误都被这条规则放过去了：
     * 只抽到 1 个值时模型没被调用，规则把"履约保证金 10%"当成了违约金上限
     * （实测 gov-01、gov-04）。这条规则在替模型做判断，删掉。
     */
    private static boolean needEscalate(DocSchema.FieldDef def, List<FieldExtractor.Value> values) {
        String t = def.type() == null ? "" : def.type().toLowerCase();
        return t.contains("percent");
    }

    /**
     * 挑出最可能包含目标条款的若干个窗口。
     * <p>评分 = 关键词命中长度之和（长词更具体：'付款方式' 4 字 &gt; '支付' 2 字），
     * 同分再看正则命中数。
     * <p><b>返回多个而不是一个</b>：早期只给模型一个窗口，挑错就全错
     * （实测 table-01：挑到"2、付款方式："那半句，真正的比例在另一个窗口里）。
     * 给两个，让模型自己判断哪段才是。
     */
    private static List<Segment> pickTop(DocSchema.FieldDef def, List<Segment> segs, int limit) {
        Pattern p = Pattern.compile(def.pattern());
        record Scored(Segment seg, int score) {
        }
        List<Scored> scored = new ArrayList<>(segs.size());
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
            scored.add(new Scored(s, kwScore * 10 + hits));
        }
        scored.sort((a, b) -> Integer.compare(b.score(), a.score()));
        List<Segment> out = new ArrayList<>(limit);
        for (Scored s : scored) {
            if (out.size() >= limit) {
                break;
            }
            out.add(s.seg());
        }
        return out;
    }
}
