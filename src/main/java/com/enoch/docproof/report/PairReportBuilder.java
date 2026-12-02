package com.enoch.docproof.report;

import com.enoch.docproof.clause.ClauseType;
import com.enoch.docproof.investigate.ChangeJudge;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.retrieve.DocSearcher.PairHits;

import java.util.ArrayList;
import java.util.List;

/**
 * 配对报告：主合同 vs 补充协议，逐主题给结论。
 * <p>这是产品里最有辨识度的一块——不是"再读一遍合同"，而是回答
 * <b>补充协议改了之后，合同整体还是不是自洽的</b>。
 * <p>报告只展示<b>需要人看</b>的结论（新增/变更/矛盾）；
 * 无关主题和检查通过项折叠成一行，避免报告被噪声灌满。
 */
public final class PairReportBuilder {

    /** 一个主题的审查结果（由调用方算好传进来，报告只负责渲染） */
    /**
     * @param votes 投票分布，如 "3/3"（一致）或 "2/3"（两票）——模型判断有运行间波动，
     *              报告必须把不一致暴露出来，而不是假装结论唯一
     */
    public record TopicResult(String topic, ChangeJudge.Verdict verdict,
                              List<Hit> main, List<Hit> supp,
                              int mainIdx, int suppIdx,
                              String reason, String risk, String caveat,
                              String votes, boolean unanimous) {
    }

    private PairReportBuilder() {
    }

    public static String build(String mainDoc, String suppDoc, List<TopicResult> results, long elapsedMs,
                               int llmCalls) {
        long modified = results.stream().filter(r -> r.verdict() == ChangeJudge.Verdict.MODIFIED).count();
        long added = results.stream().filter(r -> r.verdict() == ChangeJudge.Verdict.NEW).count();
        long conflict = results.stream().filter(r -> r.verdict() == ChangeJudge.Verdict.CONFLICT).count();
        long irrelevant = results.stream().filter(r -> r.verdict() == ChangeJudge.Verdict.IRRELEVANT).count();

        StringBuilder html = new StringBuilder(8192);
        html.append(Html.head("合同变更审查报告"));

        html.append("<h1>合同变更审查报告</h1>\n<div class=\"meta\">");
        html.append("主合同 <code>").append(Html.esc(mainDoc)).append("</code>");
        html.append(" &nbsp;·&nbsp; 补充协议 <code>").append(Html.esc(suppDoc)).append("</code>");
        html.append(" &nbsp;·&nbsp; 耗时 ").append(elapsedMs / 1000.0).append(" 秒");
        html.append(" &nbsp;·&nbsp; 模型调用 ").append(llmCalls).append(" 次</div>\n");

        html.append("<div class=\"cards\">\n");
        card(html, String.valueOf(conflict), "矛盾（需处理）");
        card(html, String.valueOf(modified), "变更");
        card(html, String.valueOf(added), "新增");
        card(html, String.valueOf(irrelevant), "无关（已排除）");
        html.append("</div>\n");

        html.append("<h2>逐主题结论</h2>\n");
        appendTable(html, results);

        html.append(Html.tail("生成于 ClauseProof。"
                + "<b>变更（MODIFIED）不等于问题</b>：补充协议本来就是用来改条款的，"
                + "风险在于改了之后主合同里依赖它的条款有没有跟着改。<br>"
                + "「矛盾（CONFLICT）」指两份文档说法不一致、且补充协议<b>没有</b>声明修订。"
                + "每条结论都附两侧原文与页码偏移，可回原 PDF 核对。"));
        return html.toString();
    }

    private static void appendTable(StringBuilder html, List<TopicResult> results) {
        if (results.isEmpty()) {
            html.append("<div class=\"note\">没有可比对的主题。</div>\n");
            return;
        }
        html.append("<table><tr><th>主题</th><th>结论</th><th>主合同</th>"
                + "<th>补充协议</th><th>说明 / 风险</th></tr>\n");

        int skipped = 0;
        for (TopicResult r : results) {
            if (r.verdict() == ChangeJudge.Verdict.IRRELEVANT) {
                skipped++;
                continue;
            }
            boolean isConflict = r.verdict() == ChangeJudge.Verdict.CONFLICT;
            String cls = isConflict ? "conflict" : "kind";
            html.append("<tr><td>").append(Html.esc(r.topic())).append("</td><td><span class=\"tag ")
                    .append(cls).append("\">").append(label(r.verdict())).append("</span>")
                    .append("<div class=\"q\">").append(r.unanimous() ? "" : "票数 ")
                    .append(Html.esc(r.votes())).append("</div></td><td>")
                    .append(quote(r.main(), r.mainIdx()))
                    .append("</td><td>").append(quote(r.supp(), r.suppIdx()))
                    .append("</td><td>").append(Html.esc(r.reason()));
            if (r.risk() != null && !r.risk().isBlank()) {
                html.append("<div class=\"q\">⚠ 残留风险：").append(Html.esc(r.risk())).append("</div>");
            }
            if (r.caveat() != null && !r.caveat().isBlank()) {
                html.append("<div class=\"q\">* ").append(Html.esc(r.caveat())).append("</div>");
            }
            html.append("</td></tr>\n");
        }
        if (skipped > 0) {
            html.append("<tr><td colspan=\"5\" class=\"note\">另有 ").append(skipped)
                    .append(" 个主题判定为无关（命中的句子不是在约定同一件事），未列出</td></tr>\n");
        }
        html.append("</table>\n");
    }

