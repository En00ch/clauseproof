package com.enoch.docproof.cli.produce;

import com.enoch.docproof.review.ReviewStore;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把复核记录回流成 L3 的评测标注。
 *
 * <p><b>为什么这是闭环的最后一环</b>：复核只产生"这条对/不对"，
 * 而评测集需要的是"正确答案是什么"。所以在页面上驳回时必须选真值
 * （MISSING / SUSPECT / PRESENT），这里才能把它写成标注。
 *
 * <p>规则：
 * <ul>
 *   <li>ACCEPT → 报告值即真值（说明模型判对了，这条进标注集当"正样本"）</li>
 *   <li>REJECT + truth → 用人工选的真值</li>
 *   <li>REJECT 但没 truth（早期记录）→ 跳过，不猜</li>
 * </ul>
 * <p><b>同一 (doc,item) 多次复核以最后一次为准</b>：人会改主意，以最新表态为准。
 *
 * <p>用法：{@code ReviewExportMain <reviews.jsonl> <missing-expected.csv> [--dry]}
 */
public final class ReviewExportMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: ReviewExportMain <reviews.jsonl> <missing-expected.csv> [--dry]");
            return;
        }
        Path src = Path.of(args[0]);
        Path dst = Path.of(args[1]);
        boolean dry = args.length > 2 && "--dry".equals(args[2]);

        // 报告里显示的是中文标签（"质保"），标注里用的是字段键（warranty）——先建映射
        DocSchema schema = SchemaLoader.loadResource("contract.yaml");
        java.util.Map<String, String> labelToKey = new LinkedHashMap<>();
        for (DocSchema.ChecklistItem it : schema.missingCheck()) {
            labelToKey.put(it.label(), it.item());
        }

        List<ReviewStore.Record> records = new ReviewStore(src).all();
        if (records.isEmpty()) {
            System.out.println("没有复核记录: " + src);
            return;
        }

        // 同一 (doc,item) 以最后一条为准
        Map<String, String[]> latest = new LinkedHashMap<>();
        for (ReviewStore.Record r : records) {
            String doc = r.doc().replaceAll("-report\\.html$", ".pdf");
            String key = labelToKey.getOrDefault(r.item(), r.item());
            latest.put(doc + "|" + key, new String[]{doc, key, r.verdict(),
                    r.decision(), r.reason(), r.truth()});
        }

        // 读现有标注（doc,item 作键）
        Map<String, String> header = new LinkedHashMap<>();
        List<String> lines = new ArrayList<>();
        if (Files.exists(dst)) {
            List<String> all = Files.readAllLines(dst, StandardCharsets.UTF_8);
            if (!all.isEmpty()) {
                header.put(all.get(0), all.get(0));
                lines.addAll(all.subList(1, all.size()));
            }
        }
        Map<String, Integer> index = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String[] c = lines.get(i).split(",", 3);
            if (c.length >= 2) {
                index.put(c[0].trim() + "|" + c[1].trim(), i);
            }
        }

        int added = 0;
        int updated = 0;
        int skipped = 0;
        for (String[] v : latest.values()) {
            String doc = v[0];
            String item = v[1];
            String verdict = v[2];
            String decision = v[3];
            String reason = v[4];
            String truth = v[5];

            String label;
            if ("ACCEPT".equalsIgnoreCase(decision)) {
                label = reportValueToLabel(verdict);
            } else if (truth != null && !truth.isBlank()) {
                label = truth;
            } else {
                skipped++;
                continue;
            }
            if (label == null) {
                skipped++;
                continue;
            }
            String note = "复核回流：" + (reason.isBlank() ? "接受原判" : reason);
            // 更新时不覆盖原备注：原备注是当时判断的依据，丢了就说不清"为什么原来这么标"
            Integer exist = index.get(doc + "|" + item);
            if (exist != null) {
                String[] old = lines.get(exist).split(",", 4);
                if (old.length >= 4) {
                    String oldNote = old[3].replace("\"", "").trim();
                    if (!oldNote.isEmpty()) {
                        note = note + "｜原注：" + oldNote;
                    }
                }
            }
            String row = String.format("%s,%s,%s,\"%s\"", doc, item, label, note.replace("\"", "'"));
            String key = doc + "|" + item;
            if (index.containsKey(key)) {
                lines.set(index.get(key), row);
                updated++;
            } else {
                lines.add(row);
                index.put(key, lines.size() - 1);
                added++;
            }
        }

        System.out.printf("复核记录 %d 条 → 去重 %d 条 → 新增 %d / 更新 %d / 跳过 %d%n",
                records.size(), latest.size(), added, updated, skipped);
        if (dry) {
            System.out.println("（--dry，不写文件）");
            return;
        }
        List<String> outLines = new ArrayList<>();
        outLines.add(header.isEmpty() ? "doc,item,truth,note" : header.keySet().iterator().next());
        outLines.addAll(lines);
        Files.write(dst, outLines, StandardCharsets.UTF_8);
        System.out.println("已写入 " + dst);
    }

    /** 报告里的中文结论 → 标注用的枚举 */
    private static String reportValueToLabel(String verdict) {
        if (verdict == null) {
            return null;
        }
        String v = verdict.trim();
        if (v.contains("疑似缺失")) {
            return "SUSPECT";
        }
        if (v.contains("缺失")) {
            return "MISSING";
        }
        if (v.contains("已约定")) {
            return "PRESENT";
        }
        return null;
    }
}
