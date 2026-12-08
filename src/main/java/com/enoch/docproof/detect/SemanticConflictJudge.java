package com.enoch.docproof.detect;

import com.enoch.docproof.llm.Json;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.trace.Trace;

/**
 * 语义矛盾的<b>判官</b>：只回答"这两句话是不是在说同一件事，且彼此矛盾"。
 *
 * <p>为什么不让模型自由找矛盾：那样它会编。这里给它<b>两句确定的原文</b>，
 * 只让它做是非判断——错了也容易发现，因为锚点固定。
 */
public final class SemanticConflictJudge {

    /**
     * 判断结果。
     *
     * @param conflict 是否真矛盾
     * @param reason   判定理由（人话）
     */
    public record Verdict(boolean conflict, String reason) {
    }

    private static final String PROMPT = """
            下面是同一份合同里的两处表述，都涉及「__KEYWORD__」：

            【A】__A__

            【B】__B__

            请判断：它们是不是在说**同一件事**，且**彼此矛盾**？

            判"矛盾"的情况举例：
            - A 说不需要缴纳保证金，B 却说应当支付 0.1% 的保证金
            - A 说不需要发票，B 却说应当开具等额发票

            判"不矛盾"的情况举例：
            - 两句话说的是不同阶段/不同对象（如"履约保证金"与"质保金"）
            - 一句话是另一句的例外或补充（如"无息返还"）
            - A 是表头/选项文本，B 是具体约定，但两者并不冲突

            只输出一行 JSON：
            {"conflict": true/false, "reason": "一句话说明理由"}
            """;

    private final LlmClient llm;
    private final int[] calls;

    public SemanticConflictJudge(LlmClient llm, int[] calls) {
        this.llm = llm;
        this.calls = calls;
    }

    /** 判断一对候选 */
    public Verdict judge(SemanticConflictFinder.Candidate c) {
        String prompt = PROMPT
                .replace("__KEYWORD__", c.keyword())
                .replace("__A__", clip(c.aText()))
                .replace("__B__", clip(c.bText()));
        Trace.stage("semantic-conflict");
        if (calls != null) {
            calls[0]++;
        }
        try {
            String content = llm.chat("你是严谨的合同审阅助手，只输出 JSON。", prompt, true).content();
            boolean conflict = Json.bool(content, "conflict", false);
            String reason = Json.string(content, "reason");
            return new Verdict(conflict, reason == null ? "" : reason);
        } catch (Exception e) {
            return new Verdict(false, "调用失败：" + e.getMessage());
        }
    }

    private static String clip(String s) {
        String t = s.replace("\n", " ").strip();
        return t.length() <= 300 ? t : t.substring(0, 300) + "…";
    }
}
