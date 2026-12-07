package com.enoch.docproof.detect;

import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ConflictDetector} 的行为锁。
 *
 * <p>这些用例不是为覆盖率：19 份真实合同里一条矛盾都没有（只有语义矛盾，规则不管），
 * 所以**必须用合成文本证明规则会响**，否则"检测器能工作"这件事没有证据。
 */
class ConflictDetectorTest {

    private static ParseResult doc(String... pages) {
        List<PageText> list = new java.util.ArrayList<>();
        for (int i = 0; i < pages.length; i++) {
            list.add(new PageText(i + 1, pages[i]));
        }
        return new ParseResult(list, List.of(), 0, 0, 0);
    }

    @Test
    @DisplayName("同一份合同出现两个不同的合同总价 → 报一条")
    void twoDifferentAmounts() {
        var conflicts = ConflictDetector.detect(doc(
                "第一条 合同总价为 100,000.00 元，含税。",
                "第十条 双方确认合同总价 120,000 元。"));
        assertEquals(1, conflicts.size());
        assertEquals("AMOUNT", conflicts.get(0).ruleId());
        assertEquals(1, conflicts.get(0).pageA());
        assertEquals(2, conflicts.get(0).pageB());
    }

    @Test
    @DisplayName("金额写法不同但数值相等 → 不算矛盾")
    void sameAmountDifferentFormat() {
        var conflicts = ConflictDetector.detect(doc(
                "合同总价为 100,000.00 元。",
                "合同总金额 100000 元。"));
        assertTrue(conflicts.isEmpty());
    }

    @Test
    @DisplayName("「占合同总金额的 30%（小写：1116000 元）」不能被当成合同金额")
    void percentOfTotalIsNotTotal() {
        var conflicts = ConflictDetector.detect(doc(
                "支付合同总金额的 30%（小写：1116000 元）。",
                "支付合同总金额的 40%（小写：1488000 元）。"));
        assertTrue(conflicts.isEmpty(), "这两句是付款比例，不是合同金额");
    }

    @Test
    @DisplayName("两处付款比例合计不同 → 报一条")
    void paymentSumMismatch() {
        var conflicts = ConflictDetector.detect(doc(
                "付款方式：签订后支付 30%，验收后支付 70%。",
                "付款方式：签订后支付 30%，验收后支付 60%。"));
        assertEquals(1, conflicts.size());
        assertEquals("PAYMENT_SUM", conflicts.get(0).ruleId());
    }

    @Test
    @DisplayName("只有一处金额 → 不报")
    void singleAmount() {
        assertTrue(ConflictDetector.detect(doc("合同总价 19600 元。")).isEmpty());
    }
}
