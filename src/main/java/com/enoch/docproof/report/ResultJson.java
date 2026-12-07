package com.enoch.docproof.report;

import com.enoch.docproof.detect.ThresholdDetector;
import com.enoch.docproof.missing.MissingInvestigator;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.pipeline.DocExtractor;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.trace.Trace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/**
 * 把一次运行的结论输出成 JSON。
 *
 * <p><b>为什么必须做这一步</b>：在此之前，结论只活在被渲染的 HTML 文本里
 * ——等于没有结构化数据。没有它，存库、做接口、查历史、统计"哪类问题最多"
 * 全都无从谈起。HTML 是给人看的展示层，JSON 才是事实层。
 *
 * <p>字段设计对齐既有 PG schema（doc / page / task / task_step / issue / review）：
 * <ul>
 *   <li>{@code doc} → doc 表</li>
 *   <li>{@code run} → task 表</li>
 *   <li>{@code findings} → issue 表</li>
 *   <li>{@code cost} → task_step 表</li>
 * </ul>
 *
 * <p>不引 JSON 库：结构固定、只有一层嵌套，手写比引依赖透明（也避免多一个版本冲突点）。
 */
public final class ResultJson {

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
                               ReportVerifier.Result verify, String version, long elapsedMs) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\n");

        // ── doc ──────────────────────────────────────────────
        sb.append("  \"doc\": {");
        sb.append("\"name\": ").append(q(pdf.getFileName().toString()));
        sb.append(", \"sha256\": ").append(q(sha256(pdf)));
        sb.append(", \"pages\": ").append(parsed.pageCount());
        sb.append(", \"docType\": ").append(q(result.docType()));
        sb.append(", \"warnings\": ").append(parsed.warnings().size());
        sb.append("},\n");

        // ── run ──────────────────────────────────────────────
        sb.append("  \"run\": {");
        sb.append("\"pipelineVersion\": ").append(q(version));
        sb.append(", \"elapsedMs\": ").append(elapsedMs);
        sb.append(", \"calls\": ").append(Trace.totalCalls());
        sb.append(", \"tokens\": ").append(Trace.totalTokens());
        sb.append(", \"llmMs\": ").append(result.llmMs());
        sb.append(", \"evidenceVerified\": ").append(verify.passed());
        sb.append("},\n");

        // ── values（字段抽取）────────────────────────────────
        sb.append("  \"values\": [");
        List<DocExtractor.FieldValue> values = result.values();
        for (int i = 0; i < values.size(); i++) {
            DocExtractor.FieldValue v = values.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\n    {")
                    .append("\"field\": ").append(q(v.field()))
                    .append(", \"value\": ").append(q(v.value()))
                    .append(", \"kind\": ").append(q(v.kind()))
                    .append(", \"status\": ").append(q(v.status()))
                    .append(", \"source\": ").append(q(v.source()))
                    .append(", \"page\": ").append(v.page())
                    .append(", \"startIncl\": ").append(v.startIncl())
                    .append(", \"endIncl\": ").append(v.endIncl())
                    .append(", \"quote\": ").append(q(v.quote()))
                    .append('}');
        }
        sb.append(values.isEmpty() ? "],\n" : "\n  ],\n");

        // ── findings（缺失检查）──────────────────────────────
        DocSchema schema = com.enoch.docproof.schema.SchemaLoader.loadResource("contract.yaml");
        sb.append("  \"findings\": [");
        for (int i = 0; i < findings.size(); i++) {
            MissingInvestigator.Finding f = findings.get(i);
            if (i > 0) {
                sb.append(',');
            }
            String tier = schema.missingCheck().stream()
                    .filter(it -> it.item().equals(f.item()))
                    .map(DocSchema.ChecklistItem::tier)
                    .findFirst().orElse("core");
            sb.append("\n    {")
                    .append("\"item\": ").append(q(f.item()))
                    .append(", \"label\": ").append(q(f.label()))
                    .append(", \"tier\": ").append(q(tier))
                    .append(", \"verdict\": ").append(q(f.status().name()))
                    .append(", \"votes\": ").append(q(f.votes()))
                    .append(", \"stable\": ").append(f.stable())
                    .append(", \"reason\": ").append(q(f.reason()))
                    .append(", \"evidence\": [");
            List<Hit> ev = f.evidence();
            for (int j = 0; j < ev.size(); j++) {
                Hit h = ev.get(j);
                if (j > 0) {
                    sb.append(',');
                }
                sb.append('{')
                        .append("\"page\": ").append(h.page())
                        .append(", \"startIncl\": ").append(h.startIncl())
                        .append(", \"endIncl\": ").append(h.endIncl())
                        .append(", \"quote\": ").append(q(h.quote()))
                        .append('}');
            }
            sb.append("]}");
        }
        sb.append(findings.isEmpty() ? "],\n" : "\n  ],\n");

        // ── violations（越界）────────────────────────────────
        sb.append("  \"violations\": [");
        List<ThresholdDetector.Violation> vs = result.violations();
        for (int i = 0; i < vs.size(); i++) {
            ThresholdDetector.Violation v = vs.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\n    {")
                    .append("\"ruleId\": ").append(q(v.ruleId()))
                    .append(", \"field\": ").append(q(v.field()))
                    .append(", \"actual\": ").append(v.actual() == null ? "null" : v.actual().toPlainString())
                    .append(", \"limit\": ").append(v.limit() == null ? "null" : v.limit().toPlainString())
                    .append(", \"basis\": ").append(q(v.basis()))
                    .append(", \"page\": ").append(v.page())
                    .append('}');
        }
        sb.append(vs.isEmpty() ? "],\n" : "\n  ],\n");

        // ── cost（成本归因 → task_step）─────────────────────
        sb.append("  \"cost\": [");
        List<Trace.Span> spans = Trace.spans();
        for (int i = 0; i < spans.size(); i++) {
            Trace.Span s = spans.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append('{')
                    .append("\"stage\": ").append(q(s.name()))
                    .append(", \"calls\": ").append(s.calls())
                    .append(", \"tokens\": ").append(s.tokens())
                    .append(", \"ms\": ").append(s.ms())
                    .append('}');
        }
        sb.append(spans.isEmpty() ? "]\n" : "\n  ]\n");

        sb.append("}\n");
        return sb.toString();
    }

    /** 报告 HTML 的路径 → 同名 JSON 路径 */
    public static Path jsonPathFor(Path html) {
        String name = html.getFileName().toString().replaceAll("\\.html?$", "");
        return html.resolveSibling(name + ".json");
    }

    /** 纯文件哈希（不含流水线版本）——幂等键由版本 + 哈希在库里组合 */
    public static String sha256(Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception e) {
            return "";
        }
    }

    /** JSON 字符串转义 */
    private static String q(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
