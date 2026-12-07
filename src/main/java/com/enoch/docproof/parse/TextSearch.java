package com.enoch.docproof.parse;

/**
 * 文本检索的小工具：只数出现次数，不做语义。
 * <p>W1 的缺失检测就靠它——<b>0 命中 = 没写</b>。
 */
public final class TextSearch {

    private TextSearch() {
    }

    /**
     * 统计 {@code word} 在 {@code text} 里出现几次（不重叠）。
     * <p>{@code word} 为空返回 0。
     */
    public static int count(String text, String word) {
        if (text == null || word == null || word.isEmpty()) {
            return 0;
        }
        int n = 0;
        int from = 0;
        while (true) {
            int i = text.indexOf(word, from);
            if (i < 0) {
                break;
            }
            n++;
            from = i + word.length();
        }
        return n;
    }

    /** 一组词里任意一个出现过就算命中，返回总命中次数 */
    public static int countAny(String text, Iterable<String> words) {
        int n = 0;
        for (String w : words) {
            n += count(text, w);
        }
        return n;
    }
}