    private static String label(ChangeJudge.Verdict v) {
        return switch (v) {
            case NEW -> "新增";
            case MODIFIED -> "变更";
            case CONFLICT -> "矛盾";
            case IRRELEVANT -> "无关";
        };
    }

    private static String quote(List<Hit> hits, int idx) {
        if (idx < 0 || idx >= hits.size()) {
            return "<span class=\"note\">—</span>";
        }
        Hit h = hits.get(idx);
        return "p" + h.page() + " " + Html.esc(Html.clip(h.quote(), 80));
    }

    private static void card(StringBuilder html, String num, String label) {
        html.append("<div class=\"card\"><b>").append(num).append("</b><span>")
                .append(Html.esc(label)).append("</span></div>\n");
    }

    /**
     * 供工具类调用：把两侧原文转成报告需要的形状。
     * <p><b>只对"判关系"做多轮投票</b>：检索与文本性质分类各跑一次（它们不是波动来源），
     * 判官跑 {@code runs} 次取众数。这样既压住波动，又不把调用数乘三倍。
     */
    public static List<TopicResult> collect(DocSearcher searcher, ClauseType clauseType, ChangeJudge judge,
                                            String mainDoc, String suppDoc, List<String> topics,
                                            int runs, int[] calls) {
        List<TopicResult> out = new ArrayList<>();
        int rounds = Math.max(1, runs);
        for (String topic : topics) {
            PairHits ph = searcher.searchPair(topic, mainDoc, suppDoc, 3);
            if (ph.bothEmpty()) {
                continue;
            }
            List<Hit> mainClauses = keep(clauseType, ph.a());
            List<Hit> suppClauses = keep(clauseType, ph.b());
            calls[0] += 2;

            List<ChangeJudge.Judgement> js = new ArrayList<>();
            for (int i = 0; i < rounds; i++) {
                js.add(judge.judge(topic, mainClauses, suppClauses));
                calls[0]++;
            }
            ChangeJudge.Verdict winner = majority(js);
            ChangeJudge.Judgement picked = js.stream()
                    .filter(j -> j.verdict() == winner).findFirst().orElse(js.get(0));
            int agree = (int) js.stream().filter(j -> j.verdict() == winner).count();

            out.add(new TopicResult(topic, winner, mainClauses, suppClauses,
                    picked.mainIdx(), picked.suppIdx(), picked.reason(), picked.risk(), picked.caveat(),
                    agree + "/" + rounds, agree == rounds));
        }
        return out;
    }

    /**
     * 取众数。规则：
     * <ol>
     *   <li>有绝对多数（&gt; 半数）→ 用它</li>
     *   <li>三票全不同 → <b>优先暴露 CONFLICT</b>，其次 MODIFIED、NEW、IRRELEVANT</li>
     * </ol>
     * 平票时向"更需要人看"的方向倒，而不是藏起来。
     */
    private static ChangeJudge.Verdict majority(List<ChangeJudge.Judgement> js) {
        java.util.Map<ChangeJudge.Verdict, Integer> count = new java.util.EnumMap<>(ChangeJudge.Verdict.class);
        for (ChangeJudge.Judgement j : js) {
            count.merge(j.verdict(), 1, Integer::sum);
        }
        int half = js.size() / 2;
        ChangeJudge.Verdict best = null;
        int bestN = 0;
        for (var e : count.entrySet()) {
            if (e.getValue() > bestN) {
                best = e.getKey();
                bestN = e.getValue();
            }
        }
        if (bestN > half) {
            return best;
        }
        for (ChangeJudge.Verdict v : new ChangeJudge.Verdict[]{
                ChangeJudge.Verdict.CONFLICT, ChangeJudge.Verdict.MODIFIED,
                ChangeJudge.Verdict.NEW, ChangeJudge.Verdict.IRRELEVANT}) {
            if (count.containsKey(v)) {
                return v;
            }
        }
        return best == null ? ChangeJudge.Verdict.IRRELEVANT : best;
    }

    private static List<Hit> keep(ClauseType clauseType, List<Hit> hits) {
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
}
