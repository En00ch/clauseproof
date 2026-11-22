package com.enoch.docproof.extract;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 把值分成两类：<b>原文写出来的</b>（written）和<b>推断出来的</b>（derived）。
 * <p>
 * 判定很直接：<b>这个数能不能在原文窗口里找到对应写法</b>。
 * <pre>
 * 原文："预付合同金额的 30%，验收合格后付清全部剩余货款"
 * 模型给 "0.30,0.70"
 *   → 0.30 能在原文找到 "30%"  → written
 *   → 0.70 找不到（原文只写"剩余货款"）→ derived
 * </pre>
 * <p>为什么必须分：<b>written 一定带可核对的引文，derived 没有。</b>
 * 报告里两者混在一起，用户点开引文验证时会发现"这个数原文里没有"。
 */
public final class ValueSplitter {

    public record Split(List<String> written, List<String> derived) {
    }

    private ValueSplitter() {
    }

    public static Split split(String type, List<String> values, String windowText) {
        List<String> written = new ArrayList<>();
        List<String> derived = new ArrayList<>();
        boolean percent = type != null && type.toLowerCase().contains("percent");
        String text = windowText == null ? "" : windowText;

        for (String v : values) {
            if (v == null || v.isBlank()) {
                continue;
            }
            String t = v.trim();
            if (appearsIn(text, t, percent)) {
                written.add(t);
            } else {
                derived.add(t);
            }
        }
        return new Split(written, derived);
    }

    /** 在原文里找这个数的"形态"：百分比按 30% 找，金额按 7500000 / 7,500,000 找 */
    private static boolean appearsIn(String text, String value, boolean percent) {
        List<String> forms = forms(value, percent);
        for (String f : forms) {
            if (f.isEmpty()) {
                continue;
            }
            if (percent) {
                // 允许 "30 %"、"30.0%"
                String regex = "(?<![\\d.])" + Pattern.quote(f) + "(?:\\.0+)?\\s*%";
                if (Pattern.compile(regex).matcher(text).find()) {
                    return true;
                }
            } else if (text.contains(f)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> forms(String value, boolean percent) {
        List<String> out = new ArrayList<>();
        out.add(value);
        try {
            BigDecimal b = new BigDecimal(value.replace(",", "").trim());
            if (percent) {
                // 0.30 → "30"
                BigDecimal p = b.multiply(new BigDecimal("100")).stripTrailingZeros();
                out.add(p.toPlainString());
            } else {
                out.add(b.stripTrailingZeros().toPlainString());
                // 千分位写法
                out.add(String.format("%,d", b.toBigInteger()));
            }
        } catch (NumberFormatException ignored) {
            // 非数值（比如日期、文本）就只按原样匹配
        }
        return out;
    }
}
