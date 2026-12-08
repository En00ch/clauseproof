package com.enoch.docproof.report;

import com.enoch.docproof.detect.ThresholdDetector;
import com.enoch.docproof.missing.MissingInvestigator;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.pipeline.DocExtractor;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;
import com.enoch.docproof.trace.Trace;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把一次运行的结论输出成 JSON。
 *
 * <p><b>为什么必须有这一步</b>：在此之前，结论只活在被渲染的 HTML 文本里
 * ——等于没有结构化数据。没有它，存库、做接口、查历史、统计"哪类问题最多"
 * 全都无从谈起。HTML 是给人看的展示层，JSON 才是事实层。
 *
 * <p>字段对齐既有 PG schema：{@code doc → doc}、{@code run → task}、
 * {@code findings → issue}、{@code cost → task_step}。
 *
 * <p>序列化交给 Jackson（Spring Boot 已自带，不是新增依赖）：
 * 手写转义既啰嗦又容易漏（之前 98 处 {@code \\"} 就是信号）。
 */
public final class ResultJson {

    /** Jackson 3 的不可变配置：缩进输出，null 字段保留（下游要区分"没有"和"空串"） */
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private ResultJson() {
    }

    /**
     * 生成 JSON 文本。
     *
     * @param pdf      源文件
     * @param parsed   解析结果
     * @param result   抽取结果
     * @param findings 缺失检查结论
     * @param verify   证据校验结果
     * @param version  流水线版本（幂等键的组成部分）
     */
    public static String build(Path pdf, ParseResult parsed, DocExtractor.Result result,
                               List<MissingInvestigator.Finding> findings,
                               List<com.enoch.docproof.detect.ConflictDetector.Conflict> conflicts,
                               ReportVerifier.Result verify, String version, long elapsedMs) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("doc", doc(pdf, parsed, result));
        root.put("run", run(result, verify, version, elapsedMs));
        root.put("values", values(result.values()));
        root.put("findings", findings(findings));
        root.put("conflicts", conflicts(conflicts));
        root.put("violations", violations(result.violations()));
        root.put("cost", cost());
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
    }

    private static Map<String, Object> doc(Path pdf, ParseResult parsed, DocExtractor.Result result) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("name", pdf.getFileName().toString());
        doc.put("sha256", sha256(pdf));
        doc.put("pages", parsed.pageCount());
        doc.put("docType", result.docType());
        doc.put("warnings", parsed.warnings().size());
        return doc;
    }

    private static Map<String, Object> run(DocExtractor.Result result, ReportVerifier.Result verify,
                                           String version, long elapsedMs) {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("pipelineVersion", version);
        run.put("elapsedMs", elapsedMs);
        run.put("calls", Trace.totalCalls());
        run.put("tokens", Trace.totalTokens());
        run.put("llmMs", result.llmMs());
        run.put("evidenceVerified", verify.passed());
        return run;
    }

    private static List<Map<String, Object>> values(List<DocExtractor.FieldValue> values) {
        List<Map<String, Object>> out = new ArrayList<>(values.size());
        for (DocExtractor.FieldValue v : values) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("field", v.field());
            m.put("value", v.value());
            m.put("kind", v.kind());
            m.put("status", v.status());
            m.put("source", v.source());
            m.put("page", v.page());
            m.put("startIncl", v.startIncl());
            m.put("endIncl", v.endIncl());
            m.put("quote", v.quote());
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> findings(List<MissingInvestigator.Finding> findings) {
        DocSchema schema = SchemaLoader.loadResource("contract.yaml");
        List<Map<String, Object>> out = new ArrayList<>(findings.size());
        for (MissingInvestigator.Finding f : findings) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("item", f.item());
            m.put("label", f.label());
            m.put("tier", tierOf(schema, f.item()));
            m.put("verdict", f.status().name());
            m.put("votes", f.votes());
            m.put("stable", f.stable());
            m.put("reason", f.reason());
            List<Map<String, Object>> ev = new ArrayList<>(f.evidence().size());
            for (Hit h : f.evidence()) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("page", h.page());
                e.put("startIncl", h.startIncl());
                e.put("endIncl", h.endIncl());
                e.put("quote", h.quote());
                ev.add(e);
            }
            m.put("evidence", ev);
            out.add(m);
        }
        return out;
    }

    /** 矛盾：同一事实的两种说法，各带一处锚点 */
    private static List<Map<String, Object>> conflicts(
            List<com.enoch.docproof.detect.ConflictDetector.Conflict> list) {
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (var c : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ruleId", c.ruleId());
            m.put("field", c.field());
            m.put("note", c.note());
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("page", c.pageA());
            a.put("startIncl", c.startA());
            a.put("endIncl", c.endA());
            a.put("text", c.aText());
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("page", c.pageB());
            b.put("startIncl", c.startB());
            b.put("endIncl", c.endB());
            b.put("text", c.bText());
            m.put("a", a);
            m.put("b", b);
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> violations(List<ThresholdDetector.Violation> violations) {
        List<Map<String, Object>> out = new ArrayList<>(violations.size());
        for (ThresholdDetector.Violation v : violations) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ruleId", v.ruleId());
            m.put("field", v.field());
            m.put("actual", v.actual() == null ? null : v.actual().toPlainString());
            m.put("limit", v.limit() == null ? null : v.limit().toPlainString());
            m.put("basis", v.basis());
            m.put("page", v.page());
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> cost() {
        List<Trace.Span> spans = Trace.spans();
        List<Map<String, Object>> out = new ArrayList<>(spans.size());
        for (Trace.Span s : spans) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("stage", s.name());
            m.put("calls", s.calls());
            m.put("tokens", s.tokens());
            m.put("ms", s.ms());
            out.add(m);
        }
        return out;
    }

    private static String tierOf(DocSchema schema, String item) {
        return schema.missingCheck().stream()
                .filter(it -> it.item().equals(item))
                .map(DocSchema.ChecklistItem::tier)
                .findFirst()
                .orElse("core");
    }

    /** 报告 HTML 的路径 → 同名 JSON 路径 */
    public static Path jsonPathFor(Path html) {
        String name = html.getFileName().toString().replaceAll("\\.html?$", "");
        return html.resolveSibling(name + ".json");
    }

    /** 纯文件哈希（不含流水线版本）——幂等键由版本 + 哈希在库里组合 */
    public static String sha256(Path file) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(Files.readAllBytes(file)));
        } catch (Exception e) {
            return "";
        }
    }
}
