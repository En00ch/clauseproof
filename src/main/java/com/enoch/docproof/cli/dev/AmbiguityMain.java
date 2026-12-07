package com.enoch.docproof.cli.dev;

import com.enoch.docproof.ambiguity.AmbiguityLister;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L6 歧义列举的命令行入口。
 * <p>用法：{@code AmbiguityMain <pdf> <关键词> [最多几条=3]}
 * <p>流程：检索含该关键词的句子 → 逐条判歧义 → 打印读法与影响。
 * <p>只跑"条款性"句子：风险披露、背景说明不会被当成歧义（那不是条款，谈不上两种读法）。
 */
public final class AmbiguityMain {

    public static void main(String[] args) throws Exception {
        args = new String[]{"F:\\workspace-dsh\\docproof\\samples-final\\pair\\pair-03-supp.pdf","另行协商", "2"};
        if (args.length < 2) {
            System.out.println("用法: AmbiguityMain <pdf> <关键词> [最多几条=3]");
            return;
        }
        Path pdf = Path.of(args[0]);
        if (!Files.isRegularFile(pdf)) {
            System.out.println("找不到文件: " + pdf);
            return;
        }
        String keyword = args[1];
        int limit = args.length > 2 ? Integer.parseInt(args[2]) : 3;

        String name = pdf.getFileName().toString();
        DocSearcher searcher = DocSearcher.index(pdf.getParent(), List.of(name));
        List<Hit> hits = searcher.search(keyword, name, limit);
        if (hits.isEmpty()) {
            System.out.printf("「%s」在 %s 里没有命中%n", keyword, name);
            return;
        }

        LlmClient llm = LlmClient.fromConfig();
        int[] calls = new int[1];
        AmbiguityLister lister = new AmbiguityLister(llm, calls);

        System.out.printf("%s · 关键词「%s」命中 %d 条%n", name, keyword, hits.size());
        int ambiguous = 0;
        for (Hit h : hits) {
            String q = h.quote().replace("\n", " ").strip();
            AmbiguityLister.Listing l = lister.list(q);
            if (l.ambiguous()) {
                ambiguous++;
            }
            System.out.printf("%np%d [%d,%d] %s%n", h.page(), h.startIncl(), h.endIncl(),
                    q.length() > 100 ? q.substring(0, 100) + "…" : q);
            if (!l.ambiguous()) {
                System.out.printf("  → 无歧义：%s%n", l.reason());
                continue;
            }
            System.out.printf("  → 有歧义：%s%n", l.reason());
            int i = 0;
            for (AmbiguityLister.Reading r : l.readings()) {
                i++;
                System.out.printf("    读法%d: %s%n", i, r.reading());
                System.out.printf("      影响: %s%n", r.impact());
            }
        }
        System.out.printf("%n汇总：%d 条命中中 %d 条判为有歧义（调用 %d 次）%n",
                hits.size(), ambiguous, calls[0]);
    }
}
