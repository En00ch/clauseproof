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
    public record TopicResult(String topic, ChangeJudge.Verdict verdict,
                              List<Hit> main, List<Hit> supp,
                              int mainIdx, int suppIdx,
                              String reason, String risk, String caveat) {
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
                    .append(cls).append("\">").append(label(r.verdict())).append("</span></td><td>")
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

    /** 供工具类调用：把两侧原文转成报告需要的形状 */
    public static List<TopicResult> collect(DocSearcher searcher, ClauseType clauseType, ChangeJudge judge,
                                            String mainDoc, String suppDoc, List<String> topics,
                                            int[] calls) {
        List<TopicResult> out = new ArrayList<>();
        for (String topic : topics) {
            PairHits ph = searcher.searchPair(topic, mainDoc, suppDoc, 3);
            if (ph.bothEmpty()) {
                continue;
            }
            List<Hit> mainClauses = keep(clauseType, ph.a());
            List<Hit> suppClauses = keep(clauseType, ph.b());
            calls[0] += 2;
            ChangeJudge.Judgement j = judge.judge(topic, mainClauses, suppClauses);
            calls[0]++;
            out.add(new TopicResult(topic, j.verdict(), mainClauses, suppClauses,
                    j.mainIdx(), j.suppIdx(), j.reason(), j.risk(), j.caveat()));
        }
        return out;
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
