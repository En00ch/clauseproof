package com.enoch.docproof.cli.dev;

import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.TextNormalizer;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * W1 交付物：把一批 PDF 跑一遍解析，输出 {@code parse-report.csv}。
 * <p>用法：{@code ParseReportMain <样本目录> [输出csv]}
 * <p>这张表就是 W1 周末要回答的问题的答案：36 份文档，解析质量到底怎么样。
 */
public final class ParseReportMain {

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args.length > 0 ? args[0] : "samples");
        Path out = Path.of(args.length > 1 ? args[1] : "parse-report.csv");

        if (!Files.isDirectory(dir)) {
            System.err.println("样本目录不存在: " + dir.toAbsolutePath());
            System.exit(2);
        }

        List<Path> pdfs;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            pdfs = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(p -> p.toString()))
                    .collect(Collectors.toList());
        }
        if (pdfs.isEmpty()) {
            System.err.println("目录里没有 PDF: " + dir.toAbsolutePath());
            System.exit(2);
        }

        List<Row> rows = new ArrayList<>();
        int totalPages = 0;
        long totalChars = 0;
        int totalEmpty = 0;
        int selfCheckFailPages = 0;
        int partial = 0;

        for (Path pdf : pdfs) {
            Row row = new Row();
            row.doc = dir.relativize(pdf).toString().replace('\\', '/');
            try {
                ParseResult r = PdfParser.parse(pdf);
                row.pages = r.pageCount();
                row.chars = r.charCount();
                row.avgChars = (int) Math.round(r.avgCharsPerPage());
                row.emptyPages = r.emptyPages();
                row.headersRemoved = r.headerLinesRemoved();
                row.parseMs = r.elapsedMs();
                row.status = r.status();
                row.note = summarize(r);

                for (var page : r.pages()) {
                    NormalizedText nt = TextNormalizer.normalize(page.text());
                    if (!TextNormalizer.selfCheck(nt)) {
                        selfCheckFailPages++;
                        row.note = row.note.isBlank() ? "SELF_CHECK_FAIL" : row.note + ";SELF_CHECK_FAIL";
                    }
                }

                totalPages += row.pages;
                totalChars += row.chars;
                totalEmpty += row.emptyPages;
                if (!"OK".equals(row.status)) {
                    partial++;
                }
            } catch (Exception e) {
                row.status = "FAILED";
                row.note = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            rows.add(row);
        }

        writeCsv(out, rows);

        System.out.println("=== L1 解析报告 ===");
        System.out.printf("文档数      : %d%n", rows.size());
        System.out.printf("总页数      : %d%n", totalPages);
        System.out.printf("总字符数    : %d%n", totalChars);
        System.out.printf("平均字符/页 : %.0f%n", totalPages == 0 ? 0 : (double) totalChars / totalPages);
        System.out.printf("空白页      : %d%n", totalEmpty);
        System.out.printf("非 OK       : %d%n", partial);
        System.out.printf("归一化自检  : %s (失败页 %d)%n",
                selfCheckFailPages == 0 ? "全部通过" : "存在失败", selfCheckFailPages);
        System.out.println("报告已写入  : " + out.toAbsolutePath());
    }

    private static String summarize(ParseResult r) {
        if (r.warnings().isEmpty()) {
            return "";
        }
        Map<String, Integer> byCode = new LinkedHashMap<>();
        for (ParseResult.Warning w : r.warnings()) {
            byCode.merge(w.code(), 1, Integer::sum);
        }
        return byCode.entrySet().stream()
                .map(e -> e.getKey() + "x" + e.getValue())
                .collect(Collectors.joining(";"));
    }

    private static void writeCsv(Path out, List<Row> rows) throws IOException {
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write('\uFEFF'); // Excel 打开不乱码
            w.write("doc,pages,avg_chars,empty_pages,headers_removed,parse_ms,status,note");
            w.newLine();
            for (Row r : rows) {
                w.write(String.join(",",
                        esc(r.doc), String.valueOf(r.pages), String.valueOf(r.avgChars),
                        String.valueOf(r.emptyPages), String.valueOf(r.headersRemoved),
                        String.valueOf(r.parseMs), esc(r.status), esc(r.note == null ? "" : r.note)));
                w.newLine();
            }
        }
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static final class Row {
        String doc;
        int pages;
        long chars;
        int avgChars;
        int emptyPages;
        int headersRemoved;
        long parseMs;
        String status = "OK";
        String note = "";
    }
}
