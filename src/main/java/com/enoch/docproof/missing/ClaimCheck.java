package com.enoch.docproof.missing;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 校验"模型给出的理由"里引用的数字，是否真的在给它的原文里出现过。
 * <p><b>为什么需要</b>：实测出现过程序在理由里写"违约金按 0.05% 计算"，
 * 而原文是 {@code 0.05 ??算}——数字在，单位被占位符吃掉，模型自己补了个 %。
 * 引文对得上，但结论里的量纲是模型加的。理由字段是自由文本，
 * 前面所有校验（引文逐字比对、偏移自检）都管不到它，但报告会展示，
 * 所以必须单独查一遍。
 * <p><b>按数值比，不按字符串比</b>：原文是 {@code 9000.00 元}、理由写 {@code 9000元}，
 * 字符串不等但数值相等。早期版本用 contains 比对，把正确的轮次误判成
 * "理由含原文未出现的数字"，一次就把整轮投票作废——比不校验更糟。
 * <p><b>只查带量词的数字</b>（%、年、日、天、元、万元、亿元、小时、个工作日），
 * 不查裸数字：模型常写"第 3 条""2.1.6 条"，那是条款编号，查会产生大量误报。
 */
public final class ClaimCheck {

    private ClaimCheck() {
    }

    /** 数字 + 量词 */
    private static final Pattern QUANTITY = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(%|年|个月|个工作日|个?小时|日|天|万元|亿元|元)");

    /** 一条"数值断言" */
    private record Quantity(BigDecimal value, String unit) {
    }

    /**
     * 返回理由里<b>在原文中找不到对应数值</b>的断言（保留原始写法，便于阅读）。
     *
     * @param claim    模型给的理由 / 风险说明
     * @param evidence 给模型看的原文（多句拼起来的）
     */
    public static List<String> unverified(String claim, String evidence) {
        List<String> bad = new ArrayList<>();
        if (claim == null || claim.isBlank()) {
            return bad;
        }
        // 两侧都先抹掉空白再比：表格里 "总⾦额的30." 换行 "0%。" 拼起来才是 30%，
        // 不抹空白会把正确断言判成"原文没有"。
        String claimFlat = squash(claim);
        List<Quantity> pool = extract(evidence);
        Matcher m = QUANTITY.matcher(claimFlat);
        while (m.find()) {
            BigDecimal v = toValue(m.group(1));
            String unit = m.group(2);
            if (v == null) {
                continue;
            }
            boolean found = pool.stream().anyMatch(q ->
                    q.unit().equals(unit) && q.value().compareTo(v) == 0);
            if (!found) {
                bad.add(m.group(1) + unit);
            }
        }
        return bad;
    }

    private static List<Quantity> extract(String text) {
        List<Quantity> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        Matcher m = QUANTITY.matcher(squash(text));
        while (m.find()) {
            BigDecimal v = toValue(m.group(1));
            if (v != null) {
                out.add(new Quantity(v, m.group(2)));
            }
        }
        return out;
    }

    /** 去掉所有空白（含换行/全角空格），PDF 的排版断行不该影响数值比对 */
    private static String squash(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r' && c != '\u00A0' && c != '\u3000') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static BigDecimal toValue(String s) {
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
