package com.enoch.docproof.cli.dev;

import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;

import java.nio.file.Path;

/**
 * 调试用：打印某一页"我们最终拿到的文本"（已做页眉剔除 + 文本重排）。
 * <p>用法：{@code PageDumpMain <pdf> <页码> [行数]}
 * <p>对照：{@code --raw} 参数打印 PDFBox 的原始输出，可以直接看出重排改了什么。
 * <p><b>注意</b>：这不是产品代码，只是让人能肉眼比对。
 */
public final class PageDumpMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: PageDumpMain <pdf> <页码> [行数] [--raw]");
            return;
        }
        boolean raw = false;
        Integer limit = null;
        for (int i = 2; i < args.length; i++) {
            if ("--raw".equals(args[i])) {
                raw = true;
            } else {
                try {
                    limit = Integer.parseInt(args[i]);
                } catch (NumberFormatException ignored) {
                    // 忽略
                }
            }
        }
        Path pdf = Path.of(args[0]);
        int page = Integer.parseInt(args[1]);
        int max = limit == null ? 40 : limit;

        if (raw) {
            try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf.toFile())) {
                var st = new org.apache.pdfbox.text.PDFTextStripper();
                st.setSortByPosition(true);
                st.setStartPage(page);
                st.setEndPage(page);
                print(st.getText(doc).split("\n", -1), max);
            }
            return;
        }

        ParseResult r = PdfParser.parse(pdf);
        for (PageText p : r.pages()) {
            if (p.no() == page) {
                print(p.text().split("\n", -1), max);
                return;
            }
        }
        System.out.println("没有第 " + page + " 页（共 " + r.pageCount() + " 页）");
    }

    private static void print(String[] lines, int max) {
        for (int i = 0; i < Math.min(lines.length, max); i++) {
            System.out.printf("%3d| %s%n", i + 1, lines[i]);
        }
        if (lines.length > max) {
            System.out.printf("… 共 %d 行，只显示前 %d 行%n", lines.length, max);
        }
    }
}
