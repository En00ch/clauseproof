package com.enoch.docproof.tools;

import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.missing.MissingInvestigator;
import com.enoch.docproof.missing.MissingInvestigator.Finding;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.pipeline.DocExtractor;
import com.enoch.docproof.report.ReportBuilder;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 一键出报告：解析 → 判类型 → 抽字段 → 查缺失 → 越界 → 渲染 HTML。
 * <p>用法：{@code ReportMain <pdf> [输出html] [schema=contract.yaml]}
 * <p>不指定输出路径时写在 PDF 同目录，文件名加 {@code -report.html}。
 */
public final class ReportMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: ReportMain <pdf> [输出html] [schema=contract.yaml]");
            return;
        }
        Path pdf = Path.of(args[0]);
        if (!Files.isRegularFile(pdf)) {
            System.out.println("找不到文件: " + pdf);
            return;
        }
        String schemaName = args.length > 2 ? args[2] : "contract.yaml";
        Path out = args.length > 1
                ? Path.of(args[1])
                : pdf.resolveSibling(pdf.getFileName().toString().replaceAll("\\.pdf$", "") + "-report.html");

        long t0 = System.nanoTime();
        ParseResult parsed = com.enoch.docproof.parse.PdfParser.parse(pdf);

        List<DocSchema> schemas = new ArrayList<>();
        schemas.add(SchemaLoader.loadResource(schemaName));
        DocExtractor extractor = new DocExtractor(schemas, new com.enoch.docproof.llm.AmbiguityResolver(LlmClient.fromConfig()));

        DocExtractor.Prepared prepared = extractor.prepare(pdf);
        DocExtractor.Result result = extractor.extractFrom(prepared, pdf.getFileName().toString());

        // 缺失检查：只索引这一份
        List<Finding> findings = List.of();
        if (!"UNKNOWN".equals(result.docType())) {
            DocSearcher searcher = DocSearcher.index(pdf.getParent(), List.of(pdf.getFileName().toString()));
            MissingInvestigator inv = new MissingInvestigator(LlmClient.fromConfig(), new int[1]);
            findings = inv.check(prepared.schema(), searcher, pdf.getFileName().toString());
        }

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        String html = ReportBuilder.build(parsed, result, findings, elapsedMs);
        Files.write(out, html.getBytes(StandardCharsets.UTF_8));

        System.out.printf("报告: %s%n", out);
        System.out.printf("  类型 %s / %d 页 / 字段值 %d / 缺失 %d / 疑似缺失 %d / 越界 %d%n",
                result.docType(), result.pages(), result.values().size(),
                findings.stream().filter(f -> f.status() == MissingInvestigator.Status.MISSING).count(),
                findings.stream().filter(f -> f.status() == MissingInvestigator.Status.SUSPECT).count(),
                result.violations().size());
    }
}
