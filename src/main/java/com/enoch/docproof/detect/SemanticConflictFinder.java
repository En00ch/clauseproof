package com.enoch.docproof.detect;

import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 语义矛盾的<b>候选发现器</b>：规则负责"找出可能打架的两句话"，模型负责"判断是否真打架"。
 *
 * <p><b>为什么这样分工</b>：语义矛盾（"要不要交保证金"——一处写"无"、另一处写"0.1%"）
 * 光靠规则判不准，但<b>找候选</b>可以很确定：同一关键词下，一句否定 + 一句肯定。
 * 把"判断"交给模型，把"定位"留在规则里——结论仍能回原文核对。
 *
 * <p><b>只做"否定 vs 肯定"这一种形态</b>：它是最常见、也最容易被人忽略的一类
 * （表头勾选"无"，正文却写了缴纳条款）。其他语义冲突先不做，避免误报。
 */
public final class SemanticConflictFinder {

    /**
     * 一对候选。
     *
     * @param keyword 触发关键词（保证金 / 发票 …）
     */
    public record Candidate(String keyword, int pageA, int startA, int endA, String aText,
                            int pageB, int startB, int endB, String bText) {
    }

    /** 参与检测的关键词：都是"要么有、要么没有"的事项 */
    private static final List<String> KEYWORDS = List.of("履约保证金", "保证金", "发票", "质保金");

    /**
     * 否定表述。
     *
     * <p>「无」必须单独成词：只认 {@code （无）}、{@code ：无}、{@code 无。} 这类形态，
     * 否则「无息返还」「无条件」「无法」都会被当成否定——实测第一版就误报了
     * 「履约保证金在验收后无息返还」。
     */
    private static final Pattern NEGATION = Pattern.compile(
            "(无需|不需要|不须缴纳|不缴纳|免收|不收取|不适用|不要求"
                    + "|无(?=[）)：:。；;、\\s]|$))");

    /** 肯定表述（真的要求交/开/付） */
    private static final Pattern AFFIRM = Pattern.compile(
            "(应.{0,4}缴纳|应当.{0,4}缴纳|需.{0,4}缴纳|应.{0,4}支付|应当.{0,4}支付|需.{0,4}支付"
                    + "|应.{0,4}开具|应当.{0,4}开具|应.{0,4}提供)");

    private SemanticConflictFinder() {
    }

    /** 扫描整份文档，返回候选对（可能为空） */
    public static List<Candidate> find(ParseResult parsed) {
        List<Candidate> out = new ArrayList<>();
        // 同一对句子会被多个关键词各命中一次（"履约保证金"也含"保证金"），
        // 用 A/B 的锚点去重，否则同一个矛盾会判两遍、花两次调用
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String keyword : KEYWORDS) {
            List<Sent> neg = new ArrayList<>();
            List<Sent> aff = new ArrayList<>();
            for (PageText page : parsed.pages()) {
                for (Sent s : sentences(page.text(), page.no())) {
                    if (!s.text().contains(keyword)) {
                        continue;
                    }
                    // 一句话里同时有否定和肯定时，不参与（那是"如果没有…则…"这类条件句）
                    boolean hasNeg = NEGATION.matcher(s.text()).find();
                    boolean hasAff = AFFIRM.matcher(s.text()).find();
                    if (hasNeg && !hasAff) {
                        neg.add(s);
                    } else if (hasAff && !hasNeg) {
                        aff.add(s);
                    }
                }
            }
            if (neg.isEmpty() || aff.isEmpty()) {
                continue;
            }
            Sent a = neg.get(0);
            Sent b = aff.get(0);
            String key = a.page() + ":" + a.start() + ":" + b.page() + ":" + b.start();
            if (!seen.add(key)) {
                continue;
            }
            out.add(new Candidate(keyword,
                    a.page(), a.start(), a.end(), a.text(),
                    b.page(), b.start(), b.end(), b.text()));
            if (out.size() >= 3) {
                return out;   // 最多 3 对：再多就不是"矛盾"，是文档写得乱
            }
        }
        return out;
    }

    /** 按句号/分号/换行切句，并保留原文偏移 */
    private static List<Sent> sentences(String text, int page) {
        List<Sent> out = new ArrayList<>();
        Matcher m = Pattern.compile("[^。；\\n]{4,200}").matcher(text);
        while (m.find()) {
            String s = m.group();
            if (s.isBlank()) {
                continue;
            }
            out.add(new Sent(page, m.start(), m.end() - 1, s.strip()));
        }
        return out;
    }

    private record Sent(int page, int start, int end, String text) {
    }
}
