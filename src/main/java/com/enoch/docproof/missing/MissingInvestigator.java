package com.enoch.docproof.missing;

import com.enoch.docproof.llm.Json;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.missing.ClaimCheck;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.enoch.docproof.trace.Trace;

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
 * <p><b>为什么要多轮投票</b>：实测 gov-01 的"违约金"项，两次运行分别判成
 * "疑似缺失"和"已约定"。单次结论不能写进报告，所以这一档默认跑 3 轮取多数。
 * <p><b>调用失败不计票</b>：失败是对"能不能判断"的否定，不是对"是否充分"的否定。
 * 若把失败当"不充分"，一次网络抖动就会凭空造出一条"疑似缺失"。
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
     * @param reason   胜出那一轮的模型理由；MISSING 时为"关键词 0 命中"
     * @param votes    有效票分布，如 "3/3"；MISSING 时为空串
     */
    public record Finding(String item, String label, Status status,
                          List<Hit> evidence, String reason, String votes) {

        /** 票数不一致 → 结论不稳定，报告里要标出来 */
        public boolean stable() {
            if (votes == null || votes.isBlank()) {
                return true;
            }
            String[] p = votes.split("/");
            return p.length == 2 && p[0].equals(p[1]);
        }
    }

    /**
     * 每项最多送几句话给模型。
     * <p>从 6 提到 10：实测 gov-02 的付款条款被"二、付款 / 1、付款单位"这类
     * 标题句挤掉，模型只看到标题就判"没有实质内容"——是选样不足，不是判断错。
     * 代价是每次调用多几百 token，比漏判划算。
     */
    private static final int MAX_EVIDENCE = 10;

    private static final String PROMPT = """
            你在审合同。下面是合同里所有提到【__LABEL__】的句子。

            请判断：这些文字是否<b>真正约定了</b>该事项？

            SUFFICIENT    —— 有实质内容。说清了标准/主体/程序/后果中的至少一项，
                             执行时能据此判断"做到没做到"。
            INSUFFICIENT  —— 只是顺带提到，没有实质约定。例如只有标题、空白勾选项，
                             或只说"依据国家有关规定"这类空泛指引。

            不同事项的"实质内容"看这几样，命中任意一项就算 SUFFICIENT：
            - 付款条件：付款节点、比例、期限、支付方式（不要求它同时写验收标准）
            - 质保：质保期限、质保范围、责任承担方式
            - 违约金：触发情形、计算标准（比例或金额）、支付主体
            - 验收：验收主体、验收标准或依据、程序、不合格处理
            - 争议解决：解决方式、仲裁机构、管辖法院

            只输出 JSON：
            {"verdict":"SUFFICIENT|INSUFFICIENT","reason":"一句话理由"}
            """;

    private final LlmClient llm;
    private final int runs;
    private final int[] calls;

    public MissingInvestigator(LlmClient llm, int[] calls) {
        this(llm, calls, 3);
    }

    public MissingInvestigator(LlmClient llm, int[] calls, int runs) {
        this.llm = llm;
        this.calls = calls;
        this.runs = Math.max(1, runs);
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
            // 观察项不在这里判：查不到不构成"缺失"，只在报告末尾作为"可补充项"提示。
            // 这是控制 schema 膨胀的闸门——吸收信息但不制造噪声。
            if (!item.core()) {
                continue;
            }
            List<Hit> hits = collect(searcher, docName, item.keywords());
            if (hits.isEmpty()) {
                out.add(new Finding(item.item(), item.label(), Status.MISSING,
                        List.of(), "关键词 0 命中", ""));
                continue;
            }
            Trace.stage("missing:" + item.item());
            out.add(vote(item, hits));
        }
        return out;
    }

    /** 多轮判定取多数；失败轮不计票 */
    private Finding vote(DocSchema.ChecklistItem item, List<Hit> hits) {
        List<Vote> votes = new ArrayList<>();
        for (int i = 0; i < runs; i++) {
            votes.add(judgeOnce(item.label(), hits));
        }
        List<Vote> valid = votes.stream().filter(v -> v.sufficient().isPresent()).toList();
        if (valid.isEmpty()) {
            return new Finding(item.item(), item.label(), Status.SUSPECT, hits,
                    "模型调用失败，未能判断（" + votes.get(0).reason() + "）", "0/0");
        }
        long yes = valid.stream().filter(v -> v.sufficient().orElse(false)).count();
        long no = valid.size() - yes;
        boolean sufficient = yes > no;
        Vote winning = valid.stream()
                .filter(v -> v.sufficient().orElse(false) == sufficient)
                .findFirst().orElse(valid.get(0));
        long agree = Math.max(yes, no);
        return new Finding(item.item(), item.label(),
                sufficient ? Status.PRESENT : Status.SUSPECT,
                hits, winning.reason(), agree + "/" + valid.size());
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

    /** 一轮的结果；{@code sufficient} 为空表示这一轮调用失败 */
    private record Vote(Optional<Boolean> sufficient, String reason) {
    }

    private Vote judgeOnce(String label, List<Hit> hits) {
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
            String reason = Json.string(content, "reason");
            // 理由里提到的量词必须在给它的原文里出现过，否则这一轮不可信、不计票。
            // 实测出现过模型编造"0.05%"的情况——报告若照抄理由，用户会看到一个查不到的数。
            List<String> bad = ClaimCheck.unverified(reason, sb.toString());
            if (!bad.isEmpty()) {
                return new Vote(Optional.empty(),
                        "理由含原文未出现的数字 " + String.join("/", bad) + "，已作废");
            }
            boolean ok = "SUFFICIENT".equalsIgnoreCase(verdict == null ? "" : verdict.trim());
            return new Vote(Optional.of(ok), reason);
        } catch (Exception e) {
            return new Vote(Optional.empty(), e.getMessage());
        }
    }
}
