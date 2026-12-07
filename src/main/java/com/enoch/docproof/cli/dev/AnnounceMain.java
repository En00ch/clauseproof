package com.enoch.docproof.cli.dev;

import com.enoch.docproof.announce.AmountChange;
import com.enoch.docproof.announce.AmountChange.Statement;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.TextNormalizer;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 公告模式的命令行入口：扫描目录里的 PDF，打印"金额从多少变成多少"。
 * <p>用法：{@code AnnounceMain <目录>}（递归，只处理 .pdf）
 */
public final class AnnounceMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: AnnounceMain <目录>");
            return;
        }
        Path dir = Path.of(args[0]);
        List<Path> pdfs;
        try (Stream<Path> st = Files.walk(dir, 4)) {
            pdfs = st.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted()
                    .collect(Collectors.toList());
        }

        int total = 0;
        for (Path pdf : pdfs) {
            String name = dir.relativize(pdf).toString().replace('\\', '/');
            ParseResult parsed;
            try {
                parsed = PdfParser.parse(pdf);
            } catch (Exception e) {
                System.err.println("[skip] " + name + " → " + e.getMessage());
                continue;
            }
            StringBuilder doc = new StringBuilder();
            for (PageText p : parsed.pages()) {
                doc.append(TextNormalizer.normalize(p.text()).text()).append('\n');
            }
            // 逐页扫描，保留页码
            int found = 0;
            for (PageText p : parsed.pages()) {
                NormalizedText nt = TextNormalizer.normalize(p.text());
                for (Statement s : AmountChange.scan(name, nt)) {
                    if (found++ == 0) {
                        System.out.println("\n== " + name + " ==");
                    }
                    print(s, p.no());
                    total++;
                }
            }
        }
        System.out.printf("%n合计变更语句: %d 条%n", total);
    }

    private static void print(Statement s, int pageNo) {
        String q = s.quote().replace("\n", " ");
        if (q.length() > 100) {
            q = q.substring(0, 100) + "…";
        }
        if ("TO_ONLY".equals(s.kind())) {
            System.out.printf("  [单值] p%-3d %-16s | %s%n", pageNo, fmt(s.to()), q);
        } else {
            System.out.printf("  [变更] p%-3d %-16s → %-16s (Δ %s) | %s%n",
                    pageNo, fmt(s.from()), fmt(s.to()), fmt(s.delta()), q);
        }
    }

    private static String fmt(BigDecimal v) {
        if (v == null) {
            return "?";
        }
        return v.stripTrailingZeros().toPlainString() + " 元";
    }
}
