package com.enoch.docproof.report;

import com.enoch.docproof.llm.AmbiguityResolver;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.missing.MissingInvestigator;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.pipeline.DocExtractor;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.config.Version;
import com.enoch.docproof.detect.ConflictDetector;
import com.enoch.docproof.detect.SemanticConflictFinder;
import com.enoch.docproof.detect.SemanticConflictJudge;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * "跑一份文档"这件事的完整单元：解析 → 判类型 → 抽字段 → 查缺失 → 渲染 HTML。
 *
 * <p><b>为什么从 ReportMain 里抽出来</b>：单份报告和批量报告必须走<b>同一段逻辑</b>，
 * 否则批量跑出来的数和单份对不上。CLI 只负责参数解析和打印。
 */
public final class ReportJob {

    /**
     * @param docType  判出的类型
     * @param pages    页数
     * @param values   字段值个数
     * @param missing  缺失项数
     * @param suspect  疑似缺失数
     * @param violations 越界数
     */
    public record Summary(String docType, int pages, int values, long missing, long suspect,
                          int violations, long elapsedMs, boolean evidenceVerified,
                          String evidenceSummary) {
    }

    private ReportJob() {
    }

    /**
     * 跑一份文档并写报告。
     *
     * @param pdf        输入 PDF
     * @param out        输出 HTML
     * @param schemaName schema 资源名
     */
    public static Summary run(Path pdf, Path out, String schemaName) throws IOException {
        long t0 = System.nanoTime();
        ParseResult parsed = PdfParser.parse(pdf);

        List<DocSchema> schemas = new ArrayList<>();
        schemas.add(SchemaLoader.loadResource(schemaName));
        DocExtractor extractor = new DocExtractor(schemas,
                new AmbiguityResolver(LlmClient.fromConfig()));

        DocExtractor.Prepared prepared = extractor.prepare(pdf);
        String name = pdf.getFileName().toString();
        DocExtractor.Result result = extractor.extractFrom(prepared, name);

        List<MissingInvestigator.Finding> findings = List.of();
        if (!"UNKNOWN".equals(result.docType())) {
            DocSearcher searcher = DocSearcher.index(pdf.getParent(), List.of(name));
            MissingInvestigator inv = new MissingInvestigator(LlmClient.fromConfig(), new int[1]);
            findings = inv.check(prepared.schema(), searcher, name);
        }

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        // 矛盾检测：先规则（金额/付款合计），再"规则找候选 + 模型判断"的语义矛盾。
        // 语义候选最多判 2 对：再多就不是矛盾，而是文档写得乱。
        List<ConflictDetector.Conflict> conflicts = new ArrayList<>(ConflictDetector.detect(parsed));
        List<SemanticConflictFinder.Candidate> candidates = SemanticConflictFinder.find(parsed);
        if (!candidates.isEmpty()) {
            SemanticConflictJudge judge = new SemanticConflictJudge(LlmClient.fromConfig(), new int[1]);
            for (var c : candidates.subList(0, Math.min(2, candidates.size()))) {
                SemanticConflictJudge.Verdict v = judge.judge(c);
                if (v.conflict()) {
                    conflicts.add(new ConflictDetector.Conflict("SEMANTIC", c.keyword(),
                            v.reason(), c.pageA(), c.startA(), c.endA(), c.aText(),
                            c.pageB(), c.startB(), c.endB(), c.bText()));
                }
            }
        }
        String html = ReportBuilder.build(parsed, result, findings, elapsedMs);
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.write(out, html.getBytes(StandardCharsets.UTF_8));

        // 生成后立刻校验证据能不能回原文：改版式/换切片口径时，这里是第一道报警
        ReportVerifier.Result verify = ReportVerifier.verify(out, parsed);

        // 同时落一份结构化结果：HTML 给人看，JSON 才是事实层（进库、出接口都靠它）
        String version = Version.pipeline();
        Path json = ResultJson.jsonPathFor(out);
        Files.write(json, ResultJson.build(pdf, parsed, result, findings, conflicts, verify, version, elapsedMs)
                .getBytes(StandardCharsets.UTF_8));
        if (!verify.passed()) {
            System.err.printf("[证据校验失败] %s → %s%n", pdf.getFileName(), verify.summary());
            verify.failures().stream().limit(3).forEach(f -> System.err.println("    " + f));
        }

        return new Summary(result.docType(), result.pages(), result.values().size(),
                findings.stream().filter(f -> f.status() == MissingInvestigator.Status.MISSING).count(),
                findings.stream().filter(f -> f.status() == MissingInvestigator.Status.SUSPECT).count(),
                result.violations().size(), elapsedMs, verify.passed(), verify.summary());
    }
}
