package com.enoch.docproof.parse;

import java.util.ArrayList;
import java.util.List;

/**
 * 归一化：逐字符扫描，<b>不是正则替换</b>（§15.1.4-B）。
 * <p>规则目前三条：
 * <ol>
 *   <li>全角 → 半角（一对一，位置不变）</li>
 *   <li>行尾连字符 + 换行 → 两个都删（产生删除点）</li>
 *   <li>其余原样保留</li>
 * </ol>
 * <p>原文一个字都不改；只产出用于检索的副本和删除位置表。
 */
public final class TextNormalizer {

    private TextNormalizer() {
    }

    public static NormalizedText normalize(String text) {
        StringBuilder norm = new StringBuilder(text.length());
        List<Integer> deleted = new ArrayList<>();

        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);

            // 规则 2：行尾连字符 + 换行 → 两个都删
            if (c == '-' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                deleted.add(i);
                deleted.add(i + 1);
                i++;
                continue;
            }

            // 规则 1：全角 → 半角（一对一，不产生删除点）
            norm.append(toHalfWidth(c));
        }

        int[] arr = new int[deleted.size()];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = deleted.get(i);
        }
        return new NormalizedText(text, norm.toString(), arr);
    }

    /**
     * 自检：归一化可逆性（§15.1.4-F）。
     * <p>
     * <b>注意断言的形式</b>：因为规则 1 是"替换"（全角→半角），
     * 所以不能断言 {@code norm[i] == text[textIndex(i)]}，
     * 只能断言 <b>再施加一次同样的变换后相等</b>：
     * {@code norm[i] == toHalfWidth(text[textIndex(i)])}。
     * <p>O(n) 一次走完。
     */
    public static boolean selfCheck(NormalizedText nt) {
        String text = nt.text();
        String norm = nt.normText();
        int[] deleted = nt.deleted();

        int t = 0;
        int di = 0;
        for (int i = 0; i < norm.length(); i++) {
            while (di < deleted.length && deleted[di] == t) {
                t++;
                di++;
            }
            if (t >= text.length()) {
                return false;
            }
            if (toHalfWidth(text.charAt(t)) != norm.charAt(i)) {
                return false;
            }
            t++;
        }
        return true;
    }

    /**
     * 全角 ASCII 区（U+FF01–U+FF5E）→ 半角（−0xFEE0）；全角空格 U+3000 → 半角空格。
     * <p>另外单独处理 <b>U+FFE5 全角￥ → U+00A5 ¥</b>：它不在 ASCII 全角区里，
     * 漏掉的话金额正则 {@code (?:¥|人民币)} 在所有写"￥1,000"的合同上都会失效。
     * <p>只做一对一替换，保证长度不变。
     */
    static char toHalfWidth(char c) {
        if (c == '\u3000') {
            return ' ';
        }
        if (c == '\uFFE5') {
            return '\u00A5';
        }
        if (c >= '\uFF01' && c <= '\uFF5E') {
            return (char) (c - 0xFEE0);
        }
        return c;
    }
}
