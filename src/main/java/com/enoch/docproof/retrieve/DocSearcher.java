package com.enoch.docproof.retrieve;

import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.TextNormalizer;

import java.io.IOException;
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
 * 检索层（L4）：在一批文档里找"包含某组词的句子"，返回<b>带页码和偏移的原文</b>。
 * <p>
 * 为 L5（矛盾调查）服务：它要能回答"主合同里违约金是怎么写的"，
 * 并且拿到的必须是能核对回原文的片段，而不是模型转述。
 * <p>
 * <b>这一版只用确定性检索</b>（子串匹配 + 句子切分），不接向量：
 * 句子边界和偏移都能精确给出，引用可以直接校验；语料只有几十份，没必要上向量库。
 */
public final class DocSearcher {

    /** 一段超过这个长度就按换行再细分（表格区常见：整页没有句号） */
    private static final int MAX_SENTENCE = 400;

    /** 一条命中：哪份文档、第几页、原文哪一段 */
    public record Hit(String doc, int page, int startIncl, int endIncl, String quote, int score) {

        @Override
        public String toString() {
            return "%s p%d [%d,%d] %s".formatted(doc, page, startIncl, endIncl, quote);
        }
    }

    /** 一份已索引的文档：逐页保留 NormalizedText（为了能换算回原文偏移） */
    private record Doc(String name, List<NormalizedText> pages) {
    }

    private final List<Doc> docs = new ArrayList<>();

    private DocSearcher() {
    }

