package com.enoch.docproof.cli.dev;

import com.enoch.docproof.clause.ClauseType;
import com.enoch.docproof.investigate.ChangeJudge;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.retrieve.DocSearcher.PairHits;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * L5 变更审查的命令行入口：把一个配对、若干主题跑完整链路。
 * <p>链路：L4 配对检索 → L5 v1 文本性质过滤 → L5 v2 关系判断。
 * <p>用法：
 * <pre>
 * ChangeMain &lt;目录&gt; &lt;pair编号，如 pair-05&gt; [主题...]
 * </pre>
 * 输出：每个主题的结论（NEW / MODIFIED / CONFLICT / IRRELEVANT）+ 两侧引文 + 残留风险。
 */
public final class ChangeMain {

    private static final List<String> DEFAULT_TOPICS =
            List.of("违约金", "付款", "工期", "质保", "租赁", "价格", "交付", "保证金", "验收", "结算");

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: ChangeMain <目录> <pair编号> [主题...]");
            return;
        }
        Path dir = Path.of(args[0]);
        String pair = args[1];
        List<String> topics = args.length > 2 ? List.of(args).subList(2, args.length) : DEFAULT_TOPICS;

        String mainDoc = pair + "-main.pdf";
        String suppDoc = pair + "-supp.pdf";

        // 先确认两份都在，再解析——顺序反过来会白解析几十份无关文档
        for (String name : new String[]{mainDoc, suppDoc}) {
            if (!java.nio.file.Files.isRegularFile(dir.resolve(name))) {
                System.out.printf("找不到 %s（目录: %s）%n", name, dir);
                return;
            }
        }
        // 只索引这一对，不是整个目录
        DocSearcher searcher = DocSearcher.index(dir, java.util.List.of(mainDoc, suppDoc));
        if (!searcher.docs().contains(mainDoc) || !searcher.docs().contains(suppDoc)) {
            System.out.printf("索引失败：%s / %s%n", mainDoc, suppDoc);
            return;
        }

        LlmClient llm = LlmClient.fromConfig();
        ClauseType clauseType = new ClauseType(llm);
        ChangeJudge judge = new ChangeJudge(llm);

        System.out.printf("配对 %s（主 %s / 补 %s）%n", pair, mainDoc, suppDoc);
        int calls = 0;

        for (String topic : topics) {
            PairHits ph = searcher.searchPair(topic, mainDoc, suppDoc, 3);
            if (ph.bothEmpty()) {
                continue;
            }
            // ① 文本性质过滤：只留下"约定"
            List<Hit> mainClauses = keepClauses(clauseType, ph.a());
            List<Hit> suppClauses = keepClauses(clauseType, ph.b());
            calls += 2;

            if (mainClauses.isEmpty() && suppClauses.isEmpty()) {
                System.out.printf("%n【%s】两侧命中 %d/%d 条，全是非约定文本 → 跳过%n",
                        topic, ph.a().size(), ph.b().size());
                continue;
            }

            // ② 关系判断
            ChangeJudge.Judgement j = judge.judge(topic, mainClauses, suppClauses);
            calls++;

            System.out.printf("%n【%s】%s%n", topic, j.verdict());
            System.out.printf("  理由: %s%n", j.reason());
            printEvidence("主合同", mainClauses, j.mainIdx());
            printEvidence("补充  ", suppClauses, j.suppIdx());
            if (j.risk() != null && !j.risk().isBlank()) {
                System.out.printf("  残留风险: %s%n", j.risk());
            }
            if (j.caveat() != null && !j.caveat().isBlank()) {
                System.out.printf("  限定: %s%n", j.caveat());
            }
        }

        System.out.printf("%n模型调用: %d 次%n", calls);
    }

    /** 用 L5 v1 过滤：只保留 CLAUSE。分类失败的条目按"非约定"处理（保守） */
    private static List<Hit> keepClauses(ClauseType clauseType, List<Hit> hits) {
        if (hits.isEmpty()) {
            return List.of();
        }
        List<String> quotes = hits.stream().map(Hit::quote).toList();
        List<ClauseType.Verdict> verdicts = clauseType.classify(quotes);
        List<Hit> out = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            if (i < verdicts.size() && verdicts.get(i).type() == ClauseType.Type.CLAUSE) {
                out.add(hits.get(i));
            }
        }
        return out;
    }

    private static void printEvidence(String label, List<Hit> hits, int idx) {
        if (idx < 0 || idx >= hits.size()) {
            return;
        }
        Hit h = hits.get(idx);
        String q = h.quote().replace("\n", " ");
        if (q.length() > 110) {
            q = q.substring(0, 110) + "…";
        }
        System.out.printf("  %s: p%d [%d,%d] %s%n", label, h.page(), h.startIncl(), h.endIncl(), q);
    }
}
