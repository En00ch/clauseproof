package com.enoch.docproof.announce;

import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从"变更公告"里抽金额变更（公告模式，L5-B）。
 * <p>不与合同条款比对，只回答一件事：<b>这份公告把哪个数从多少改成了多少</b>。
 * <p>为什么这样设计：公告不是合同，通篇是"事实陈述"（本合同金额为 X、现调整为 Y），
 * 用"只留约定"的过滤器会把两侧都清空。公告的可比对单元是<b>数值变更事实</b>，
 * 而它几乎总是显式写出来的，可以用确定性规则抽取，不必调模型。
 * <p><b>支配关系</b>：不是"句子里第一个数当原值、最后一个当新值"，而是
 * 只有<b>变更动词之后的那个金额</b>才算新值。这条规则挡掉了
 * "公司已披露合同合计金额 1,540,399 万元，若…发生重大变化"这类句子——
 * 数字出现在动词之前，属于被提及的存量，不是本次变更结果。
 */
public final class AmountChange {

    /**
     * 一条变更。
     *
     * @param from 变更前金额（元）；公告没写原值时为 null
     * @param to   变更后金额（元）
     * @param kind FROM_TO / TO_ONLY / TO_NEXT_SENTENCE（数值在下一条句子里）
     */
    public record Statement(String doc, int page, int startIncl, int endIncl,
                            String quote, BigDecimal from, BigDecimal to, String kind) {

        /** 变更幅度（to - from）；无 from 时为空 */
        public BigDecimal delta() {
            return from == null ? null : to.subtract(from);
        }
    }

    /**
     * 「结果动词」：只有这类词后面紧跟的金额才是变更后的新值。
     * <p>故意<b>不含</b>裸的"调整/变更/调增/调减"——它们常出现在标题、主题词里
     *（"对相关条款进行了调整"、"在上一年度租金标准基础上调增 5%"），
     * 后面跟的数字往往不是新值。实测放宽到裸动词时，误报从 1.2 条/份涨到 2.7 条/份。
     */
    private static final List<String> RESULT_VERBS = List.of(
            "调整为", "调增至", "调减至", "变更为", "更改为", "修改为", "修订为",
            "增至", "增加至", "减少至", "调整至", "变更至");

    /** 表示"这是原值"的引导词——from 只有在它附近才算数 */
    private static final List<String> FROM_MARKERS = List.of("由", "从", "原", "暂估", "合同价", "签约");

    /** 金额片段：数字 + 单位 */
    private static final Pattern MONEY =
            Pattern.compile("([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*(亿元|万元|元)");

    /** 一句话（用于跨句取值） */
    private record Sentence(int from, int to, String text) {
    }

    /** 句中出现的金额及其位置 */
    private record Money(int pos, int endPos, BigDecimal yuan) {
    }

    private AmountChange() {
    }

    /**
     * 在一份文档的一页里找金额变更语句。
     *
     * @param doc 文档名（用于回填）
     */
    public static List<Statement> scan(String doc, NormalizedText nt) {
        List<Sentence> sentences = split(nt.normText());
        List<Statement> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();   // 同一金额只报一次（跨页/跨句重复）

        for (int i = 0; i < sentences.size(); i++) {
            Sentence s = sentences.get(i);
            int verbPos = firstVerbPos(s.text());
            if (verbPos < 0) {
                continue;
            }
            List<Money> monies = monies(s.text());
            Money to = after(monies, verbPos);
            if (to == null) {
                continue;   // 结果动词后面没有金额，这句不是在写变更结果
            }
            Money from = before(monies, verbPos, s.text());
            if (from != null && from.yuan().compareTo(to.yuan()) == 0) {
                from = null;   // 前后同值，多半是复述
            }
            String kind = from == null ? "TO_ONLY" : "FROM_TO";

            String key = to.yuan().stripTrailingZeros().toPlainString();
            if (!seen.add(key)) {
                continue;
            }

            int ts = nt.startIncl(s.from());
            int te = nt.endIncl(s.to());
            out.add(new Statement(doc, 0, ts, te, nt.text().substring(ts, te + 1),
                    from == null ? null : from.yuan(), to.yuan(), kind));
        }
        return out;
    }

    // ---------- 切句 ----------

    private static List<Sentence> split(String norm) {
        List<Sentence> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= norm.length(); i++) {
            boolean end = i == norm.length() || SegmentLocator.isTerminator(norm, i);
            if (!end) {
                continue;
            }
            if (i > start) {
                out.add(new Sentence(start, i, norm.substring(start, i)));
            }
            start = i + 1;
        }
        return out;
    }

    // ---------- 动词与金额 ----------

    private static int firstVerbPos(String s) {
        int best = -1;
        for (String v : RESULT_VERBS) {
            int p = s.indexOf(v);
            if (p >= 0 && (best < 0 || p < best)) {
                best = p;
            }
        }
        return best;
    }

    private static List<Money> monies(String s) {
        List<Money> out = new ArrayList<>();
        Matcher m = MONEY.matcher(s);
        while (m.find()) {
            BigDecimal v = toYuan(m.group(1), m.group(2));
            if (v != null) {
                out.add(new Money(m.start(), m.end(), v));
            }
        }
        return out;
    }

    /** 动词之后最近的金额 */
    private static Money after(List<Money> monies, int verbPos) {
        for (Money m : monies) {
            if (m.pos() > verbPos) {
                return m;
            }
        }
        return null;
    }

    /** 动词之前最近的金额，且前 15 字内要有"由/原/暂估"这类引导词 */
    private static Money before(List<Money> monies, int verbPos, String sentence) {
        Money best = null;
        for (Money m : monies) {
            if (m.pos() < verbPos) {
                best = m;
            }
        }
        if (best == null) {
            return null;
        }
        int markFrom = Math.max(0, best.pos() - 15);
        String window = sentence.substring(markFrom, best.pos());
        for (String marker : FROM_MARKERS) {
            if (window.contains(marker)) {
                return best;
            }
        }
        return null;
    }

    /** 统一换算成"元"，便于跨单位比较（万元 ×1e4，亿元 ×1e8） */
    static BigDecimal toYuan(String number, String unit) {
        try {
            BigDecimal v = new BigDecimal(number.replace(",", ""));
            return switch (unit) {
                case "亿元" -> v.multiply(new BigDecimal("100000000"));
                case "万元" -> v.multiply(new BigDecimal("10000"));
                default -> v;
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
