package com.enoch.docproof.parse;

/**
 * 一页的最终文本。
 * <p>坐标基准就是这里的 {@code text}：后面所有 start/end 都是它的下标。
 */
public record PageText(int no, String text) {
}
