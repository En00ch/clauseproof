package com.enoch.docproof.parse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link NormalizedText} 的坐标换算锁。
 *
 * <p>它是全项目的坐标基准：所有 start/end、引文、高亮都建在它上面。
 * 一旦换算错一位，报告里的证据就会整体偏移——而 {@code ReportVerifier}
 * 只能发现"切出来的字不一样"，发现不了"整体错位一个字"。
 */
class NormalizedTextTest {

    /** 原文 "甲乙 丙丁"，删掉下标 2 的空格 → normText "甲乙丙丁" */
    private static NormalizedText sample() {
        return new NormalizedText("甲乙 丙丁", "甲乙丙丁", new int[]{2});
    }

    @Test
    @DisplayName("删除点之后的 norm 下标要顺移一位")
    void textIndexShiftsAfterDeletion() {
        NormalizedText nt = sample();
        assertEquals(0, nt.textIndex(0));   // 甲
        assertEquals(1, nt.textIndex(1));   // 乙
        assertEquals(3, nt.textIndex(2));   // 丙（原文下标 3，空格占了 2）
        assertEquals(4, nt.textIndex(3));   // 丁
    }

    @Test
    @DisplayName("闭区间切片：endIncl 是最后一个字符的下标")
    void sliceIsInclusive() {
        NormalizedText nt = sample();
        // norm [1,3) = "乙丙" → text [1,3] = "乙 丙"（含中间被删的空格）
        assertEquals("乙 丙", nt.slice(nt.startIncl(1), nt.endIncl(3)));
    }

    @Test
    @DisplayName("删除点之前的区间不受影响")
    void beforeDeletion() {
        NormalizedText nt = sample();
        assertEquals("甲", nt.slice(nt.startIncl(0), nt.endIncl(1)));
    }
}
