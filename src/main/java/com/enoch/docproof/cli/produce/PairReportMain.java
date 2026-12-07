package com.enoch.docproof.cli.produce;

import com.enoch.docproof.clause.ClauseType;
import com.enoch.docproof.investigate.ChangeJudge;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.report.PairReportBuilder;
import com.enoch.docproof.retrieve.DocSearcher;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import com.enoch.docproof.investigate.InvestigationAgent;

/**
 * 配对报告入口：主合同 + 补充协议 → 变更审查 HTML。
 * <p>用法：{@code PairReportMain <pair目录> <pair编号> [输出html] [主题...]}
 * <p>例：{@code PairReportMain ...\pair pair-05}
 */
public final class PairReportMain {

    /** 默认巡查的主题：合同里最常被补充协议改动的几类 */
    private static final List<String> DEFAULT_TOPICS =
            List.of("违约金", "付款", "金额", "期限", "数量", "主体", "质保", "验收", "租赁", "价格");

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: PairReportMain <pair目录> <pair编号> [输出html] [主题...]");
            return;
        }
        Path dir = Path.of(args[0]);
        String pair = args[1];
        String mainDoc = pair + "-main.pdf";
        String suppDoc = pair + "-supp.pdf";

        for (String name : new String[]{mainDoc, suppDoc}) {
            if (!Files.isRegularFile(dir.resolve(name))) {
                System.out.printf("找不到 %s（目录: %s）%n", name, dir);
                return;
            }
        }
        Path out = args.length > 2
                ? Path.of(args[2])
                : dir.resolveSibling(pair + "-report.html");
        List<String> topics = args.length > 3
                ? List.of(args).subList(3, args.length)
                : DEFAULT_TOPICS;

        long t0 = System.nanoTime();
        DocSearcher searcher = DocSearcher.index(dir, List.of(mainDoc, suppDoc));
        LlmClient llm = LlmClient.fromConfig();
        int[] calls = new int[1];

        // 判官跑 3 次取众数：模型判断有运行间波动，单次结论不能直接交付
        int runs = 3;
        // 调查循环默认关：每个变更主题要多花 5 次调用，用 -Ddocproof.agent=on 打开
        boolean withAgent = "on".equalsIgnoreCase(System.getProperty("docproof.agent", "off"));
        InvestigationAgent agent = withAgent
                ? new InvestigationAgent(llm, searcher, mainDoc, suppDoc)
                : null;
        List<PairReportBuilder.TopicResult> results = PairReportBuilder.collect(
                searcher, new ClauseType(llm), new ChangeJudge(llm), mainDoc, suppDoc, topics,
                runs, calls, agent);

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        String html = PairReportBuilder.build(mainDoc, suppDoc, results, elapsedMs, calls[0]);
        Files.write(out, html.getBytes(StandardCharsets.UTF_8));

        System.out.printf("报告: %s%n", out);
        System.out.printf("  主题 %d 个 / 每主题判官 %d 次 / 模型调用 %d 次%n", results.size(), runs, calls[0]);
        for (PairReportBuilder.TopicResult r : results) {
            if (r.verdict() != ChangeJudge.Verdict.IRRELEVANT) {
                System.out.printf("  %-8s %-10s %s%s%n", r.topic(), r.verdict(),
                        r.votes(), r.unanimous() ? "" : "  ← 不稳定");
            }
        }
    }
}
