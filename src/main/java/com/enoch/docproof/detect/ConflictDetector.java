package com.enoch.docproof.detect;

import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 单文档矛盾检测：同一个事实在文档里出现了两种说法。
 *
 * <p><b>为什么用规则而不是模型</b>：矛盾的本质是"同一事实、两个取值"，
 * 这可以由"抽同一个字段的多次出现"直接得出——不需要模型判断。
 * 模型只适合判断"这两种说法算不算同一件事"，而那一层我们暂时不做，
 * 宁可少报，也不要编。
 *
 * <p><b>只做两类高置信规则</b>：
 * <ol>
 *   <li>金额：合同总价/总金额/合同金额 出现不同的数值</li>
 *   <li>付款比例：同一份文档里两处付款比例之和不同（如 30+70 vs 30+60）</li>
 * </ol>
 *
 * <p><b>不做</b>：语义矛盾（如"是否需要保证金：无"却写了缴纳条款）——
 * 那需要理解文字，规则做不到，硬做会变成大量误报。
 */
public final class ConflictDetector {

    /**
     * 一条矛盾。
     *
     * @param ruleId  规则标识（AMOUNT / PAYMENT_SUM）
     * @param field   涉及的字段
     * @param aText   A 处的原文片段
     * @param bText   B 处的原文片段
     */
    public record Conflict(String ruleId, String field, String note,
                           int pageA, int startA, int endA, String aText,
                           int pageB, int startB, int endB, String bText) {
    }

    /**
     * 金额断言：合同总价/总金额… <b>直接</b>跟一个数 + 单位。
     *
     * <p>中间的桥不允许出现百分号：否则"占合同总金额的 30%（小写：1116000 元）"
     * 会被当成合同金额——实测第一版就是这么误报的。
     */
    private static final Pattern AMOUNT = Pattern.compile(
            "(合同总价|合同总金额|总价款|合同金额|总金额|价款合计)"
                    + "[^。；%％\\n]{0,16}?"
                    + "([0-9][0-9,，]*(?:\\.[0-9]+)?)\\s*(万元|元)");

    /** 付款比例：句子里至少两个百分数 */
    private static final Pattern PERCENT = Pattern.compile("(\\d{1,3}(?:\\.\\d+)?)\\s*%");

    private static final Pattern PAY_SENTENCE = Pattern.compile(
            "[^。；\\n]{0,60}(付款|支付)[^。；\\n]{0,120}");

    private ConflictDetector() {
    }

    /** 扫描整份文档，返回矛盾列表（可能为空） */
    public static List<Conflict> detect(ParseResult parsed) {
        List<Conflict> out = new ArrayList<>();
        out.addAll(amountConflicts(parsed));
        out.addAll(paymentSumConflicts(parsed));
        return out;
    }

    /** 规则 1：同一"合同金额"标签下出现不同的数 */
    private static List<Conflict> amountConflicts(ParseResult parsed) {
        Map<String, List<Anchor>> byValue = new LinkedHashMap<>();
        for (PageText page : parsed.pages()) {
            Matcher m = AMOUNT.matcher(page.text());
            while (m.find()) {
                String unit = m.group(3);
                String raw = m.group(2).replace(",", "").replace("，", "");
                // 统一到"元"再去尾零：3 万 = 30000、100000.00 = 100000
                java.math.BigDecimal v = new java.math.BigDecimal(raw);
                if ("万元".equals(unit)) {
                    v = v.multiply(java.math.BigDecimal.valueOf(10000));
                }
                String norm = v.stripTrailingZeros().toPlainString();
                byValue.computeIfAbsent(norm, k -> new ArrayList<>())
                        .add(new Anchor(page.no(), m.start(), m.end() - 1, m.group().strip()));
            }
        }
        return firstTwoDifferent(byValue, "AMOUNT", "金额",
                "同一份合同里出现了不同的合同金额");
    }

    /** 规则 2：两处付款比例之和不同 */
    private static List<Conflict> paymentSumConflicts(ParseResult parsed) {
        Map<String, List<Anchor>> bySum = new LinkedHashMap<>();
        for (PageText page : parsed.pages()) {
            Matcher m = PAY_SENTENCE.matcher(page.text());
            while (m.find()) {
                String sentence = m.group();
                Matcher pm = PERCENT.matcher(sentence);
                List<Double> percents = new ArrayList<>();
                while (pm.find()) {
                    percents.add(Double.parseDouble(pm.group(1)));
                }
                if (percents.size() < 2) {
                    continue;
                }
                double sum = percents.stream().mapToDouble(Double::doubleValue).sum();
                if (sum < 50 || sum > 130) {
                    continue;   // 明显不是"分期合计"，跳过
                }
                String key = String.format("%.1f", sum);
                bySum.computeIfAbsent(key, k -> new ArrayList<>()).add(
                        new Anchor(page.no(), m.start(), m.end() - 1, sentence.strip()));
            }
        }
        return firstTwoDifferent(bySum, "PAYMENT_SUM", "付款比例",
                "同一份合同里出现了两种付款比例合计");
    }

    /** 取两个不同的取值，各挑一个锚点组成一条矛盾 */
    private static List<Conflict> firstTwoDifferent(Map<String, List<Anchor>> byValue, String rule,
                                                    String field, String note) {
        List<Conflict> out = new ArrayList<>();
        if (byValue.size() < 2) {
            return out;
        }
        List<String> keys = new ArrayList<>(byValue.keySet());
        for (int i = 0; i < keys.size() && i < 2; i++) {
            for (int j = i + 1; j < keys.size() && out.isEmpty(); j++) {
                Anchor a = byValue.get(keys.get(i)).get(0);
                Anchor b = byValue.get(keys.get(j)).get(0);
                out.add(new Conflict(rule, field, note,
                        a.page(), a.start(), a.end(), a.text(),
                        b.page(), b.start(), b.end(), b.text()));
            }
        }
        return out;
    }

    /** 命中位置 */
    private record Anchor(int page, int start, int end, String text) {
    }
}
