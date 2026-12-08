package com.enoch.docproof.detect;

import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SemanticConflictFinder} 的行为锁（纯规则，不调用模型）。
 *
 * <p>这类"规则找候选 + 模型判断"的设计，风险全在<b>候选找错</b>：
 * 找多了浪费调用、找少了漏问题。所以这里锁的是候选集合，不是最终判定。
 */
class SemanticConflictFinderTest {

    private static ParseResult doc(String... pages) {
        List<PageText> list = new ArrayList<>();
        for (int i = 0; i < pages.length; i++) {
            list.add(new PageText(i + 1, pages[i]));
        }
        return new ParseResult(list, List.of(), 0, 0, 0);
    }

    @Test
    @DisplayName("「保证金（无）」+「应支付 0.1% 保证金」→ 一对候选")
    void negationVsAffirm() {
        var list = SemanticConflictFinder.find(doc(
                "1、履约保证金（无）。",
                "本合同签订后3个工作日内，乙方应向甲方支付不超过合同总价0.1%的履约保证金。"));
        assertEquals(1, list.size());
        assertEquals("履约保证金", list.get(0).keyword());
    }

    @Test
    @DisplayName("同一对句子被多个关键词命中时只报一次")
    void dedupeByAnchors() {
        // "履约保证金" 同时包含 "保证金"，两个关键词都会命中同一对句子
        var list = SemanticConflictFinder.find(doc(
                "履约保证金：无。",
                "乙方应当缴纳合同总价0.1%的履约保证金。"));
        assertEquals(1, list.size(), "同一对句子只应产生一条候选");
    }

    @Test
    @DisplayName("只有肯定表述 → 不是矛盾")
    void onlyAffirmative() {
        assertTrue(SemanticConflictFinder.find(doc(
                "乙方应当缴纳履约保证金。",
                "履约保证金在验收后无息返还。")).isEmpty());
    }

    @Test
    @DisplayName("只有否定表述 → 不是矛盾")
    void onlyNegation() {
        assertTrue(SemanticConflictFinder.find(doc(
                "本项目无需缴纳保证金。",
                "保证金不适用。")).isEmpty());
    }

    @Test
    @DisplayName("条件句里同时出现否定和肯定 → 不参与（避免把「如未…则…」当矛盾）")
    void conditionalSentenceSkipped() {
        var list = SemanticConflictFinder.find(doc(
                "如乙方未缴纳履约保证金，则视为放弃中标。",
                "履约保证金：无。"));
        assertTrue(list.isEmpty(), "条件句不应被当成否定断言");
    }

    @Test
    @DisplayName("最多 3 对候选（再多就不是矛盾，是文档写得乱）")
    void cappedAtThree() {
        var list = SemanticConflictFinder.find(doc(
                "履约保证金：无。发票：无。质保金：无。",
                "乙方应当缴纳履约保证金。乙方应当开具发票。乙方应当缴纳质保金。"));
        assertTrue(list.size() <= 3);
    }
}
