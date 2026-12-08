package com.enoch.docproof.cli.dev;

import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * L4 检索层的命令行入口，用来肉眼验证"检索能不能找到、定位准不准"。
 * <p>用法：
 * <pre>
 * SearchMain &lt;目录&gt; &lt;查询词&gt; [条数=10] [doc=文档名]
 * </pre>
 * 查询词用空格分隔多个词时取"同时包含"。
 */
public final class SearchMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: SearchMain <目录> <查询词> [条数=10] [doc=文档名]");
            return;
        }
        Path dir = Path.of(args[0]);
        String query = args[1];
        int limit = args.length > 2 ? Integer.parseInt(args[2]) : 10;
        String onlyDoc = args.length > 3 ? args[3] : null;

        long t0 = System.nanoTime();
        DocSearcher searcher = DocSearcher.index(dir);
        long buildMs = (System.nanoTime() - t0) / 1_000_000L;

        System.out.printf("索引进度: %d 份文档 / %d ms%n", searcher.docs().size(), buildMs);
        System.out.println("文档: " + String.join(", ", searcher.docs()));

        List<Hit> hits = searcher.search(query, onlyDoc, limit);
        System.out.printf("%n查询【%s】命中 %d 条（最多显示 %d）%n", query, hits.size(), limit);
        printHits(hits);

        // 词频统计的是"已索引的全部文档"，不受上面的文档过滤影响——
        // 不写清楚会让人以为"命中 0 条但词频 81 次"是 bug（我自己就误判过一次）
        System.out.printf("%n词频【%s】= %d 次（全目录统计，不受文档过滤影响）%n",
                query, searcher.count(query));

        verifyOffsets(dir, hits);
    }

    /** 打印命中：doc / 页码 / 偏移 / 分数 / 引文（换行压成空格，过长截断） */
    private static void printHits(List<Hit> hits) {
        int i = 0;
        for (Hit h : hits) {
            i++;
            String q = h.quote().replace("\n", " ");
            if (q.length() > 120) {
                q = q.substring(0, 120) + "…";
            }
            System.out.printf("%2d. %-22s p%-3d [%4d,%4d] score=%-3d %s%n",
                    i, h.doc(), h.page(), h.startIncl(), h.endIncl(), h.score(), q);
        }
    }

    /**
     * 偏移自检：每条命中的 {@code quote} 必须等于"重新解析一遍 PDF 后的原文切片"。
     * <p>为什么要独立重解析：索引里的文本是构建时留下的，如果换算公式有 off-by-one，
     * 两边会一起错、自己跟自己对得上。重解析一次等于换一条独立路径取值，
     * 才能发现"引用指向的位置并不是它声称的那一段"。
     * <p>三类失败：页号越界、区间越界、切片与 quote 不相等。
     */
    private static void verifyOffsets(Path dir, List<Hit> hits) {
        Map<String, List<String>> pageTextCache = new HashMap<>();
        int bad = 0;

        for (Hit h : hits) {
            // 同一份文档只解析一次（一条查询常命中同几份文档的多个位置）
            List<String> pages = pageTextCache.computeIfAbsent(h.doc(), name -> loadPageTexts(dir, name));

            if (h.page() < 1 || h.page() > pages.size()) {
                System.out.printf("  [偏移异常] %s p%d 页号越界%n", h.doc(), h.page());
                bad++;
                continue;
            }

            String page = pages.get(h.page() - 1);
            if (h.startIncl() < 0 || h.endIncl() >= page.length() || h.startIncl() > h.endIncl()) {
                System.out.printf("  [偏移异常] %s p%d [%d,%d] 超出页面长度 %d%n",
                        h.doc(), h.page(), h.startIncl(), h.endIncl(), page.length());
                bad++;
                continue;
            }

            String slice = page.substring(h.startIncl(), h.endIncl() + 1);
            if (!slice.equals(h.quote())) {
                System.out.printf("  [偏移不一致] %s p%d [%d,%d]%n", h.doc(), h.page(), h.startIncl(), h.endIncl());
                bad++;
            }
        }

        System.out.printf("偏移自检: %d / %d 通过%s%n", hits.size() - bad, hits.size(), bad == 0 ? " ✓" : " ✗");
    }

    /** 重新解析一份 PDF，只取每页原文（用于自检，故意不复用索引里的 NormalizedText） */
    private static List<String> loadPageTexts(Path dir, String name) {
        try {
            ParseResult parsed = PdfParser.parse(dir.resolve(name));
            return parsed.pages().stream().map(PageText::text).toList();
        } catch (Exception e) {
            return List.of();
        }
    }
}
