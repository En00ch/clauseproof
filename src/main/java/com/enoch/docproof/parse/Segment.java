package com.enoch.docproof.parse;

/**
 * 一个"窗口"：从某页文本里切出来的一段，用来喂给抽取。
 * <p>
 * <b>坐标是双份的</b>：{@code normStart/normEnd} 是归一化文本里的位置（检索用），
 * {@code textStartIncl/textEndIncl} 是原文里的位置（引用用）。
 * 两者靠 {@link NormalizedText} 的删除表换算。
 */
public record Segment(int page, NormalizedText pageText, int normStart, int normEnd) {

    /** 归一化副本，正则跑在这上面 */
    public String normalized() {
        return pageText.normText().substring(normStart, normEnd);
    }

    /** 原文片段（引用必须用它，不能用归一化后的） */
    public String original() {
        return pageText.sliceByNorm(normStart, normEnd);
    }

    public int textStartIncl() {
        return pageText.startIncl(normStart);
    }

    public int textEndIncl() {
        return pageText.endIncl(normEnd);
    }

    public int length() {
        return normEnd - normStart;
    }
}
