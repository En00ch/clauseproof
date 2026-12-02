package com.enoch.docproof.missing;

import com.enoch.docproof.llm.Json;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.schema.DocSchema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L3 缺失检测：分三档，而不是"关键词 0 命中就算缺失"。
 *
 * <table border="1">
 *   <tr><th>状态</th><th>判据</th><th>证据强度</th></tr>
 *   <tr><td>{@code MISSING}</td><td>关键词全文 0 命中</td><td>强（一个字都没有）</td></tr>
 *   <tr><td>{@code SUSPECT}</td><td>命中了，但模型判断"没真正约定"</td><td>中（有相关表述但不充分）</td></tr>
 *   <tr><td>{@code PRESENT}</td><td>命中且模型认为成立</td><td>—（不报）</td></tr>
 * </table>
 *
 * <p><b>为什么需要第二档</b>：实测 minimal.pdf 里
 * 「验收通过后支付 40%」能命中"验收"，但它只是<b>付款条件</b>，
 * 没有约定验收标准、验收主体、不合格处理。按"命中即通过"会漏报，
 * 而<b>假阴性比假阳性危险</b>——它不报错，只让你以为查过了。
 *
 * <p>为什么让模型判而不是加"实质要素词"规则：规则能做的是"含不含某个词"，
 * 而这里要判断的是"这句话有没有真的把规则说清楚"，那是语义判断。
 */
public final class MissingInvestigator {

    public enum Status {
        /** 关键词 0 命中 */
        MISSING,
        /** 命中但表述不充分 */
        SUSPECT,
        /** 命中且成立 */
        PRESENT
    }

    /**
     * 一条检查结论。
     *
     * @param evidence 支撑判断的原文句子（MISSING 时为空）
     * @param reason   模型给的理由；MISSING 时为"关键词 0 命中"
     */
    public record Finding(String item, String label, Status status,
                          List<Hit> evidence, String reason) {
    }

    /** 每项最多送几句话给模型——太多会稀释判断，也太贵 */
    private static final int MAX_EVIDENCE = 6;

    private static final String PROMPT = """
            你在审合同。下面是合同里所有提到【__LABEL__】的句子。

            请判断：这些文字是否<b>真正约定了</b>该事项？

            SUFFICIENT    —— 有实质内容。说清了标准/主体/程序/后果中的至少一项，
                             执行时能据此判断"做到没做到"。
            INSUFFICIENT  —— 只是顺带提到，没有实质约定。例如：
                             只在付款条件里写"验收通过后支付 40%"，却没写验收标准、
                             验收主体、不合格怎么处理；或只有标题、表格空项。

            只输出 JSON：
            {"verdict":"SUFFICIENT|INSUFFICIENT","reason":"一句话理由"}
            """;

    private final LlmClient llm;
    private final int[] calls;

    public MissingInvestigator(LlmClient llm, int[] calls) {
        this.llm = llm;
        this.calls = calls;
    }

    /**
     * 对一份文档跑完整清单。
     *
     * @param searcher 只含该文档的检索器（调用方用 {@code DocSearcher.index(dir, List.of(name))} 建）
     * @param docName  文档名，用于在检索器里定位
     */
    public List<Finding> check(DocSchema schema, DocSearcher searcher, String docName) {
        List<Finding> out = new ArrayList<>();
        for (DocSchema.ChecklistItem item : schema.missingCheck()) {
            List<Hit> hits = collect(searcher, docName, item.keywords());
            if (hits.isEmpty()) {
                out.add(new Finding(item.item(), item.label(), Status.MISSING,
                        List.of(), "关键词 0 命中"));
                continue;
            }
            Judgement j = judge(item.label(), hits);
            out.add(new Finding(item.item(), item.label(),
                    j.sufficient() ? Status.PRESENT : Status.SUSPECT,
                    hits, j.reason()));
        }
        return out;
    }

    /** 把该清单项的多个关键词命中合并去重（同一句只留一条），按分数降序取前几条 */
    private static List<Hit> collect(DocSearcher searcher, String docName, List<String> keywords) {
        Map<String, Hit> byQuote = new LinkedHashMap<>();
        for (String kw : keywords) {
            if (kw == null || kw.isBlank()) {
                continue;
            }
            for (Hit h : searcher.search(kw, docName, MAX_EVIDENCE)) {
                byQuote.putIfAbsent(h.page() + ":" + h.startIncl(), h);
            }
        }
        List<Hit> all = new ArrayList<>(byQuote.values());
        all.sort((a, b) -> Integer.compare(b.score(), a.score()));
        return all.size() <= MAX_EVIDENCE ? all : all.subList(0, MAX_EVIDENCE);
    }

    private record Judgement(boolean sufficient, String reason) {
    }

    private Judgement judge(String label, List<Hit> hits) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            sb.append(i + 1).append(". (p").append(hits.get(i).page()).append(") ")
                    .append(hits.get(i).quote().replace("\n", " ")).append('\n');
        }
        String prompt = PROMPT.replace("__LABEL__", label) + "\n【句子】\n" + sb;
        if (calls != null) {
            calls[0]++;
        }
        try {
            String content = llm.chat("你是严谨的合同审阅助手，只输出 JSON。", prompt, true).content();
            String verdict = Json.string(content, "verdict");
            boolean ok = "SUFFICIENT".equalsIgnoreCase(verdict == null ? "" : verdict.trim());
            return new Judgement(ok, Json.string(content, "reason"));
        } catch (Exception e) {
            // 调用失败：不能当作"已约定"，但也不该直接报缺失（那是编造证据）
            return new Judgement(false, "模型调用失败，未能判断：" + e.getMessage());
        }
    }
}
