package com.enoch.docproof.announce;

import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从"变更公告"里抽金额变更（公告模式，L5-B）。
 * <p>不与合同条款比对，只回答一件事：<b>这份公告把哪个数从多少改成了多少</b>。
 * <p>为什么这样设计：公告不是合同，通篇是"事实陈述"（本合同金额为 X、现调整为 Y），
 * 用"只留约定"的过滤器会把两侧都清空。公告的可比对单元是<b>数值变更事实</b>，
 * 而它几乎总是显式写出来的，可以用确定性规则抽取，不必调模型。
 */
public final class AmountChange {

    /** 一条变更：原文怎么说、涉及哪对数值 */
    public record Statement(String doc, int page, int startIncl, int endIncl,
                            String quote, BigDecimal from, BigDecimal to, String kind) {

        /** 变更幅度（to - from）；无 from 时为空 */
        public BigDecimal delta() {
            return from == null ? null : to.subtract(from);
        }
    }

    /** 变更动词：句子里出现任意一个，才认为这句在讲"变更" */
    private static final List<String> CHANGE_VERBS = List.of(
            "调增", "调减", "调整", "变更", "增至", "增加至", "减少至", "修改为", "修订为", "更改为", "增补");

    /** 金额片段：数字 + 单位 */
    private static final Pattern MONEY =
            Pattern.compile("([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*(亿元|万元|元)");

    private AmountChange() {
    }

    /**
     * 在一份文档里找金额变更语句。
     *
     * @param doc 文档名（用于回填）
     */
    public static List<Statement> scan(String doc, NormalizedText nt) {
        List<Statement> out = new ArrayList<>();
        String norm = nt.normText();
        int start = 0;
        for (int i = 0; i <= norm.length(); i++) {
            boolean end = i == norm.length() || SegmentLocator.isTerminator(norm, i);
            if (!end) {
                continue;
            }
            if (i > start) {
                String sentence = norm.substring(start, i);
                if (hasChangeVerb(sentence)) {
                    Statement st = parse(doc, nt, start, i, sentence);
                    if (st != null) {
                        out.add(st);
                    }
                }
            }
            start = i + 1;
        }
        return out;
    }

    private static boolean hasChangeVerb(String s) {
        for (String v : CHANGE_VERBS) {
            if (s.contains(v)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析一句里的金额对。
     * <p>规则：句子里有 ≥2 个金额 → 第一个当 from、最后一个当 to（公告惯用"由 A 调增至 B"）；
     * 只有 1 个 → 视为 TO_ONLY（如"净增加 142,500,000 元"，只有增量没有原值）。
     * <p>同一句里混有"原值"和"调整后"以外的数字（如年份、百分比）时，靠单位过滤掉。
     */
    private static Statement parse(String doc, NormalizedText nt, int from, int to, String sentence) {
        List<BigDecimal> values = new ArrayList<>();
        Matcher m = MONEY.matcher(sentence);
        while (m.find()) {
            BigDecimal v = toYuan(m.group(1), m.group(2));
            if (v != null) {
                values.add(v);
            }
        }
        if (values.isEmpty()) {
            return null;
        }
        int ts = nt.startIncl(from);
        int te = nt.endIncl(to);
        String quote = nt.text().substring(ts, te + 1);

        if (values.size() == 1) {
            return new Statement(doc, 0, ts, te, quote, null, values.get(0), "TO_ONLY");
        }
        BigDecimal first = values.get(0);
        BigDecimal last = values.get(values.size() - 1);
        if (first.compareTo(last) == 0) {
            return null;   // 首尾相同，多半是复述同一笔金额，不算变更
        }
        return new Statement(doc, 0, ts, te, quote, first, last, "FROM_TO");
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
