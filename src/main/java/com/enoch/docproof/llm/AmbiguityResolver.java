package com.enoch.docproof.llm;

import com.enoch.docproof.parse.Segment;
import com.enoch.docproof.schema.DocSchema;

import java.util.List;

/**
 * 歧义判定：<b>规则抽到多个值时，让模型挑一个</b>。
 * <p>
 * 这是本项目里<b>第一个真正调用模型的地方</b>，但它不是 agent：
 * 输入一段文本 + 字段定义，输出一个值，无状态、单轮、可重试。
 * <p>
 * 关键约束：模型给的 {@code quote} 必须能在窗口原文里<b>精确找到</b>，
 * 找不到就标 {@code UNVERIFIED}——不猜、不修正、不"差不多就行"。
 */
public final class AmbiguityResolver {

    private static final String SYSTEM = """
            你是一个严谨的合同条款抽取器。
            你只输出 JSON，不输出解释性文字。
            你给出的 quote 必须是从原文中逐字复制的一段话，不能改写、不能加省略号。
            """;

    /** 判定结果 */
    public record Resolved(boolean found, String value, String quote, String reason,
                           String status, int page, int startIncl, int endIncl, int tokens) {
    }

    private final LlmClient llm;

    public AmbiguityResolver(LlmClient llm) {
        this.llm = llm;
    }

    /**
     * @param def      字段定义
     * @param seg      候选窗口（调用方应该挑"规则命中最多"的那个，控制成本）
     * @param ruleHint 规则抽到的原始值，给模型当参考
     */
    public Resolved resolve(DocSchema.FieldDef def, Segment seg, List<String> ruleHint) {
        String original = seg.original();
        String user = buildPrompt(def, original, ruleHint);

        LlmClient.Reply reply;
        try {
            reply = llm.chat(SYSTEM, user, true);
        } catch (Exception e) {
            return new Resolved(false, null, null,
                    "调用失败: " + e.getMessage(), "ERROR",
                    seg.page(), seg.textStartIncl(), seg.textEndIncl(), 0);
        }

        String content = reply.content();
        if (Boolean.getBoolean("llm.debug")) {
            System.err.println("[llm-raw] " + content);
        }
        boolean found = Json.bool(content, "found", false);
        String value = Json.string(content, "value");
        String quote = Json.string(content, "quote");
        String reason = Json.string(content, "reason");

        if (!found || value == null || value.isBlank()) {
            return new Resolved(false, null, quote, reason,
                    "NOT_FOUND", seg.page(), seg.textStartIncl(), seg.textEndIncl(), reply.totalTokens());
        }

        // ★ 校验：quote 必须能在窗口原文里逐字找到
        int idx = (quote == null || quote.isEmpty()) ? -1 : original.indexOf(quote);
        if (idx < 0) {
            return new Resolved(true, value, quote,
                    "引文未在窗口内命中" + (reason == null ? "" : "；" + reason),
                    "UNVERIFIED", seg.page(), seg.textStartIncl(), seg.textEndIncl(), reply.totalTokens());
        }

        int ts = seg.textStartIncl() + idx;
        int te = ts + quote.length() - 1;
        return new Resolved(true, value, quote, reason, "OK", seg.page(), ts, te, reply.totalTokens());
    }

    private static String buildPrompt(DocSchema.FieldDef def, String window, List<String> hint) {
        return """
                你在从合同片段里抽取一个字段。

                【字段定义】
                name: %s
                type: %s
                semantics: %s

                【原文片段】
                %s

                【规则预抽结果（仅供参考，可能是错的）】
                %s

                【要求】
                1. 只输出 JSON，不要任何额外文字
                2. value 必须是归一化后的值：百分比用小数（35%% → 0.35），多个值用英文逗号分隔（如 0.30,0.40,0.30）
                3. quote 必须是上面【原文片段】里逐字出现的一段话，不能改写、不能拼接、不能加省略号
                4. 片段里确实没有该字段时，输出 found=false

                【输出格式】
                {"found":true,"value":"...","quote":"...","reason":"为什么是这个值"}
                """.formatted(def.name(), def.type(), def.semantics(), window,
                hint == null || hint.isEmpty() ? "（无）" : String.join(" / ", hint));
    }
}
