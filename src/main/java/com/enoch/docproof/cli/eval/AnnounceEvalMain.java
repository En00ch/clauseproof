package com.enoch.docproof.cli.eval;

import com.enoch.docproof.announce.AmountChange;
import com.enoch.docproof.announce.AmountChange.Statement;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.TextNormalizer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 公告模式评测：每对文档的补充协议里，能否抽出"预期的那笔变更金额"。
 * <p>用法：{@code AnnounceEvalMain <pair目录> <期望csv>}
 * <p>两个指标：
 * <ul>
 *   <li><b>召回</b>：期望金额是否出现在抽出的变更语句里（from / to / 差值 任一命中即可）</li>
 *   <li><b>误报密度</b>：每份文档平均抽出多少条（越少越好，说明没把"非变更金额"也算进来）</li>
 * </ul>
 */
public final class AnnounceEvalMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: AnnounceEvalMain <pair目录> <期望csv>");
            return;
        }
        Path dir = Path.of(args[0]);
        List<String[]> rows = readCsv(Path.of(args[1]));

        int hit = 0;
        int total = 0;
        int statements = 0;
        List<String> errors = new ArrayList<>();

        for (String[] r : rows) {
            String pair = r[0].trim();
            BigDecimal expected = new BigDecimal(r[1].trim());
            String note = r.length > 2 ? r[2].trim() : "";

            Path supp = dir.resolve(pair + "-supp.pdf");
            if (!Files.exists(supp)) {
                System.out.printf("[skip] %s 不存在%n", supp.getFileName());
                continue;
            }
            List<Statement> found = scanDoc(supp, pair + "-supp.pdf");
            statements += found.size();
            total++;

            Statement matched = null;
            for (Statement s : found) {
                if (near(s.to(), expected) || near(s.from(), expected) || near(s.delta(), expected)) {
                    matched = s;
                    break;
                }
            }
            if (matched != null) {
                hit++;
                System.out.printf("√ %-8s 命中 %s  (%s)%n", pair, fmt(expected), note);
            } else {
                errors.add(String.format("  %s 期望 %s（%s），抽出 %d 条：%s",
                        pair, fmt(expected), note, found.size(), summarize(found)));
                System.out.printf("× %-8s 未命中 %s  (%s)%n", pair, fmt(expected), note);
            }
        }

        System.out.printf("%n召回: %d / %d (%.0f%%)%n", hit, total, total == 0 ? 0 : 100.0 * hit / total);
        System.out.printf("抽出语句 %d 条 / %d 份文档 = 平均 %.1f 条/份（含误报）%n",
                statements, total, total == 0 ? 0 : (double) statements / total);
        if (!errors.isEmpty()) {
            System.out.println("未命中明细:");
            errors.forEach(System.out::println);
        }
    }

    private static List<Statement> scanDoc(Path pdf, String name) throws Exception {
        ParseResult parsed = PdfParser.parse(pdf);
        List<Statement> out = new ArrayList<>();
        for (PageText p : parsed.pages()) {
            NormalizedText nt = TextNormalizer.normalize(p.text());
            out.addAll(AmountChange.scan(name, nt));
        }
        return out;
    }

    /** 允许千分之一以内的误差（四舍五入/单位换算） */
    private static boolean near(BigDecimal a, BigDecimal b) {
        if (a == null || b == null) {
            return false;
        }
        BigDecimal diff = a.subtract(b).abs();
        return diff.compareTo(b.multiply(new BigDecimal("0.001")).abs().max(new BigDecimal("1"))) <= 0;
    }

    private static String summarize(List<Statement> found) {
        if (found.isEmpty()) {
            return "（无）";
        }
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < Math.min(3, found.size()); i++) {
            parts.add(fmt(found.get(i).to()));
        }
        return String.join(" / ", parts) + (found.size() > 3 ? " …" : "");
    }

    private static String fmt(BigDecimal v) {
        return v == null ? "?" : v.stripTrailingZeros().toPlainString();
    }

    private static List<String[]> readCsv(Path p) throws Exception {
        List<String[]> rows = new ArrayList<>();
        for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            rows.add(line.split(",", -1));
        }
        if (!rows.isEmpty() && rows.get(0)[0].contains("pair")) {
            rows.remove(0);
        }
        return rows;
    }
}
