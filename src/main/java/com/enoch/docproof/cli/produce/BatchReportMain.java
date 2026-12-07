package com.enoch.docproof.cli.produce;

import com.enoch.docproof.checkpoint.FileCheckpoint;
import com.enoch.docproof.config.Version;
import com.enoch.docproof.report.ReportJob;
import com.enoch.docproof.trace.Trace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 批量出报告 + 断点续跑。
 *
 * <p>用法：{@code BatchReportMain <pdf目录> <输出目录> [schema=contract.yaml]}
 *
 * <p><b>幂等靠内容哈希</b>：同一份 PDF（内容没变、流水线版本没变）再跑一次会直接跳过，
 * 不重复调模型——模型调用是花钱的，重跑等于重复计费。
 *
 * <p><b>断点续跑靠记录文件</b>：每跑完一份就落一条记录（`reports/.checkpoint.jsonl`），
 * 中途挂掉重跑会从没做完的那份继续。
 *
 * <p><b>失败不中断整批</b>：单份出错记下来继续下一份——批量场景里，
 * 一份坏文档不该让其余 69 份白等。
 */
public final class BatchReportMain {

    /** 流水线版本：用编译产物指纹，改了代码自动变——不靠人记得 bump */
    private static final String PIPELINE_VERSION = Version.pipeline();

    /** 汇总页：按"缺失+疑似"降序，有问题的排前面 */
    private static String indexHtml(FileCheckpoint ckpt) {
        List<FileCheckpoint.Done> rows = new ArrayList<>(ckpt.all());
        rows.sort((a, b) -> Long.compare(b.missing() + b.suspect(), a.missing() + a.suspect()));
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
                .append("<title>批量检查汇总</title><style>")
                .append("body{font:15px/1.6 -apple-system,\"Microsoft YaHei\",sans-serif;")
                .append("max-width:900px;margin:40px auto;padding:0 24px;color:#1a1a1a}")
                .append("table{width:100%;border-collapse:collapse;font-size:14px}")
                .append("th,td{text-align:left;padding:8px 10px;border-bottom:1px solid #e5e7eb}")
                .append("th{color:#6b7280;font-size:12px;white-space:nowrap}")
                .append("td{white-space:nowrap} .n{color:#b91c1c;font-weight:600}")
                .append("a{color:#1d4ed8;text-decoration:none} a:hover{text-decoration:underline}")
                .append("</style></head><body><h1>批量检查汇总</h1>")
                .append("<p style=\"color:#6b7280;font-size:13px\">共 ")
                .append(rows.size()).append(" 份文档，按「缺失 + 疑似缺失」降序。点文件名看单份报告。</p>")
                .append("<table><tr><th>文档</th><th>类型</th><th>页</th><th>字段</th>")
                .append("<th>缺失</th><th>疑似</th><th>越界</th><th>调用</th></tr>");
        long totalMissing = 0;
        long totalSuspect = 0;
        long totalCalls = 0;
        for (FileCheckpoint.Done d : rows) {
            totalMissing += d.missing();
            totalSuspect += d.suspect();
            totalCalls += d.calls();
            sb.append("<tr><td><a href=\"").append(d.output()).append("\">")
                    .append(d.doc()).append("</a></td><td>").append(d.docType())
                    .append("</td><td>").append(d.pages()).append("</td><td>").append(d.values())
                    .append("</td><td class=\"").append(d.missing() > 0 ? "n" : "").append("\">")
                    .append(d.missing()).append("</td><td class=\"")
                    .append(d.suspect() > 0 ? "n" : "").append("\">").append(d.suspect())
                    .append("</td><td>").append(d.violations()).append("</td><td>")
                    .append(d.calls()).append("</td></tr>");
        }
        sb.append("</table><p style=\"color:#6b7280;font-size:13px;margin-top:16px\">")
                .append("合计：缺失 ").append(totalMissing).append(" 项 / 疑似缺失 ")
                .append(totalSuspect).append(" 项 / 模型调用 ").append(totalCalls).append(" 次</p>")
                .append("</body></html>");
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: BatchReportMain <pdf目录> <输出目录> [schema=contract.yaml]");
            return;
        }
        Path dir = Path.of(args[0]);
        Path outDir = Path.of(args[1]);
        String schema = args.length > 2 ? args[2] : "contract.yaml";
        if (!Files.isDirectory(dir)) {
            System.out.println("找不到目录: " + dir);
            return;
        }
        Files.createDirectories(outDir);
        Path ckptFile = outDir.resolve(".checkpoint.jsonl");
        FileCheckpoint ckpt = new FileCheckpoint(ckptFile);

        List<Path> pdfs;
        try (Stream<Path> st = Files.list(dir)) {
            pdfs = st.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted()
                    .collect(Collectors.toList());
        }

        System.out.printf("批量报告: %d 份 → %s%n", pdfs.size(), outDir.toAbsolutePath());
        System.out.printf("断点记录: %s（已有 %d 条）%n%n", ckptFile.getFileName(), ckpt.size());

        int done = 0;
        int skipped = 0;
        List<String> failed = new ArrayList<>();
        long t0 = System.nanoTime();

        for (Path pdf : pdfs) {
            String name = pdf.getFileName().toString();
            Path out = outDir.resolve(name.replaceAll("\\.pdf$", "") + "-report.html");
            String hash = FileCheckpoint.hash(pdf, PIPELINE_VERSION);

            if (ckpt.isFresh(name, hash, out)) {
                skipped++;
                System.out.printf("  跳过 %-24s（已完成且未变更）%n", name);
                continue;
            }

            Trace.reset();
            try {
                ReportJob.Summary s = ReportJob.run(pdf, out, schema);
                long calls = Trace.totalCalls();
                long tokens = Trace.totalTokens();
                ckpt.mark(new FileCheckpoint.Done(name, hash, out.getFileName().toString(),
                        calls, tokens, Instant.now().toString(),
                        s.docType(), s.pages(), s.values(), s.missing(), s.suspect(), s.violations()));
                done++;
                System.out.printf("  ✓ %-24s %s / %d 页 / 字段 %d / 缺失 %d / 疑似 %d / 调用 %d / 证据 %s%n",
                        name, s.docType(), s.pages(), s.values(), s.missing(), s.suspect(), calls,
                        s.evidenceVerified() ? "✓" : "✗ " + s.evidenceSummary());
            } catch (Exception e) {
                failed.add(name + " → " + e.getMessage());
                System.out.printf("  ✗ %-24s %s%n", name, e.getMessage());
            }
        }

        long ms = (System.nanoTime() - t0) / 1_000_000L;
        // 汇总页：一次批量跑完，人要看的是"哪些文档有问题"，不是 19 个 HTML 挨个点

        IndexMain.build(outDir);
        System.out.printf("%n完成 %d / 跳过 %d / 失败 %d，耗时 %.1f 秒%n",
                done, skipped, failed.size(), ms / 1000.0);
        System.out.printf("汇总页: %s%n", outDir.resolve("index.html"));
        if (!failed.isEmpty()) {
            System.out.println("失败明细:");
            for (String f : failed) {
                System.out.println("  " + f);
            }
            System.out.println("（重跑同一命令会从失败处继续，已完成的不会重算）");
        }
    }
}
