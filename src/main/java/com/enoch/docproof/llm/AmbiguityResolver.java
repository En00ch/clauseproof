package com.enoch.docproof.llm;

import com.enoch.docproof.parse.Segment;
import com.enoch.docproof.schema.DocSchema;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 歧义判定：<b>让模型在若干候选窗口里判断字段值</b>。
 * <p>
 * 这是本项目里第一个真正调用模型的地方，但它不是 agent：
 * 输入几个候选片段 + 字段定义，输出一个值，无状态、单轮、可重试。
 * <p>
 * 三条硬约束：
 * <ol>
 *   <li>{@code quote} 必须能在某个候选窗口里<b>逐字</b>找到，否则 {@code UNVERIFIED}</li>
 *   <li>percentage 值域校验：{@code <=0} 或 {@code >2} 视为无效（实测模型会返回 0）</li>
 *   <li>不修正模型的原话——校验不过就是不过，不去"猜它想说什么"</li>
 * </ol>
 */
public final class AmbiguityResolver {

    private static final String SYSTEM = """
            你是一个严谨的合同条款抽取器。
            你只输出 JSON，不输出解释性文字。
            你给出的 quote 必须是从候选片段中逐字复制的一段话，不能改写、不能加省略号。
            """;

    /** 最多给模型看几个候选窗口 */
        /**
     * 最多给模型看几个候选窗口。
     * <p>实测 3 → 5 无差异（三轮众数都是 42/43），耗时 298 → 312 秒/轮，
     * 说明正确窗口本来就在前 3 里，多给只烧 token。故回到 3。
     */
    public static final int MAX_WINDOWS = 3;

    /** 判定结果 */
    public record Resolved(boolean found, String value, String quote, String reason,
                           String status, int page, int startIncl, int endIncl, int tokens) {
    }

    private final LlmClient llm;

    public AmbiguityResolver(LlmClient llm) {
        this.llm = llm;
    }

    public Resolved resolve(String docId, DocSchema.FieldDef def, List<Segment> segs, List<String> hint) {
        Resolved r = resolveInner(docId, def, segs, hint);
        System.err.printf("[llm] %s|%s|%s%n", docId, def.name(), r.status());
        return r;
    }

    private Resolved resolveInner(String docId, DocSchema.FieldDef def, List<Segment> segs,
                                  List<String> hint) {
        if (segs.isEmpty()) {
            return new Resolved(false, null, null, "没有候选窗口", "NOT_FOUND", 0, 0, 0, 0);
        }
        String user = buildPrompt(def, segs, hint);

        LlmClient.Reply reply;
        try {
            reply = llm.chat(SYSTEM, user, true);
        } catch (Exception first) {
            // 输出被截断时，减少候选窗口重试一次——输出变短，多半能过。
            // 这不是"猜"，是同一个问题换更小的输入再问一遍。
            reply = null;
            if (segs.size() > 1) {
                String retryUser = buildPrompt(def, segs.subList(0, 1), hint);
                try {
                    reply = llm.chat(SYSTEM, retryUser, true);
                } catch (Exception ignored) {
                    // 仍然失败，走下面的 ERROR 分支
                }
            }
            if (reply == null) {
                return new Resolved(false, null, null,
                        "调用失败: " + first.getMessage(), "ERROR", segs.get(0).page(), 0, 0, 0);
            }
        }
        if (reply == null) {
            return new Resolved(false, null, null, "调用失败", "ERROR", segs.get(0).page(), 0, 0, 0);
        }

        String content = reply.content();
        dump(docId, def, user, hint, content, reply.totalTokens());

        boolean found = Json.bool(content, "found", false);
        String value = Json.string(content, "value");
        String quote = Json.string(content, "quote");
        String reason = Json.string(content, "reason");

        if (!found || value == null || value.isBlank()) {
            return new Resolved(false, null, quote, reason, "NOT_FOUND",
                    segs.get(0).page(), 0, 0, reply.totalTokens());
        }

        // 值域校验：百分比不可能 <=0，也不该 >2（200%）
        String invalid = firstInvalid(def.type(), value);
        if (invalid != null) {
            return new Resolved(true, value, quote,
                    "值域异常（" + invalid + "）" + (reason == null ? "" : "；" + reason),
                    "UNVERIFIED", segs.get(0).page(), 0, 0, reply.totalTokens());
        }

        // 引文定位：模型给的 quote 必须落在某个候选窗口里
        Segment host = null;
        int idx = -1;
        if (quote != null && !quote.isEmpty()) {
            for (Segment s : segs) {
                int i = s.original().indexOf(quote);
                if (i >= 0) {
                    host = s;
                    idx = i;
                    break;
                }
            }
        }
        if (host == null) {
            return new Resolved(true, value, quote,
                    "引文未在任何候选窗口里逐字命中" + (reason == null ? "" : "；" + reason),
                    "UNVERIFIED", segs.get(0).page(), 0, 0, reply.totalTokens());
        }
        int ts = host.textStartIncl() + idx;
        int te = ts + quote.length() - 1;
        return new Resolved(true, value, quote, reason, "OK", host.page(), ts, te, reply.totalTokens());
    }