    /** 扫描目录（含子目录）建立索引；解析失败的文件跳过并打印原因 */
    public static DocSearcher index(Path dir) throws IOException {
        DocSearcher s = new DocSearcher();
        List<Path> pdfs;
        try (Stream<Path> st = Files.walk(dir, 4)) {
            pdfs = st.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(Path::toString))
                    .collect(Collectors.toList());
        }
        for (Path pdf : pdfs) {
            String name = dir.relativize(pdf).toString().replace('\\', '/');
            try {
                ParseResult parsed = PdfParser.parse(pdf);
                List<NormalizedText> pages = new ArrayList<>(parsed.pageCount());
                for (PageText p : parsed.pages()) {
                    pages.add(TextNormalizer.normalize(p.text()));
                }
                s.docs.add(new Doc(name, pages));
            } catch (Exception e) {
                System.err.println("[skip] " + name + " → " + e.getMessage());
            }
        }
        return s;
    }

    /**
     * 只索引指定的几份文档（按目录相对名）。
     * <p>用于"只关心某一对文件"的场景（如变更审查）：整目录索引是检索工具的需要，
     * 而变更审查只需要主合同与补充协议两份——少解析几十份 PDF，也避免把无关文档带进候选。
     * <p>文件不存在时抛 {@link java.io.FileNotFoundException}，调用方负责先检查或捕获。
     */
    public static DocSearcher index(Path dir, List<String> names) throws IOException {
        DocSearcher s = new DocSearcher();
        for (String name : names) {
            Path pdf = dir.resolve(name);
            if (!Files.isRegularFile(pdf)) {
                throw new java.io.FileNotFoundException("找不到文档: " + pdf);
            }
            ParseResult parsed = PdfParser.parse(pdf);
            List<NormalizedText> pages = new ArrayList<>(parsed.pageCount());
            for (PageText p : parsed.pages()) {
                pages.add(TextNormalizer.normalize(p.text()));
            }
            s.docs.add(new Doc(name, pages));
        }
        return s;
    }

    /** 全库检索；query 里空格分隔多个词时取"同时包含"（AND） */
    public List<Hit> search(String query, int limit) {
        return search(query, null, limit);
    }

    /** 只在某份文档内检索；doc 传 null 表示全库 */
    public List<Hit> search(String query, String doc, int limit) {
        List<String> terms = splitTerms(query);
        if (terms.isEmpty()) {
            return List.of();
        }
        List<Hit> hits = new ArrayList<>();
        for (Doc d : docs) {
            if (doc != null && !d.name().equals(doc)) {
                continue;
            }
            for (int i = 0; i < d.pages().size(); i++) {
                hits.addAll(searchPage(d.name(), i + 1, d.pages().get(i), terms));
            }
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed());
        return hits.size() <= limit ? hits : hits.subList(0, limit);
    }

    /**
     * 配对检索：同一个主题，在两个文档里各找一遍。
     * <p>L5（矛盾调查）要的输入就是这个形状——主合同怎么说、补充协议怎么说，
     * 两边都带页码和偏移，再交给模型判断"是否打架"。
     * <p>两侧各限条数，避免一边命中太多、把另一边挤出结果。
     */
    public PairHits searchPair(String query, String docA, String docB, int limitPerSide) {
        return new PairHits(docA, search(query, docA, limitPerSide),
                docB, search(query, docB, limitPerSide));
    }

    /** 配对检索结果：两侧各自的命中 */
    public record PairHits(String docA, List<Hit> a, String docB, List<Hit> b) {

        /** 两边都没有 → 这个主题在配对里不存在 */
        public boolean bothEmpty() {
            return a.isEmpty() && b.isEmpty();
        }

        /** 只有一边有 → 可能是"新增约定"，也可能是"漏检"，要模型判 */
        public boolean oneSided() {
            return a.isEmpty() ^ b.isEmpty();
        }
    }

    /** 全库词频（不区分文档） */
    public int count(String term) {        if (term == null || term.isBlank()) {
            return 0;
        }
        int n = 0;
        for (Doc d : docs) {
            for (NormalizedText nt : d.pages()) {
                String t = nt.normText();
                int from = 0;
                while (true) {
                    int i = t.indexOf(term, from);
                    if (i < 0) {
                        break;
                    }
                    n++;
                    from = i + Math.max(1, term.length());
                }
            }
        }
        return n;
    }

    /** 已索引的文档名 */
    public List<String> docs() {
        return docs.stream().map(Doc::name).toList();
    }

    // ---------- 内部：按句子切分并匹配 ----------

    /**
     * 在一页里找命中。
     * <p>切句边界与抽取层 {@code SegmentLocator} 保持一致：只认 {@code 。；！？}，
     * <b>不认换行</b>——PDF 的 {@code \n} 是排版换行，一句话常被切成两三行，
     * 认它会把"跨行的条款"检索成两截。
     * <p>但表格区常常整段没有标点，切出来会是一大坨。所以加一道兜底：
     * 若切出的段落超过 {@link #MAX_SENTENCE} 字，再按换行细分成子句。
     */
    private static List<Hit> searchPage(String doc, int pageNo, NormalizedText nt, List<String> terms) {
        String norm = nt.normText();
        List<Hit> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= norm.length(); i++) {
            boolean end = i == norm.length() || SegmentLocator.isTerminator(norm, i);
            if (!end) {
                continue;
            }
            if (i > start) {
                emit(doc, pageNo, nt, norm, start, i, terms, out);
            }
            start = i + 1;
        }
        return out;
    }

    /** 段落过长（表格区没有标点）时，按换行细分成子句，避免返回一大坨 */
    private static void emit(String doc, int pageNo, NormalizedText nt, String norm,
                             int from, int to, List<String> terms, List<Hit> out) {
        if (to - from <= MAX_SENTENCE) {
            addHit(doc, pageNo, nt, norm, from, to, terms, out);
            return;
        }
        int s = from;
        for (int k = from; k <= to; k++) {
            if (k == to || norm.charAt(k) == '\n') {
                if (k > s) {
                    addHit(doc, pageNo, nt, norm, s, k, terms, out);
                }
                s = k + 1;
            }
        }
    }

    /**
     * 命中就记一条。
     * <p><b>quote 不做 strip</b>：它必须与 {@code [startIncl, endIncl]} 精确对应，
     * 否则下游拿偏移去核对时会因为首尾空白对不上。
     */
    private static void addHit(String doc, int pageNo, NormalizedText nt, String norm,
                               int from, int to, List<String> terms, List<Hit> out) {
        int score = score(stripBlanks(norm.substring(from, to)), terms);
        if (score <= 0) {
            return;
        }
        int ts = nt.startIncl(from);
        int te = nt.endIncl(to);
        String quote = nt.text().substring(ts, te + 1);
        out.add(new Hit(doc, pageNo, ts, te, quote, score));
    }



    /**
     * 所有词都出现才算命中；分数 = 命中词长之和。
     * <p>两侧都先抹掉空白再比：PDF 会把词拆成 "合 同 金 额"，
     * 直接 contains 会 0 命中，而且不同文档行为不一致。
     */
    private static int score(String sentence, List<String> terms) {
        int total = 0;
        for (String term : terms) {
            String needle = stripBlanks(term);
            if (needle.isEmpty() || !sentence.contains(needle)) {
                return 0;
            }
            total += needle.length();
        }
        return total;
    }

    private static String stripBlanks(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r' && c != '\u00A0' && c != '\u3000') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static List<String> splitTerms(String query) {
        List<String> out = new ArrayList<>();
        if (query == null) {
            return out;
        }
        for (String part : query.split("\\s+")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** 便于调试：一份文档的页数 */
    public Map<String, Integer> stats() {
        Map<String, Integer> m = new LinkedHashMap<>();
        docs.forEach(d -> m.put(d.name(), d.pages().size()));
        return m;
    }
}
