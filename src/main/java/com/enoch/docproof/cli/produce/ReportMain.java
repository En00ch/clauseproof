package com.enoch.docproof.cli.produce;

import com.enoch.docproof.report.ReportJob;

import java.nio.file.Files;
import java.nio.file.Path;
import com.enoch.docproof.trace.Trace;

/**
 * 一键出报告（单份）：解析 → 判类型 → 抽字段 → 查缺失 → 越界 → 渲染 HTML。
 * <p>用法：{@code ReportMain <pdf> [输出html] [schema=contract.yaml]}
 * <p>实际逻辑在 {@link ReportJob}——批量报告走同一段代码，保证两边数字对得上。
 */
public final class ReportMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: ReportMain <pdf> [输出html] [schema=contract.yaml]");
            return;
        }
        Path pdf = Path.of(args[0]);
        if (!Files.isRegularFile(pdf)) {
            System.out.println("找不到文件: " + pdf);
            return;
        }
        String schemaName = args.length > 2 ? args[2] : "contract.yaml";
        Path out = args.length > 1
                ? Path.of(args[1])
                : pdf.resolveSibling(pdf.getFileName().toString().replaceAll("\\.pdf$", "") + "-report.html");

        ReportJob.Summary s = ReportJob.run(pdf, out, schemaName);
        System.out.printf("报告: %s%n", out);
        System.out.printf("  类型 %s / %d 页 / 字段值 %d / 缺失 %d / 疑似缺失 %d / 越界 %d / 调用 %d%n",
                s.docType(), s.pages(), s.values(), s.missing(), s.suspect(), s.violations(),
                Trace.totalCalls());
    }
}