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
        // 传进来的是原文，可能带全角 ％（U+FF05），先统一成半角再匹配。
        // 换行要抹掉：PDF 会把 "30." 和 "0%" 断成两行，不抹就匹配不到 30%，
        // 于是把原文写出来的值误判成"推断"（实测 gov-07 的 0.30 被标成 DERIVED）。
        String text = windowText == null ? ""
                : windowText.replace('％', '%').replace('　', ' ').replace("\n", "").replace("\r", "");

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
                // "百分之十"这种中文写法本身不带 %，直接找子串
                if (f.startsWith("百分之")) {
                    if (text.contains(f)) {
                        return true;
                    }
                    continue;
                }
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

    /** 阿拉伯数字 → 中文数字（只处理 1–99，够覆盖"百分之十/百分之二十五"） */
    private static String toChineseNumber(int n) {
        String[] d = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九"};
        if (n < 10) {
            return d[n];
        }
        if (n == 10) {
            return "十";
        }
        int tens = n / 10;
        int ones = n % 10;
        String head = (tens == 1 ? "" : d[tens]) + "十";
        return ones == 0 ? head : head + d[ones];
    }

    private static List<String> forms(String value, boolean percent) {
        List<String> out = new ArrayList<>();
        out.add(value);
        try {
            BigDecimal b = new BigDecimal(value.replace(",", "").trim());
            if (percent) {
                // 0.30 → "30"，另外补一个"百分之十"这种中文写法
                BigDecimal p = b.multiply(new BigDecimal("100")).stripTrailingZeros();
                out.add(p.toPlainString());
                if (p.stripTrailingZeros().scale() <= 0) {
                    int n = p.intValue();
                    if (n >= 1 && n <= 99) {
                        out.add("百分之" + toChineseNumber(n));
                    }
                }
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
