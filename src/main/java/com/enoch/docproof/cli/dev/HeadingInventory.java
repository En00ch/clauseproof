package com.enoch.docproof.cli.dev;

import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 标题清点：把一批合同里的**章节标题**抽出来，统计每类标题出现在多少份文档里。
 * <p>用途：判断 schema 的清单项有没有漏。纯解析、<b>不调模型</b>——
 * 因为"这个标题算不算一类独立条款"是可以人眼判断的，不需要模型掺和。
 * <p>识别四种标题写法：{@code 第X条/章/节}、{@code 一、}、{@code （一）}、{@code 1.2}。
 * <p>用法：{@code HeadingInventory <目录>... <输出csv>}
 */
public final class HeadingInventory {

    /** 章节级：第X条/章/节、一、、（一）、1.2 这四种 */
    private static final Pattern HEADING = Pattern.compile(
            "^\\s*(第[一二三四五六七八九十百零]+[条章节]"
                    + "|[一二三四五六七八九十]+、"
                    + "|（[一二三四五六七八九十]+）"
                    + "|\\d+(?:\\.\\d+)*[、.]?)\\s*");

    private HeadingInventory() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: HeadingInventory <目录>... <输出csv>");
            return;
        }
        Path out = Path.of(args[args.length - 1]);
        List<Path> dirs = new ArrayList<>();
        for (int i = 0; i < args.length - 1; i++) {
            dirs.add(Path.of(args[i]));
        }

        // 标题文本 -> 出现过它的文档集合
        Map<String, java.util.Set<String>> byHeading = new LinkedHashMap<>();
        int docs = 0;

        for (Path dir : dirs) {
            List<Path> pdfs;
            try (Stream<Path> st = Files.list(dir)) {
                pdfs = st.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                        .sorted().collect(Collectors.toList());
            }
            for (Path pdf : pdfs) {
                String name = dir.getFileName() + "/" + pdf.getFileName();
                ParseResult parsed;
                try {
                    parsed = PdfParser.parse(pdf);
                } catch (Exception e) {
                    System.err.println("[skip] " + name + " → " + e.getMessage());
                    continue;
                }
                docs++;
                for (PageText p : parsed.pages()) {
                    for (String line : p.text().split("\n")) {
                        String h = normalizeHeading(line);
                        if (h != null) {
                            byHeading.computeIfAbsent(h, k -> new java.util.LinkedHashSet<>()).add(name);
                        }
                    }
                }
            }
        }

        List<Map.Entry<String, java.util.Set<String>>> rows = new ArrayList<>(byHeading.entrySet());
        rows.sort(Comparator.comparingInt((Map.Entry<String, java.util.Set<String>> e) -> e.getValue().size()).reversed());

        List<String> lines = new ArrayList<>();
        lines.add("heading,docCount");
        for (var e : rows) {
            lines.add(String.format("%s,%d", e.getKey().replace(",", "，"), e.getValue().size()));
        }
        Files.write(out, lines, StandardCharsets.UTF_8);
        System.out.printf("扫描 %d 份文档，抽出 %d 种标题 → %s%n", docs, rows.size(), out);
        System.out.println("\n出现最多的 25 类：");
        for (int i = 0; i < Math.min(25, rows.size()); i++) {
            var e = rows.get(i);
            System.out.printf("  %-28s %d 份%n", e.getKey(), e.getValue().size());
        }
    }

    /** 抽出标题主体（去掉编号），只保留 2–14 个字、且不像正文的短行 */
    private static String normalizeHeading(String raw) {
        String t = raw.strip();
        if (t.length() < 3) {
            return null;
        }
        Matcher m = HEADING.matcher(t);
        if (!m.find()) {
            return null;
        }
        String body = t.substring(m.end()).strip();
        // 标题不是句子：去掉句末标点后不应太长，也不该以句号结尾
        body = body.replaceAll("[：:。；;]+$", "").strip();
        if (body.length() < 2 || body.length() > 14) {
            return null;
        }
        if (body.matches(".*[，。；！？].*")) {
            return null;   // 带逗号/句号的多半是正文
        }
        return body;
    }
}
