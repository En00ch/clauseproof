package com.enoch.docproof.cli.eval;

import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 按 L5 的真实输入分布取样：每对文档 × 每个主题，取两侧各 2 条命中，导出 CSV 供人工标注。
 * <p>为什么这样取：L5 看到的不是"文档里随机一句"，而是"某主题检索到的句子"。
 * 标注集必须和部署时的分布一致，否则测出来的准确率没有意义。
 * <p>用法：{@code PairSampleDump <pair目录> <输出csv> [每侧条数=2]}
 */
public final class PairSampleDump {

    private static final List<String> TOPICS =
            List.of("违约金", "付款", "工期", "质保", "租赁", "价格", "交付", "保证金", "验收", "结算");

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: PairSampleDump <pair目录> <输出csv> [每侧条数=2]");
            return;
        }
        Path dir = Path.of(args[0]);
        Path out = Path.of(args[1]);
        int perSide = args.length > 2 ? Integer.parseInt(args[2]) : 2;

        DocSearcher searcher = DocSearcher.index(dir);

        List<String> pairs = new ArrayList<>();
        for (String d : searcher.docs()) {
            if (d.contains("-main")) {
                String supp = d.replace("-main", "-supp");
                if (searcher.docs().contains(supp)) {
                    pairs.add(d.substring(0, d.indexOf("-main")));
                }
            }
        }
        pairs.sort(String::compareTo);

        List<String> lines = new ArrayList<>();
        lines.add("doc,page,startIncl,endIncl,quote");
        Set<String> seen = new LinkedHashSet<>();
        int n = 0;

        for (String pair : pairs) {
            String main = pair + "-main.pdf";
            String supp = pair + "-supp.pdf";
            for (String topic : TOPICS) {
                var ph = searcher.searchPair(topic, main, supp, perSide);
                for (Hit h : ph.a()) {
                    n += add(lines, seen, h);
                }
                for (Hit h : ph.b()) {
                    n += add(lines, seen, h);
                }
            }
        }

        Files.write(out, lines, StandardCharsets.UTF_8);
        System.out.printf("配对 %d 对 × 主题 %d 个 → 去重后 %d 句 → %s%n",
                pairs.size(), TOPICS.size(), n, out);
    }

    private static int add(List<String> lines, Set<String> seen, Hit h) {
        String key = h.doc() + "|" + h.startIncl() + "|" + h.endIncl();
        if (!seen.add(key)) {
            return 0;
        }
        String q = h.quote().replace("\n", " ").replace("\"", "\"\"");
        lines.add(String.format("%s,%d,%d,%d,\"%s\"", h.doc(), h.page(), h.startIncl(), h.endIncl(), q));
        return 1;
    }
}
