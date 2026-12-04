package com.enoch.docproof.ambiguity;

import com.enoch.docproof.llm.Json;
import com.enoch.docproof.llm.LlmClient;

import java.util.ArrayList;
import java.util.List;

/**
 * L6 歧义列举：一条条款如果有两种以上读法，<b>列出每种读法 + 各自的影响</b>。
 *
 * <p><b>为什么不能只列读法</b>：章程里写死了——"只列解释不给影响，等于说'我也不知道'"。
 * 每条读法必须回答：按这种读法，谁承担什么后果？什么情况下会争起来？
 *
 * <p><b>为什么限制 ≤3 种</b>：真实条款的歧义通常来自两三个可争夺的落点
 *（范围、口径、主体）。列多了就不是歧义，是把条款重写一遍。
 *
 * <p><b>为什么不做"修改建议"</b>：这个产品的边界是"指出问题"，不是"替人改合同"。
 * 建议改法属于律师工作，越界了。
 */
public final class AmbiguityLister {

    /** 一种读法 + 它的影响 */
    public record Reading(String reading, String impact) {
    }

    /**
     * @param ambiguous 是否真有歧义（false 时 readings 为空）
     * @param reason    判定理由 / 为什么没有歧义
     */
    public record Listing(boolean ambiguous, List<Reading> readings, String reason) {
    }

    private static final String PROMPT = """
            你在审合同。下面是一条条款原文：

            【条款】
            __QUOTE__

            请判断：这条条款是否存在**两种以上都说得通的读法**？

            有歧义 → 列出最多 3 种读法，**每种都要写影响**：
              - reading：这种读法具体怎么理解
              - impact：按这种读法，谁承担什么后果？什么情况下会争起来？

            无歧义 → ambiguous=false，说明为什么不存在争议空间。

            什么算歧义（真实例子）：
            - 量化口径："支付至合同结算价的100.0%" —— 累计付到100%？还是本期付100%？
            - 范围边界："检测设备必须自有，不得租赁" —— 包含已纳入租赁标的的设备吗？
            - 弹性表述："原则上由公司提供" —— 什么情况可以不提供？谁判定？
            - 指向不明："由双方另行协商确定" —— 协商不成怎么办？

            什么不算歧义：
            - 只是写得啰嗦，但意思唯一
            - 需要补充常识才能理解的表述

            只输出一行 JSON：
            {"ambiguous":true,"reason":"为什么有歧义","readings":[{"reading":"读法1","impact":"影响1"},{"reading":"读法2","impact":"影响2"}]}
            """;

    private final LlmClient llm;
    private final int[] calls;

    public AmbiguityLister(LlmClient llm, int[] calls) {
        this.llm = llm;
        this.calls = calls;
    }

    public Listing list(String quote) {
        if (quote == null || quote.isBlank()) {
            return new Listing(false, List.of(), "空条款");
        }
        String prompt = PROMPT.replace("__QUOTE__", quote.replace("\n", " ").strip());
        if (calls != null) {
            calls[0]++;
        }
        try {
            String content = llm.chat("你是严谨的合同审阅助手，只输出 JSON。", prompt, true).content();
            boolean ambiguous = Json.bool(content, "ambiguous", false);
            String reason = Json.string(content, "reason");
            List<Reading> readings = ambiguous ? parseReadings(content) : List.of();
            if (ambiguous && readings.isEmpty()) {
                // 说"有歧义"却列不出读法 → 视为没有结论，不能当成有效输出
                return new Listing(false, List.of(), "模型称有歧义但未给出读法，已作废");
            }
            return new Listing(ambiguous, readings, reason);
        } catch (Exception e) {
            return new Listing(false, List.of(), "调用失败：" + e.getMessage());
        }
    }

    /**
     * 从 JSON 里抠出 readings 数组。
     * <p>手写解析：我们的 Json 工具只支持单值字段，数组要自己扫。
     * 结构固定（reading/impact 两个字符串字段），扫起来比引入 JSON 库划算。
     */
    private static List<Reading> parseReadings(String json) {
        List<Reading> out = new ArrayList<>();
        int arr = json.indexOf("\"readings\"");
        if (arr < 0) {
            return out;
        }
        int from = arr;
        while (true) {
            int r = json.indexOf("\"reading\"", from);
            if (r < 0) {
                break;
            }
            String reading = valueAfter(json, r);
            int i = json.indexOf("\"impact\"", r);
            String impact = i < 0 ? "" : valueAfter(json, i);
            if (reading != null && !reading.isBlank()) {
                out.add(new Reading(reading.strip(), impact == null ? "" : impact.strip()));
            }
            from = r + 10;
            if (out.size() >= 3) {
                break;
            }
        }
        return out;
    }

    /** 取 `"key"...: "value"` 里的 value */
    private static String valueAfter(String json, int keyPos) {
        int i = json.indexOf(':', keyPos);
        if (i < 0) {
            return null;
        }
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= json.length() || json.charAt(i) != '"') {
            return null;
        }
        i++;
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '"') {
                break;
            }
            if (c == '\\' && i < json.length()) {
                char e = json.charAt(i++);
                sb.append(e == 'n' ? ' ' : e);
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
