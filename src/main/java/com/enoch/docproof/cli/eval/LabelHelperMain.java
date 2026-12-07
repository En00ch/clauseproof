package com.enoch.docproof.cli.eval;

import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.TextNormalizer;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 标注辅助：把<b>还没标注</b>的 (文档, 字段) 的原文句子捞出来，便于人工判定有没有、值是多少。
 * <p>用法：{@code LabelHelperMain <样本目录> <expected.csv> [只输出字段名，逗号分隔]}
 * <p>输出纯文本，每块给出：命中句子里最相关的 2–3 句 + 正则能找到的候选值。
 */
public final class LabelHelperMain {

    private static final String[] SCHEMAS = {"contract.yaml", "trade-notice.yaml"};
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("[。；！？\\n]");

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args.length > 0 ? args[0] : "samples");
        Path expected = Path.of(args.length > 1 ? args[1] : "eval/expected.csv");
        Set<String> onlyFields = new LinkedHashSet<>();
        if (args.length > 2) {
            for (String f : args[2].split(",")) {
                onlyFields.add(f.trim());
            }
        }

        Set<String> labeled = new LinkedHashSet<>();
        for (String[] c : readCsv(expected)) {
            labeled.add(c[0].trim() + "|" + c[1].trim());
        }
        System.out.println("# 已标注 " + labeled.size() + " 条");

        List<DocSchema> schemas = new ArrayList<>();
        for (String n : SCHEMAS) {
            schemas.add(SchemaLoader.loadResource(n));
        }

        List<Path> pdfs;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            pdfs = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(Path::toString))
                    .collect(Collectors.toList());
        }

        for (Path pdf : pdfs) {
            String docId = dir.relativize(pdf).toString().replace('\\', '/');
            DocSchema schema = schemas.get(0);   // 试点目录都是合同
            ParseResult parsed;
            try {
                parsed = PdfParser.parse(pdf);
            } catch (Exception e) {
                continue;
            }

            StringBuilder all = new StringBuilder();
            for (PageText p : parsed.pages()) {
                NormalizedText nt = TextNormalizer.normalize(p.text());
                all.append(nt.normText()).append('\n');
            }
            String text = all.toString();

            for (DocSchema.FieldDef def : schema.fields()) {
                if (!def.ruleBased()) {
                    continue;
                }
                if (!onlyFields.isEmpty() && !onlyFields.contains(def.name())) {
                    continue;
                }
                String key = docId + "|" + def.name();
                if (labeled.contains(key)) {
                    continue;
                }
                List<String> sentences = relevant(text, def.keywords(), 3);
                List<String> vals = patternValues(def, text);
                if (sentences.isEmpty() && vals.isEmpty()) {
                    System.out.printf("%n### %s | %s%n  关键词 0 命中 → 很可能 ABSENT%n", docId, def.name());
                    continue;
                }
                System.out.printf("%n### %s | %s  (%s)%n", docId, def.name(), def.type());
                if (!vals.isEmpty()) {
                    System.out.println("  正则候选值: " + String.join(" / ", vals));
                }
                for (String s : sentences) {
                    System.out.println("  · " + trunc(s.strip(), 150));
                }
            }
        }
    }

    /** 含关键词最多的若干句子 */
    private static List<String> relevant(String text, List<String> keywords, int limit) {
        record Hit(String sentence, int score) {
        }
        List<Hit> hits = new ArrayList<>();
        for (String raw : SENTENCE_SPLIT.split(text)) {
            String s = raw.strip();
            if (s.isEmpty()) {
                continue;
            }
            int score = 0;
            for (String kw : keywords) {
                if (kw != null && !kw.isBlank() && s.contains(kw)) {
                    score += kw.length();
                }
            }
            if (score > 0) {
                hits.add(new Hit(s, score));
            }
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed());
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (Hit h : hits) {
            if (seen.add(h.sentence())) {
                out.add(h.sentence());
            }
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    private static List<String> patternValues(DocSchema.FieldDef def, String text) {
        List<String> out = new ArrayList<>();
        if (def.pattern() == null || def.pattern().isBlank()) {
            return out;
        }
        var m = Pattern.compile(def.pattern()).matcher(text);
        Set<String> seen = new LinkedHashSet<>();
        while (m.find() && out.size() < 8) {
            String v = m.groupCount() >= 1 && m.group(1) != null ? m.group(1) : m.group();
            if (seen.add(v)) {
                out.add(v);
            }
        }
        return out;
    }

    private static String trunc(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private static List<String[]> readCsv(Path p) throws IOException {
        List<String[]> rows = new ArrayList<>();
        if (!Files.exists(p)) {
            return rows;
        }
        String content = Files.readString(p, StandardCharsets.UTF_8);
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }
        for (String line : content.split("\r?\n")) {
            if (line.isBlank()) {
                continue;
            }
            rows.add(parseLine(line));
        }
        if (!rows.isEmpty()) {
            rows.remove(0);
        }
        return rows;
    }

    private static String[] parseLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (q) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        sb.append('"');
                        i++;
                    } else {
                        q = false;
                    }
                } else {
                    sb.append(ch);
                }
            } else if (ch == '"') {
                q = true;
            } else if (ch == ',') {
                out.add(sb.toString());
                sb.setLength(0);
            } else {
                sb.append(ch);
            }
        }
        out.add(sb.toString());
        return out.toArray(new String[0]);
    }
}
