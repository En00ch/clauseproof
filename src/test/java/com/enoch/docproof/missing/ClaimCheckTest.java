package com.enoch.docproof.missing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ClaimCheck} 的行为锁。
 *
 * <p>这几个用例都是<b>真踩过的坑</b>，不是为凑覆盖率：
 * 字符串比对把 9000.00 与 9000 判成不同、PDF 换行把 "30." 和 "0%" 拆开、
 * 裸数字（条款编号）被当成数值断言。
 */
class ClaimCheckTest {

    @Test
    @DisplayName("数值相等但写法不同 → 通过（9000.00 元 vs 9000元）")
    void numericEquality() {
        assertTrue(ClaimCheck.unverified("应付 9000元", "合同价 9000.00 元").isEmpty());
    }

    @Test
    @DisplayName("PDF 换行拆开百分比 → 仍然通过（30. / 0%）")
    void newlineInsidePercent() {
        assertTrue(ClaimCheck.unverified("预付 30%", "预付合同总金额的30.\n0%。").isEmpty());
    }

    @Test
    @DisplayName("理由里出现原文没有的比例 → 报出来")
    void valueNotInEvidence() {
        assertEquals(1, ClaimCheck.unverified("违约金按 0.05% 计算", "违约金按 0.05 计算").size());
    }

    @Test
    @DisplayName("条款编号不算数值断言（避免误报）")
    void clauseNumbersAreIgnored() {
        assertTrue(ClaimCheck.unverified("违反第 3 条、见 2.1.6 条", "任意原文").isEmpty());
    }

    @Test
    @DisplayName("空理由直接通过")
    void blankClaim() {
        assertTrue(ClaimCheck.unverified("  ", "任意原文").isEmpty());
    }
}
