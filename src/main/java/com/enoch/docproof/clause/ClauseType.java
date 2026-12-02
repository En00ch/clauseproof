package com.enoch.docproof.clause;

import com.enoch.docproof.llm.LlmClient;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 判断一段文字是在"约定规则"还是在"描述情况"。
 * <p>为什么需要它：L5 要比对主合同与补充协议同一主题的表述。
 * 但补充协议里大量是<b>风险披露、背景说明、公告正文</b>——
 * 直接拿去比对会把"我们可能收不回违约金"和"应按 5% 支付违约金"当成矛盾。
 * <p>输出只有两类：
 * <ul>
 *   <li>{@code CLAUSE} 约定：含"应/须/不得/有权/按…执行/以…为准"等规范性表述</li>
 *   <li>{@code NON_CLAUSE} 非约定：事实陈述、风险披露、背景、"鉴于"条款、标题</li>
 * </ul>
 */
public final class ClauseType {

    public enum Type {
        /** 约定：对当事人有约束力的规则 */
        CLAUSE,
        /** 非约定：披露、背景、事实陈述、标题 */
        NON_CLAUSE
    }

    /** 单条判断结果 */
    public record Verdict(Type type, String reason) {
    }

    private static final Pattern LINE = Pattern.compile("^\\s*(\\d+)\\s*[:：]\\s*(CLAUSE|NON_CLAUSE)\\b(.*)$");

    private static final String PROMPT = """
            你在审合同。下面有若干段从合同/补充协议里摘出来的文字，编号从 1 开始。

            请判断每一段属于哪一类：

            CLAUSE     —— 在"约定规则"。对当事人有约束力，能直接产生权利义务。
                          典型标志：应、应当、须、必须、不得、不得低于、有权、无权、
                          按…执行、以…为准、如…则…、X%支付、由…承担、计算公式。
            NON_CLAUSE —— 不在约定规则。包括：
                          ① 风险披露（存在…风险/不确定性/可能/预计/影响）
                          ② 事实陈述（已支付/已发送/未能交付/合同期限届满）
                          ③ 背景说明（鉴于/为明确…/因…不明确）
                          ④ 小标题、目录、表格罗列、经营范围

            注意：引用性质的"双方约定 X"算 CLAUSE；转述"原合同约定了 X"算 NON_CLAUSE。

            特别提醒：不能只凭"以…为准""按…计算"这类措辞就判 CLAUSE。
            若整句在讲"这次签约/这次变更会带来什么影响"（业绩、利润、现金流、竞争力、
            风险敞口），即使里面有确定口径的表述，也属于 NON_CLAUSE——
            它没有给任何一方设定新的义务。
            例："合同的签订及执行预计将对公司下一年度经营业绩带来积极影响，
            具体金额以会计师事务所出具的年度审计报告为准" → NON_CLAUSE。

            平局规则：若一句话里既有约定表述、又有风险/事实描述（例如"违约金按 5% 计，
            但存在无法收回的风险"），判 CLAUSE。理由：漏掉一条约定比多比对一条更危险。

            严格按下面的格式输出，每段一行，不要多余内容：
            编号:CLAUSE 或 编号:NON_CLAUSE

            【待判断】
            __SEGMENTS__
            """;

    private final LlmClient llm;

    public ClauseType(LlmClient llm) {
        this.llm = llm;
    }

    /**
     * 批量判断。一次调用处理多段（默认 10 段），比逐段调用省 10 倍 token。
     */
    public List<Verdict> classify(List<String> segments) {
        List<Verdict> out = new ArrayList<>();
        for (int from = 0; from < segments.size(); from += BATCH) {
            int to = Math.min(segments.size(), from + BATCH);
            out.addAll(classifyBatch(segments.subList(from, to)));
        }
        return out;
    }

    private static final int BATCH = 10;

    /** 调用失败时的兜底：全部记为 NON_CLAUSE，reason 标"未返回"，评测时会被算成错误 */
    private static List<Verdict> fallback(int size) {
        List<Verdict> out = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            out.add(new Verdict(Type.NON_CLAUSE, "未返回"));
        }
        return out;
    }

    private List<Verdict> classifyBatch(List<String> batch) {
        StringBuilder segs = new StringBuilder();
        for (int i = 0; i < batch.size(); i++) {
            segs.append(i + 1).append(". ").append(batch.get(i).replace("\n", " ")).append('\n');
        }
        String prompt = PROMPT.replace("__SEGMENTS__", segs.toString());

        String raw;
        try {
            raw = llm.chat("你是严谨的合同审阅助手，只输出要求格式的判断结果。", prompt, false).content();
        } catch (Exception e) {
            return fallback(batch.size());
        }
        List<Verdict> out = fallback(batch.size());
        Matcher m = LINE.matcher("");
        for (String line : raw.split("\n")) {
            m.reset(line);
            if (!m.matches()) {
                continue;
            }
            int idx;
            try {
                idx = Integer.parseInt(m.group(1));
            } catch (NumberFormatException e) {
                continue;
            }
            if (idx < 1 || idx > batch.size()) {
                continue;
            }
            Type type = "CLAUSE".equals(m.group(2)) ? Type.CLAUSE : Type.NON_CLAUSE;
            out.set(idx - 1, new Verdict(type, m.group(3).trim()));
        }
        return out;
    }
}
