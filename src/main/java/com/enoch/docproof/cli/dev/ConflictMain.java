package com.enoch.docproof.cli.dev;

import com.enoch.docproof.detect.ConflictDetector;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 矛盾检测的命令行入口（纯规则，不调用模型）。
 *
 * <p>用法：{@code ConflictMain <pdf 或目录>}
 * <p>目录模式会逐份跑，用来估算触发率——先看它在真实文档上会不会乱报。
 */
public final class ConflictMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: ConflictMain <pdf 或目录>");
            return;
        }
        Path path = Path.of(args[0]);
        if (Files.isRegularFile(path)) {
            print(parseAndDetect(path));
            return;
        }
        List<Path> pdfs;
        try (Stream<Path> st = Files.list(path)) {
            pdfs = st.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(Path::toString))
                    .collect(Collectors.toList());
        }
        int total = 0;
        int hitDocs = 0;
        for (Path pdf : pdfs) {
            List<ConflictDetector.Conflict> list = parseAndDetect(pdf);
            total += list.size();
            if (!list.isEmpty()) {
                hitDocs++;
                System.out.printf("  %-22s %d 条%n", pdf.getFileName(), list.size());
                for (var c : list) {
                    System.out.printf("    [%s] p%d「%s」 vs p%d「%s」%n", c.ruleId(),
                            c.pageA(), clip(c.aText()), c.pageB(), clip(c.bText()));
                }
            }
        }
        System.out.printf("%n扫描 %d 份，%d 份有矛盾，共 %d 条（规则：金额一致性 / 付款比例合计）%n",
                pdfs.size(), hitDocs, total);
    }

    private static List<ConflictDetector.Conflict> parseAndDetect(Path pdf) throws Exception {
        ParseResult parsed = PdfParser.parse(pdf);
        List<ConflictDetector.Conflict> list = ConflictDetector.detect(parsed);
        return list;
    }

    private static void print(List<ConflictDetector.Conflict> list) {
        if (list.isEmpty()) {
            System.out.println("未发现矛盾（金额一致性 / 付款比例合计）");
            return;
        }
        for (var c : list) {
            System.out.printf("[%s] %s%n", c.ruleId(), c.note());
            System.out.printf("  A p%d: %s%n", c.pageA(), clip(c.aText()));
            System.out.printf("  B p%d: %s%n", c.pageB(), clip(c.bText()));
        }
    }

    private static String clip(String s) {
        String t = s.replace("\n", " ").strip();
        return t.length() <= 70 ? t : t.substring(0, 70) + "…";
    }
}
