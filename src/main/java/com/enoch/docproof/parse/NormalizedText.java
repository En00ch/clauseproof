package com.enoch.docproof.parse;

/**
 * 原文 + 归一化副本 + 删除位置表。
 * <p>三者都是"一页"级别的，不能跨页混用。
 * <p>核心约定（§15.1.4）：
 * <ul>
 *   <li>{@code textIndex(i)} 是<b>纯映射</b>，不掺开闭区间语义；</li>
 *   <li>区间内部统一用<b>闭区间</b>，{@code +1} 只出现在 {@link #slice} 里一次；</li>
 *   <li>下标单位是 Java {@code char}（UTF-16 code unit）。</li>
 * </ul>
 */
public final class NormalizedText {

    private final String text;
    private final String normText;
    /** 被删除的 text 下标，升序 */
    private final int[] deleted;

    public NormalizedText(String text, String normText, int[] deleted) {
        this.text = text;
        this.normText = normText;
        this.deleted = deleted;
    }

    public String text() {
        return text;
    }

    public String normText() {
        return normText;
    }

    public int[] deleted() {
        return deleted;
    }

    /**
     * norm 下标 → text 下标。
     * <p>心智模型：{@code textIndex(i) = i + (i 之前一共删了几个)}。
     * <p><b>不是</b>"当前这一位被删没删"——那样会漏掉位移（反例见 §15.1.4-D）。
     */
    public int textIndex(int normIdx) {
        int t = normIdx;
        for (int d : deleted) {
            if (d <= t) {
                t++;
            } else {
                break;
            }
        }
        return t;
    }

    /** 闭区间起点 */
    public int startIncl(int normStart) {
        return textIndex(normStart);
    }

    /** 闭区间终点；{@code normEndExclusive} 是开区间终点 */
    public int endIncl(int normEndExclusive) {
        return textIndex(normEndExclusive - 1);
    }

    /** 唯一的切片入口：{@code +1} 只在这里出现 */
    public String slice(int startIncl, int endIncl) {
        return text.substring(startIncl, endIncl + 1);
    }

    /** 便捷方法：用 norm 的区间直接取原文 */
    public String sliceByNorm(int normStart, int normEndExclusive) {
        return slice(startIncl(normStart), endIncl(normEndExclusive));
    }

    // ---------------- 紧凑视图：抹掉空白后再匹配 ----------------

    /**
     * 去掉空白后的文本（缓存）。
     * <p>为什么需要：PDF 为对齐字距会在词中间插空格，实测出现过
     * {@code "合 同 金 额"}、{@code "数 量"} 这类写法。直接 {@code indexOf("合同金额")}
     * 会 0 命中，且<b>不同文档行为不一致</b>——同一份语料里有的命中、有的不命中，
     * 这是最难排查的一类问题。
     * <p>只抹掉<b>空白</b>（空格、制表、换行、全角空格）。标点保留：
     * 标点是语义边界，抹掉会让"甲。乙"这种断句被错误拼成一个词。
     */
    public String compactText() {
        if (compact == null) {
            buildCompact();
        }
        return compact;
    }

    /**
     * 紧凑视图下标 → norm 下标。
     * <p>命中在紧凑视图上算出来之后，必须映射回 norm 才能开窗、才能换算原文偏移。
     */
    public int compactToNorm(int compactIdx) {
        if (compact == null) {
            buildCompact();
        }
        if (compactIdx < 0 || compactIdx >= compactMap.length) {
            return -1;
        }
        return compactMap[compactIdx];
    }

    private void buildCompact() {
        StringBuilder sb = new StringBuilder(normText.length());
        int[] map = new int[normText.length()];
        int n = 0;
        for (int i = 0; i < normText.length(); i++) {
            char c = normText.charAt(i);
            if (isBlankChar(c)) {
                continue;
            }
            map[n] = i;
            n++;
            sb.append(c);
        }
        compact = sb.toString();
        compactMap = java.util.Arrays.copyOf(map, n);
    }

    private static boolean isBlankChar(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u00A0' || c == '\u3000';
    }

    private String compact;
    private int[] compactMap;
}
