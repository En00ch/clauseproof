package com.enoch.docproof.tools;

import com.enoch.docproof.classify.DocTypeClassifier;
import com.enoch.docproof.classify.DocTypeClassifier.Classification;
import com.enoch.docproof.extract.FieldExtractor;
import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.Segment;
import com.enoch.docproof.parse.TextNormalizer;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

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
 * 诊断（不是产品代码）：同一个字段，<b>句子窗 vs 列表窗</b> 的差异有多大。
 * <p>用途：回答"这个字段该不该开 {@code expand: list}"——用数据，而不是拍脑袋。
 * <p>输出 CSV：{@code doc,field,seg_s,val_s,len_s,seg_l,val_l,len_l}；
 * 控制台按字段汇总"列表窗多抽到值的文档数"和"窗口膨胀倍数"。
 * <p>全程 0 次模型调用。
 */
public final class WindowAuditMain {

    private static final String[] SCHEMAS = {"contract.yaml", "trade-notice.yaml"};

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args.length > 0 ? args[0] : "samples");
        String prefix = args.length > 1 ? args[1] : "window-audit";

        List<DocSchema> schemas = new ArrayList<>();
        for (String name : SCHEMAS) {
            schemas.add(SchemaLoader.loadResource(name));
        }

        List<Path> pdfs;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            pdfs = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(Path::toString))
                    .collect(Collectors.toList());
        }

        List<String[]> rows = new ArrayList<>();
        // field -> [docsCompared, listAddsValue, listLosesValue, sumLenS, sumLenL]
        Map<String, double[]> stat = new LinkedHashMap<>();

        for (Path pdf : pdfs) {
            String doc = dir.relativize(pdf).toString().replace('\\', '/');
            try {
                ParseResult parsed = PdfParser.parse(pdf);
                List<NormalizedText> pages = new ArrayList<>();
                StringBuilder whole = new StringBuilder();
                for (PageText p : parsed.pages()) {
                    NormalizedText nt = TextNormalizer.normalize(p.text());
                    pages.add(nt);
                    whole.append(nt.normText()).append('\n');
                }
                Classification c = DocTypeClassifier.classify(schemas, whole.toString());
                DocSchema schema = schemas.stream()
                        .filter(s -> s.docType().equals(c.docType()))
                        .findFirst().orElse(null);
                if (schema == null) {
                    continue;
                }

                for (DocSchema.FieldDef def : schema.fields()) {
                    if (!def.ruleBased()) {
                        continue;
                    }
                    List<Segment> sMode = collect(pages, def, false);
                    List<Segment> lMode = collect(pages, def, true);
                    if (sMode.isEmpty() && lMode.isEmpty()) {
                        continue;
                    }
                    List<String> vsv = values(def, sMode);
                    List<String> vlv = values(def, lMode);
                    int vs = vsv.size();
                    int vl = vlv.size();
                    int ls = totalLen(sMode);
                    int ll = totalLen(lMode);
                    boolean same = vsv.equals(vlv);

                    rows.add(new String[]{doc, def.name(), String.valueOf(sMode.size()),
                            String.valueOf(vs), String.valueOf(ls),
                            String.valueOf(lMode.size()), String.valueOf(vl), String.valueOf(ll),
                            same ? "yes" : "no",
                            String.join("|", vsv), String.join("|", vlv)});

                    double[] st = stat.computeIfAbsent(def.name(), k -> new double[6]);
                    st[0]++;
                    if (!same) {
                        st[5]++;
                    }
                    if (vl > vs) {
                        st[1]++;
                    }
                    if (vl < vs) {
                        st[2]++;
                    }
                    st[3] += ls;
                    st[4] += ll;
                }
            } catch (Exception e) {
                System.err.println("[skip] " + doc + " → " + e.getMessage());
            }
        }

        write(Path.of(prefix + ".csv"), rows);

        System.out.println("=== 句子窗 vs 列表窗 ===");
        System.out.printf("%-10s %6s %10s %8s %10s %12s%n",
                "字段", "文档数", "多抽", "少抽", "值有变化", "窗口膨胀");
        stat.forEach((field, st) -> System.out.printf("%-10s %6.0f %10.0f %8.0f %10.0f %11.1fx%n",
                field, st[0], st[1], st[2], st[5], st[3] == 0 ? 1.0 : st[4] / st[3]));
        System.out.println("\n怎么看:");
        System.out.println("  「列表窗多抽」> 0  → 这些文档上列表窗确实能多拿到值，该开");
        System.out.println("  「列表窗少抽」> 0  → 有文档反而变差，要留意");
        System.out.println("  「窗口膨胀」很大    → 噪声风险高，即使多抽到也要人工看引文");
        System.out.println("明细: " + prefix + ".csv");
    }

    private static List<Segment> collect(List<NormalizedText> pages, DocSchema.FieldDef def, boolean list) {
        List<Segment> out = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            out.addAll(SegmentLocator.locate(pages.get(i), i + 1, def.keywords(), list));
        }
        return out;
    }

    private static List<String> values(DocSchema.FieldDef def, List<Segment> segs) {
        FieldExtractor.Extracted ex = FieldExtractor.extract(def, segs);
        if (ex == null) {
            return List.of();
        }
        return ex.values().stream().map(FieldExtractor.Value::value).toList();
    }

    private static int totalLen(List<Segment> segs) {
        int n = 0;
        for (Segment s : segs) {
            n += s.length();
        }
        return n;
    }

    private static void write(Path out, List<String[]> rows) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write("doc,field,seg_s,val_s,len_s,seg_l,val_l,len_l,same_values,values_s,values_l");
            w.newLine();
            for (String[] r : rows) {
                w.write(String.join(",", r));
                w.newLine();
            }
        }
    }
}