    private static String firstInvalid(String type, String value) {
        String t = type == null ? "" : type.toLowerCase();
        if (!t.contains("percent")) {
            return null;
        }
        for (String part : value.replace("，", ",").split(",")) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            try {
                BigDecimal v = new BigDecimal(p);
                if (v.compareTo(BigDecimal.ZERO) <= 0 || v.compareTo(new BigDecimal("2")) > 0) {
                    return p;
                }
            } catch (NumberFormatException e) {
                return p;
            }
        }
        return null;
    }

    /** 把若干候选窗口按 [W1][W2] 编号拼进 prompt */
    private static String buildPrompt(DocSchema.FieldDef def, List<Segment> segs, List<String> hint) {
        StringBuilder wins = new StringBuilder();
        int n = Math.min(segs.size(), MAX_WINDOWS);
        for (int i = 0; i < n; i++) {
            wins.append("[W").append(i + 1).append("]\n")
                    .append(segs.get(i).original().strip()).append("\n\n");
        }

        String template = """
                你在从合同片段里抽取一个字段。

                【字段定义】
                name: __NAME__
                type: __TYPE__
                semantics: __SEMANTICS__

                【候选片段】（可能有多段，来自同一份合同的不同位置）
                __WINDOWS__

                【规则预抽结果（仅供参考，可能是错的）】
                __HINT__

                【要求】
                1. 只输出 JSON，不要任何额外文字
                2. value 必须是归一化后的值：百分比用小数（35% → 0.35），多个值用英文逗号分隔（如 0.30,0.40,0.30）
                3. quote 必须逐字来自上面某个候选片段，不能改写、不能拼接、不能加省略号
                4. 候选片段里确实没有该字段时，输出 found=false
                5. reason 不超过 40 字

                【输出格式】
                {"found":true,"value":"...","quote":"...","reason":"为什么是这个值"}
                """;
        return template
                .replace("__NAME__", def.name() == null ? "" : def.name())
                .replace("__TYPE__", def.type() == null ? "" : def.type())
                .replace("__SEMANTICS__", def.semantics() == null ? "" : def.semantics())
                .replace("__WINDOWS__", wins.toString())
                .replace("__HINT__", hint == null || hint.isEmpty() ? "（无）" : String.join(" / ", hint));
    }

    /** 调试：-Dllm.dump=<path> 时把 prompt 和原始返回写文件 */
    private static void dump(String docId, DocSchema.FieldDef def, String prompt,
                             List<String> hint, String raw, int tokens) {
        String path = System.getProperty("llm.dump");
        if (path == null || path.isBlank()) {
            return;
        }
        String block = """

                ============================================================
                doc      : %s
                field    : %s  (%s)
                tokens   : %d
                ruleHint : %s

                ---------- prompt (user) ----------
                %s

                ---------- model raw ----------
                %s

                """.formatted(docId, def.name(), def.type(), tokens,
                hint == null || hint.isEmpty() ? "(无)" : String.join(" / ", hint),
                prompt, raw);
        try {
            java.nio.file.Files.writeString(
                    java.nio.file.Path.of(path), block,
                    java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception e) {
            System.err.println("[dump-fail] " + e.getMessage());
        }
    }
}
