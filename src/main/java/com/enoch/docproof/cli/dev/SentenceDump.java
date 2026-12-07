package com.enoch.docproof.cli.dev;

import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.TextNormalizer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 句子导出：把文档按句子切开，导成 CSV，供人工标注"这是不是条款"。
 * <p>用法：{@code SentenceDump <目录> <输出csv> [每份最多条数=25]}
 * <p>切句边界与检索层一致（复用 {@link SegmentLocator#isTerminator}），
 * 所以导出的句子与 L4 将来返回的命中是同一套切分。
 */
public final class SentenceDump {

    private static final int MIN_LEN = 12;
    private static final int MAX_LEN = 160;

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: SentenceDump <目录> <输出csv> [每份最多条数=25]");
            return;
        }
        Path dir = Path.of(args[0]);
        Path out = Path.of(args[1]);
        int perDoc = args.length > 2 ? Integer.parseInt(args[2]) : 25;

        List<String> lines = new ArrayList<>();
        lines.add("doc,page,startIncl,endIncl,quote");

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
            int emitted = 0;
            for (PageText p : parsed.pages()) {
                if (emitted >= perDoc) {
                    break;
                }
                NormalizedText nt = TextNormalizer.normalize(p.text());
                String norm = nt.normText();
                int start = 0;
                for (int i = 0; i <= norm.length(); i++) {
                    boolean end = i == norm.length() || SegmentLocator.isTerminator(norm, i);
                    if (!end) {
                        continue;
                    }
                    if (i > start && i - start >= MIN_LEN && i - start <= MAX_LEN && emitted < perDoc) {
                        int ts = nt.startIncl(start);
                        int te = nt.endIncl(i);
                        String quote = nt.text().substring(ts, te + 1).replace("\n", " ");
                        lines.add(String.format("%s,%d,%d,%d,\"%s\"",
                                name, p.no(), ts, te, quote.replace("\"", "\"\"")));
                        emitted++;
                        total++;
                    }
                    start = i + 1;
                }
            }
        }

        Files.write(out, lines, StandardCharsets.UTF_8);
        System.out.printf("导出 %d 条句子 → %s%n", total, out);
    }
}
