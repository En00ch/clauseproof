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
}
