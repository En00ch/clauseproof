package com.enoch.docproof.investigate;

import com.enoch.docproof.llm.Json;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;

import java.util.ArrayList;
import java.util.List;

/**
 * L5 调查循环：在一处变更被确认之后，判断<b>主合同里还有哪些条款依赖它、但没跟着改</b>。
 *
 * <p><b>为什么需要 agent</b>：单次判定只能看到"被改的那一条"。
 * 残留风险（改了 A，依赖 A 的 B 是否失效）必须先知道"B 在哪"——
 * 而 B 在哪取决于 A 改成了什么。这是<b>有依赖的多步</b>，不是一次性分类。
 *
 * <p><b>受控</b>：
 * <ul>
 *   <li>步数硬上限（默认 5）：超了直接停，不续</li>
 *   <li>每步只允许两种动作：{@code search}（检索）或 {@code done}（给结论）</li>
 *   <li><b>依据链全量记录</b>：每步的 thought / query / observation 都留在 {@link Step} 里，
 *       报告可以整段回放。没有痕迹的自由就是黑盒——而不可测是上一个项目的死因</li>
 * </ul>
 */
public final class InvestigationAgent {

    /** 一步的完整记录 */
    public record Step(int index, String thought, String action, String query, String doc,
                       String observation) {
    }

    /** 调查结果 */
    public record Result(String answer, List<Step> steps, int llmCalls, boolean budgetExhausted) {
    }

    private static final String SYSTEM = "你是严谨的合同审阅助手。只输出一行 JSON，不要解释。";

    private static final String PROMPT = """
            你在审查一份合同和它的补充协议。

            【已确认被修改的主题】__TOPIC__
            __EVIDENCE__

            你的任务：找出<b>主合同里还有哪些条款依赖这些被修改的内容、但补充协议没有提到</b>。

            你只能做两件事之一，每轮输出一行 JSON：

            1) 继续查：
               {"thought":"为什么还要查","action":"search","query":"检索词","doc":"main|supp|both"}
            2) 结束并给结论：
               {"thought":"我查够了","action":"done","answer":"用 1-3 条说明残留风险，每条都要带页码，例如：主合同p3约定租金与分公司销售额挂钩，补充协议只改了租赁主体，未说明租金计算方式是否沿用"}

            规则：
            - 最多 __MAX__ 轮，超过会被强制结束
            - 每轮只查一件事，检索词要具体（如"租金"、"销售额"、"违约"），不要泛泛查"合同"
            - 如果确实找不到残留风险，就尽早 done，answer 写"未发现依赖条款"
            - answer 里提到的页码必须来自上面看到的内容
            """;

    private static final int MAX_OBSERVATION_CHARS = 600;

    private final LlmClient llm;
    private final DocSearcher searcher;
    private final String mainDoc;
    private final String suppDoc;

    public InvestigationAgent(LlmClient llm, DocSearcher searcher, String mainDoc, String suppDoc) {
        this.llm = llm;
        this.searcher = searcher;
        this.mainDoc = mainDoc;
        this.suppDoc = suppDoc;
    }

    /**
     * 跑一次调查。
     *
     * @param topic     已确认变更的主题
     * @param mainHits  主合同侧的原文
     * @param suppHits  补充协议侧的原文
     * @param maxSteps  步数上限
     */
    public Result investigate(String topic, List<Hit> mainHits, List<Hit> suppHits, int maxSteps) {
        List<Step> steps = new ArrayList<>();
        StringBuilder evidence = new StringBuilder();
        evidence.append("\n【主合同的表述】\n");
        for (Hit h : mainHits) {
            evidence.append("- p").append(h.page()).append(" ").append(clip(h.quote())).append('\n');
        }
        evidence.append("【补充协议的表述】\n");
        for (Hit h : suppHits) {
            evidence.append("- p").append(h.page()).append(" ").append(clip(h.quote())).append('\n');
        }

        String prompt = PROMPT
                .replace("__TOPIC__", topic)
                .replace("__EVIDENCE__", evidence.toString())
                .replace("__MAX__", String.valueOf(maxSteps));

        StringBuilder transcript = new StringBuilder();
        int calls = 0;
        for (int i = 0; i < maxSteps; i++) {
            String user = prompt + "\n【此前的调查记录】\n"
                    + (transcript.length() == 0 ? "（无）" : transcript.toString());
            calls++;
            String content;
            try {
                content = llm.chat(SYSTEM, user, true).content();
            } catch (Exception e) {
                steps.add(new Step(i + 1, "调用失败", "error", "", "", e.getMessage()));
                return new Result("调查中断：" + e.getMessage(), steps, calls, false);
            }

            String thought = Json.string(content, "thought");
            String action = Json.string(content, "action");
            if (action == null) {
                steps.add(new Step(i + 1, thought, "parse_error", "", "", clip(content)));
                return new Result("模型输出无法解析：" + clip(content), steps, calls, false);
            }

            if ("done".equalsIgnoreCase(action.trim())) {
                String answer = Json.string(content, "answer");
                steps.add(new Step(i + 1, thought, "done", "", "", ""));
                return new Result(answer == null ? "" : answer, steps, calls, false);
            }

            String query = Json.string(content, "query");
            String doc = Json.string(content, "doc");
            String observation = search(query, doc);
            steps.add(new Step(i + 1, thought, "search", query, doc, observation));
            transcript.append("轮").append(i + 1).append("：查「").append(query)
                    .append("」于 ").append(doc).append(" → ").append(observation).append('\n');
        }

        return new Result("（步数用尽，未给出结论）", steps, calls, true);
    }

    private String search(String query, String doc) {
        if (query == null || query.isBlank()) {
            return "（查询词为空）";
        }
        String scope = doc == null ? "both" : doc.trim().toLowerCase();
        List<Hit> hits;
        if ("main".equals(scope)) {
            hits = searcher.search(query, mainDoc, 3);
        } else if ("supp".equals(scope)) {
            hits = searcher.search(query, suppDoc, 3);
        } else {
            List<Hit> both = new ArrayList<>(searcher.search(query, mainDoc, 2));
            both.addAll(searcher.search(query, suppDoc, 2));
            hits = both;
        }
        if (hits.isEmpty()) {
            return "（无命中）";
        }
        StringBuilder sb = new StringBuilder();
        for (Hit h : hits) {
            sb.append('[').append(h.doc()).append(" p").append(h.page()).append("] ")
                    .append(clip(h.quote())).append(" / ");
        }
        String s = sb.toString();
        return s.length() <= MAX_OBSERVATION_CHARS ? s : s.substring(0, MAX_OBSERVATION_CHARS) + "…";
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace("\n", " ").strip();
        return t.length() <= 120 ? t : t.substring(0, 120) + "…";
    }
}
