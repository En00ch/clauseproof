package com.enoch.docproof.cli.dev;

import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.retrieve.DocSearcher.PairHits;

import java.nio.file.Path;
import java.util.List;

/**
 * L4 配对检索的命令行入口：同一个主题，在主合同和补充协议里各找一遍。
 * <p>用法：
 * <pre>
 * PairMain &lt;目录&gt; &lt;主合同&gt; &lt;补充协议&gt; &lt;主题词...&gt;
 * </pre>
 * 例：<pre>PairMain ...pair pair-03-main.pdf pair-03-supp.pdf 违约金 付款 工期</pre>
 * <p>输出的是<b>候选</b>：两边各有哪些句子提到该主题。
 * 它们是否矛盾，由 L5 判断，不在这里下结论。
 */
public final class PairMain {

    /** 巡检的默认主题：合同里最常被补充协议改动的那几类 */
    private static final List<String> DEFAULT_TOPICS = List.of("违约金", "付款", "工期", "质保");

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.out.println("用法: PairMain <目录> <主合同> <补充协议> [主题词...]");
            return;
        }
        Path dir = Path.of(args[0]);
        String docA = args[1];
        String docB = args[2];
        List<String> topics = args.length > 3 ? List.of(args).subList(3, args.length) : DEFAULT_TOPICS;

        DocSearcher searcher = DocSearcher.index(dir);
        System.out.printf("索引 %d 份文档%n主合同: %s%n补充  : %s%n", searcher.docs().size(), docA, docB);

        for (String topic : topics) {
            PairHits pair = searcher.searchPair(topic, docA, docB, 2);
            System.out.printf("%n【%s】主 %d 条 / 补充 %d 条%s%n",
                    topic, pair.a().size(), pair.b().size(), flag(pair));
            printSide("主合同", pair.a());
            printSide("补充  ", pair.b());
        }
    }

    private static String flag(PairHits pair) {
        if (pair.bothEmpty()) {
            return "  → 两边都没提，跳过";
        }
        if (pair.oneSided()) {
            return "  → 只有一边提到，需人工/模型判断是新增还是漏检";
        }
        return "  → 两边都有，可送 L5 判是否矛盾";
    }

    private static void printSide(String label, List<Hit> hits) {
        if (hits.isEmpty()) {
            System.out.printf("  %s: （无）%n", label);
            return;
        }
        for (Hit h : hits) {
            String q = h.quote().replace("\n", " ");
            if (q.length() > 100) {
                q = q.substring(0, 100) + "…";
            }
            System.out.printf("  %s: p%-3d [%4d,%4d] %s%n", label, h.page(), h.startIncl(), h.endIncl(), q);
        }
    }
}
