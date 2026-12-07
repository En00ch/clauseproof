package com.enoch.docproof.cli.dev;

import com.enoch.docproof.clause.ClauseType;
import com.enoch.docproof.investigate.ChangeJudge;
import com.enoch.docproof.investigate.InvestigationAgent;
import com.enoch.docproof.investigate.InvestigationAgent.Step;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.retrieve.DocSearcher.PairHits;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * L5 调查循环的命令行入口。
 * <p>用法：{@code InvestigateMain <pair目录> <pair编号> <主题> [最大步数=5]}
 * <p>流程：检索两侧 → 过滤非条款文本 → 判是否变更 → 若变更则跑调查循环。
 * <p>输出：调查结论 + <b>完整依据链</b>（每步的 thought / query / observation）。
 */
public final class InvestigateMain {

    public static void main(String[] args) throws Exception {
        args = new String[]{"F:\\workspace-dsh\\docproof\\samples-final\\pair",  "pair-05",  "租赁",  "5",  "1"};
        if (args.length < 3) {
            System.out.println("用法: InvestigateMain <pair目录> <pair编号> <主题> [最大步数=5]");
            return;
        }
        Path dir = Path.of(args[0]);
        String pair = args[1];
        String topic = args[2];
        int maxSteps = args.length > 3 ? Integer.parseInt(args[3]) : 5;
        // 初始证据条数：设成 1 就是人为制造"召回不足"，
        // 用来验证"agent 是否能在判官看不到依赖条款时把它找回来"。
        int evidenceLimit = args.length > 4 ? Integer.parseInt(args[4]) : 3;

        String mainDoc = pair + "-main.pdf";
        String suppDoc = pair + "-supp.pdf";
        for (String name : new String[]{mainDoc, suppDoc}) {
            if (!Files.isRegularFile(dir.resolve(name))) {
                System.out.printf("找不到 %s%n", name);
                return;
            }
        }

        DocSearcher searcher = DocSearcher.index(dir, List.of(mainDoc, suppDoc));
        LlmClient llm = LlmClient.fromConfig();

        PairHits ph = searcher.searchPair(topic, mainDoc, suppDoc, evidenceLimit);
        List<Hit> mainHits = keep(new ClauseType(llm), ph.a());
        List<Hit> suppHits = keep(new ClauseType(llm), ph.b());

        System.out.printf("配对 %s · 主题「%s」%n主%2d 条 / 补%2d 条%n",
                pair, topic, mainHits.size(), suppHits.size());

        ChangeJudge.Judgement j = new ChangeJudge(llm).judge(topic, mainHits, suppHits);
        System.out.printf("判定: %s   %s%n", j.verdict(), j.reason());
        if (j.risk() != null && !j.risk().isBlank()) {
            System.out.printf("判官给的残留风险: %s%n", j.risk());
        } else {
            System.out.printf("判官给的残留风险: （无）%n");
        }

        InvestigationAgent agent = new InvestigationAgent(llm, searcher, mainDoc, suppDoc);
        InvestigationAgent.Result r = agent.investigate(topic, mainHits, suppHits, maxSteps);

        System.out.printf("%n===== 依据链（%d 步，调用 %d 次%s）=====%n",
                r.steps().size(), r.llmCalls(), r.budgetExhausted() ? "，步数用尽" : "");
        for (Step s : r.steps()) {
            System.out.printf("第%d步 [%s]%n", s.index(), s.action());
            if (s.thought() != null && !s.thought().isBlank()) {
                System.out.printf("  想法: %s%n", s.thought());
            }
            if (s.query() != null && !s.query().isBlank()) {
                System.out.printf("  检索: 「%s」@ %s%n", s.query(), s.doc());
                System.out.printf("  观察: %s%n", s.observation());
            }
        }
        System.out.printf("%n===== 结论 =====%n%s%n", r.answer());
    }

    private static List<Hit> keep(ClauseType ct, List<Hit> hits) {
        if (hits.isEmpty()) {
            return List.of();
        }
        List<String> quotes = hits.stream().map(Hit::quote).toList();
        List<ClauseType.Verdict> vs = ct.classify(quotes);
        List<Hit> out = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            if (i < vs.size() && vs.get(i).type() == ClauseType.Type.CLAUSE) {
                out.add(hits.get(i));
            }
        }
        return out;
    }
}
