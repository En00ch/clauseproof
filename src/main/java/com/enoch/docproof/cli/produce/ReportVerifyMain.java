package com.enoch.docproof.cli.produce;

import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.report.ReportVerifier;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 报告级证据校验的命令行入口。
 *
 * <p>逻辑在 {@link ReportVerifier}——生成报告时会自动跑一遍同一段代码，
 * 这里只是手工复检的入口（改报告版式后建议跑一次）。
 *
 * <p>用法：{@code ReportVerifyMain <报告.html> <对应pdf>}
 */
public final class ReportVerifyMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: ReportVerifyMain <报告.html> <对应pdf>");
            return;
        }
        Path report = Path.of(args[0]);
        Path pdf = Path.of(args[1]);
        if (!Files.isRegularFile(report) || !Files.isRegularFile(pdf)) {
            System.out.println("找不到文件");
            return;
        }

        ParseResult parsed = PdfParser.parse(pdf);
        ReportVerifier.Result r = ReportVerifier.verify(report, parsed);

        System.out.printf("报告: %s%nPDF : %s%n%n", report.getFileName(), pdf.getFileName());
        if (r.offsetTotal() + r.pageTotal() == 0) {
            System.out.println("报告里没有找到任何证据（不是通过当前模板生成的？）");
            return;
        }
        if (r.offsetTotal() > 0) {
            System.out.printf("带偏移的证据: %d 条，可回原文 %d 条（%s）｜仅空白差异 %d、被截断 %d%n",
                    r.offsetTotal(), r.offsetOk(), rate(r.offsetOk(), r.offsetTotal()),
                    r.whitespaceOnly(), r.clipped());
        }
        if (r.pageTotal() > 0) {
            System.out.printf("只有页码的证据: %d 条，该页能找到 %d 条（%s）%n",
                    r.pageTotal(), r.pageOk(), rate(r.pageOk(), r.pageTotal()));
        }
        if (!r.failures().isEmpty()) {
            System.out.println("  ✗ 不命中：");
            r.failures().forEach(f -> System.out.println("    " + f));
        }
        System.out.println();
        System.out.println(r.passed() ? "结论：报告里的证据全部可回到原文 ✓"
                : "结论：有证据对不上原文 ✗（改版式或切片口径后要查这里）");
    }

    private static String rate(int ok, int total) {
        return total == 0 ? "-" : String.format("%.0f%%", ok * 100.0 / total);
    }
}
