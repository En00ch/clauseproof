package com.enoch.docproof.cli.eval;

import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 导出缺失检测的候选证据（**不调模型**），供人工标注"真缺失 / 表述不充分 / 成立"。
 * <p>用法：{@code MissingSampleDump <目录> <输出csv> [每项最多几句=2] [最多几份文档=8]}
 * <p>为什么限制每项 2 句：标注是为了判断"这几句话有没有真正约定"，
 * 2 句足够看出口径；给 6 句会让标注表长到没法通读。
 */
public final class MissingSampleDump {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: MissingSampleDump <目录> <输出csv> [每项几句=2] [最多几份=8]");
            return;
        }
        Path dir = Path.of(args[0]);
        Path out = Path.of(args[1]);
        int perItem = args.length > 2 ? Integer.parseInt(args[2]) : 2;
        int maxDocs = args.length > 3 ? Integer.parseInt(args[3]) : 8;

        DocSchema schema = SchemaLoader.loadResource("contract.yaml");
        List<Path> pdfs = new ArrayList<>();
        try (var st = Files.list(dir)) {
            st.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted().limit(maxDocs).forEach(pdfs::add);
        }

        List<String> lines = new ArrayList<>();
        lines.add("doc,item,label,rank,page,startIncl,endIncl,quote");
        int total = 0;

        for (Path pdf : pdfs) {
            String name = pdf.getFileName().toString();
            DocSearcher searcher = DocSearcher.index(dir, List.of(name));
            for (DocSchema.ChecklistItem item : schema.missingCheck()) {
                Map<String, Hit> uniq = new LinkedHashMap<>();
                for (String kw : item.keywords()) {
                    if (kw == null || kw.isBlank()) {
                        continue;
                    }
                    for (Hit h : searcher.search(kw, name, perItem)) {
                        uniq.putIfAbsent(h.page() + ":" + h.startIncl(), h);
                    }
                }
                List<Hit> hits = new ArrayList<>(uniq.values());
                hits.sort((a, b) -> Integer.compare(b.score(), a.score()));
                if (hits.size() > perItem) {
                    hits = hits.subList(0, perItem);
                }
                if (hits.isEmpty()) {
                    lines.add(String.format("%s,%s,%s,0,,,,（关键词 0 命中）", name, item.item(), item.label()));
                    total++;
                    continue;
                }
                int rank = 0;
                for (Hit h : hits) {
                    rank++;
                    String q = h.quote().replace("\n", " ").replace("\"", "\"\"");
                    if (q.length() > 110) {
                        q = q.substring(0, 110) + "…";
                    }
                    lines.add(String.format("%s,%s,%s,%d,%d,%d,%d,\"%s\"",
                            name, item.item(), item.label(), rank, h.page(), h.startIncl(), h.endIncl(), q));
                    total++;
                }
            }
        }

        Files.write(out, lines, StandardCharsets.UTF_8);
        System.out.printf("导出 %d 行（%d 份文档 × %d 项）→ %s%n", total, pdfs.size(), schema.missingCheck().size(), out);
    }
}
