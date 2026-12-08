package com.enoch.docproof.cli.eval;

import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.retrieve.DocSearcher.PairHits;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 生成"变更审查"的人工标注表。
 *
 * <p><b>为什么只给原文、不给系统判定</b>：标注必须先于系统输出。
 * 先看到机器答案再标，人会不自觉地向它靠——那样标出来的不是真值，是回音。
 *
 * <p><b>为什么零模型调用</b>：这一步只需要"两侧各有哪些相关条款"，
 * 检索就够；跑完整判定要 10+ 次调用 × 22 对，成本不划算。
 *
 * <p>用法：{@code PairLabelMain <pair目录> <输出csv> [每侧最多几条=2]}
 */
public final class PairLabelMain {

    private static final List<String> TOPICS =
            List.of("金额", "付款", "期限", "验收", "违约", "主体", "租赁", "质保");

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: PairLabelMain <pair目录> <输出csv> [每侧最多几条=2]");
            return;
        }
        Path dir = Path.of(args[0]);
        Path out = Path.of(args[1]);
        int limit = args.length > 2 ? Integer.parseInt(args[2]) : 2;
        // 标注要人来做，行数必须可控：默认只取前 10 对、且只保留两侧都有命中的主题
        int maxPairs = args.length > 3 ? Integer.parseInt(args[3]) : 10;
        boolean bothOnly = args.length <= 4 || !"0".equals(args[4]);

        List<Path> mains;
        try (Stream<Path> st = Files.list(dir)) {
            mains = st.filter(p -> p.getFileName().toString().endsWith("-main.pdf"))
                    .sorted()
                    .collect(Collectors.toList());
        }
        if (mains.isEmpty()) {
            System.out.println("目录里没有 *-main.pdf: " + dir);
            return;
        }

        StringBuilder csv = new StringBuilder();
        csv.append("pair,topic,main_quote,supp_quote,label,note\n");
        int rows = 0;
        int bothSides = 0;
        if (mains.size() > maxPairs) {
            mains = mains.subList(0, maxPairs);
        }
        for (Path main : mains) {
            String mainName = main.getFileName().toString();
            String pair = mainName.replace("-main.pdf", "");
            String suppName = pair + "-supp.pdf";
            if (!Files.isRegularFile(dir.resolve(suppName))) {
                System.out.printf("  [skip] %s 缺少 %s%n", pair, suppName);
                continue;
            }
            DocSearcher searcher = DocSearcher.index(dir, List.of(mainName, suppName));
            for (String topic : TOPICS) {
                PairHits ph = searcher.searchPair(topic, mainName, suppName, limit);
                if (ph.a().isEmpty() && ph.b().isEmpty()) {
                    continue;   // 两边都没提到，没有可标的
                }
                if (!ph.a().isEmpty() && !ph.b().isEmpty()) {
                    bothSides++;
                } else if (bothOnly) {
                    continue;   // 只有一侧提到：没有"对照"，不算变更候选
                }
                csv.append(q(pair)).append(',').append(q(topic)).append(',')
                        .append(q(join(ph.a()))).append(',')
                        .append(q(join(ph.b()))).append(',')
                        .append(",").append('\n');
                rows++;
            }
        }
        Files.writeString(out, csv.toString(), StandardCharsets.UTF_8);
        System.out.printf("生成 %d 行（两侧都有命中的 %d 行）→ %s%n", rows, bothSides, out);
        System.out.println("标注方法：label 列填 矛盾 / 变更 / 新增 / 无关 / 不确定；note 可空。");
    }

    private static String join(List<Hit> hits) {
        List<String> parts = new ArrayList<>();
        for (Hit h : hits) {
            parts.add("p" + h.page() + ": " + h.quote().replace("\n", " ").strip());
        }
        return String.join(" ‖ ", parts);
    }

    private static String q(String s) {
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }
}
