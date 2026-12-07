package com.enoch.docproof.investigate;

import com.enoch.docproof.llm.Json;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.missing.ClaimCheck;

import java.util.ArrayList;
import java.util.List;

/**
 * L5 v2：判断补充协议相对主合同、在某个主题上的关系。
 * <p>四种结论：
 * <ul>
 *   <li>{@code NEW}        主合同没写，补充协议新增（合法，但要查是否与既有条款冲突）</li>
 *   <li>{@code MODIFIED}   补充协议明确"修订/调整/改为"（合法，但要查改得彻不彻底）</li>
 *   <li>{@code CONFLICT}   两边说法不同，且补充协议<b>没说</b>要改（缺陷）</li>
 *   <li>{@code IRRELEVANT} 命中的句子其实不是在约定同一件事（多数误召回走这里）</li>
 * </ul>
 * <p><b>MODIFIED 与 CONFLICT 的区别不在内容，在"有没有说要改"</b>——
 * 这是整个判断的关键：补充协议本来就是用来改条款的，改了不算问题。
 */
public final class ChangeJudge {

    public enum Verdict {
        NEW, MODIFIED, CONFLICT, IRRELEVANT
    }

    /**
     * 判断结果。
     *
     * @param verdict 结论
     * @param reason  一句话理由
     * @param mainIdx 主合同侧最关键条目的下标（-1 表示无）
     * @param suppIdx 补充协议侧最关键条目的下标（-1 表示无）
     * @param risk    仅 MODIFIED 时填：主合同里依赖被改内容、但补充协议没提的条款
     * @param caveat  结论的限定说明（如 NEW 的"未检出 ≠ 没有"），空串表示无
     */
    public record Judgement(Verdict verdict, String reason, int mainIdx, int suppIdx,
                            String risk, String caveat) {
    }

    /** 判 NEW 时的固定限定语：检索没找到，不代表原文没有 */
    private static final String NEW_CAVEAT =
            "未在主合同原文中检出该主题的约定——这不等于主合同没有约定："
                    + "可能用词不同（如“交货”与“交付”）、或该条款落在表格/扫描区未被检出，需人工复核。";

    private static final String PROMPT = """
            你在审一份合同和它的补充协议。主题是【__TOPIC__】。

            【主合同的表述】
            __MAIN__

            【补充协议的表述】
            __SUPP__

            请判断：补充协议在这个主题上，相对主合同是什么关系？

            NEW        主合同没有相关约定，补充协议新增了规则
            MODIFIED   补充协议<b>明确</b>表示修订/调整/更改/重新约定（有"修订""调整""改为""不再执行"等字样）
            CONFLICT   两份说法不一致，且补充协议<b>没有</b>声修订（等于"悄悄改了"或"自相矛盾"）
            IRRELEVANT 这些句子其实不是在约定同一件事（例如只是风险描述、背景说明、或主题不同）

            判断要点：
            1. 先看补充协议有没有说"修订/变更"。说了 → MODIFIED；没说但内容不同 → CONFLICT。
            2. 如果主合同根本没提这个主题 → NEW。
            3. 只是一方在描述情况、风险、进展，没有规则内容 → IRRELEVANT。
            4. risk 字段：若判 MODIFIED，指出主合同里还有哪条依赖被改内容、但补充协议没提（没有就写空串）。

            只输出 JSON，不要多余文字：
            {"verdict":"NEW|MODIFIED|CONFLICT|IRRELEVANT","reason":"一句话理由","mainIdx":0,"suppIdx":0,"risk":""}
            mainIdx / suppIdx 是上面列表里最关键的条目编号（从 0 开始，没有就填 -1）。
            """;

    private final LlmClient llm;

    public ChangeJudge(LlmClient llm) {
        this.llm = llm;
    }

    public Judgement judge(String topic, List<Hit> main, List<Hit> supp) {
        if (main.isEmpty() && supp.isEmpty()) {
            return new Judgement(Verdict.IRRELEVANT, "两侧都没有命中", -1, -1, "", "");
        }
        String prompt = PROMPT
                .replace("__TOPIC__", topic)
                .replace("__MAIN__", render(main))
                .replace("__SUPP__", render(supp));

        try {
            String content = llm.chat("你是严谨的合同审阅助手，只输出 JSON。", prompt, true).content();
            Verdict v = parseVerdict(Json.string(content, "verdict"));
            // 只有"主合同侧确实没检出内容"时才附限定语；
            // 主合同引到了原文却判 NEW（比如补充协议新增的是更窄的一件事），
            // 再加"未检出"就是自相矛盾。
            String reason = Json.string(content, "reason");
            String risk = Json.string(content, "risk");

            // 理由/风险里的量词必须能在两侧原文里找到，否则给结论加一条不可信提示
            StringBuilder evidence = new StringBuilder();
            main.forEach(h -> evidence.append(h.quote()).append('\n'));
            supp.forEach(h -> evidence.append(h.quote()).append('\n'));
            List<String> badMain = ClaimCheck.unverified(reason, evidence.toString());
            List<String> badRisk = ClaimCheck.unverified(risk, evidence.toString());
            List<String> bad = new ArrayList<>(badMain);
            bad.addAll(badRisk);

            String caveat = (v == Verdict.NEW && main.isEmpty()) ? NEW_CAVEAT : "";
            if (!bad.isEmpty()) {
                String extra = "模型理由中的数字 " + String.join("/", bad)
                        + " 未在两侧原文中出现，结论仅供参考";
                caveat = caveat.isEmpty() ? extra : caveat + " " + extra;
            }
            return new Judgement(v,
                    reason,
                    Json.integer(content, "mainIdx", -1),
                    Json.integer(content, "suppIdx", -1),
                    risk,
                    caveat);
        } catch (Exception e) {
            return new Judgement(Verdict.IRRELEVANT, "调用失败: " + e.getMessage(), -1, -1, "", "");
        }
    }

    private static Verdict parseVerdict(String s) {
        if (s == null) {
            return Verdict.IRRELEVANT;
        }
        return switch (s.trim().toUpperCase()) {
            case "NEW" -> Verdict.NEW;
            case "MODIFIED" -> Verdict.MODIFIED;
            case "CONFLICT" -> Verdict.CONFLICT;
            default -> Verdict.IRRELEVANT;
        };
    }

    /** 把命中列表渲染成带编号的清单，编号用于模型回填 mainIdx/suppIdx */
    private static String render(List<Hit> hits) {
        if (hits.isEmpty()) {
            return "（无）";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            Hit h = hits.get(i);
            sb.append(i).append(". (p").append(h.page()).append(") ")
                    .append(h.quote().replace("\n", " ")).append('\n');
        }
        return sb.toString();
    }
}
