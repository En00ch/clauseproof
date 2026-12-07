package com.enoch.docproof.cli.dev;

import com.enoch.docproof.clause.ClauseType;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.TextNormalizer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 调试入口：把一份 PDF 逐句标成"约定 / 非约定"，不发标注、不算分。
 * <p>用法：{@code ClassifyMain <pdf> [最多几句=15]}
 * <p>用它看 L5 过滤器对真实文本的判断——尤其是公告类文档
 * （公告通篇是事实陈述，会被成片判成 NON_CLAUSE，这直接影响变更审查能不能进行）。
 */
public final class ClassifyMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: ClassifyMain <pdf> [最多几句=15]");
            return;
        }
        Path pdf = Path.of(args[0]);
        int max = args.length > 1 ? Integer.parseInt(args[1]) : 15;

        ParseResult parsed = PdfParser.parse(pdf);
        List<String> quotes = new ArrayList<>();
        List<String> where = new ArrayList<>();

        for (PageText p : parsed.pages()) {
            NormalizedText nt = TextNormalizer.normalize(p.text());
            String norm = nt.normText();
            int start = 0;
            for (int i = 0; i <= norm.length(); i++) {
                boolean end = i == norm.length() || SegmentLocator.isTerminator(norm, i);
                if (!end) {
                    continue;
                }
                if (i > start && quotes.size() < max) {
                    int ts = nt.startIncl(start);
                    int te = nt.endIncl(i);
                    String q = nt.text().substring(ts, te + 1).replace("\n", " ");
                    if (q.strip().length() >= 12) {
                        quotes.add(q.strip());
                        where.add("p" + p.no() + " [" + ts + "," + te + "]");
                    }
                }
                start = i + 1;
            }
        }

        ClauseType ct = new ClauseType(LlmClient.fromConfig());
        List<ClauseType.Verdict> verdicts = ct.classify(quotes);

        int clause = 0;
        for (int i = 0; i < quotes.size(); i++) {
            ClauseType.Verdict v = verdicts.get(i);
            if (v.type() == ClauseType.Type.CLAUSE) {
                clause++;
            }
            String q = quotes.get(i);
            if (q.length() > 76) {
                q = q.substring(0, 76) + "…";
            }
            System.out.printf("%-10s %-14s %s%n", v.type(), where.get(i), q);
        }
        System.out.printf("%n判为 CLAUSE 的比例: %d / %d (%.0f%%)%n",
                clause, quotes.size(), quotes.isEmpty() ? 0 : 100.0 * clause / quotes.size());
    }
}
