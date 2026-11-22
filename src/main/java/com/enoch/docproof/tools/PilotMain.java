package com.enoch.docproof.tools;

import com.enoch.docproof.classify.DocTypeClassifier;
import com.enoch.docproof.classify.DocTypeClassifier.Classification;
import com.enoch.docproof.extract.ValueSplitter;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.locate.SegmentLocator;
import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.parse.Segment;
import com.enoch.docproof.parse.TextNormalizer;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 试点：<b>一份文档只调一次模型</b>，把所有字段的候选片段一起给它。
 * <p>和现有实现的区别：
 * <ul>
 *   <li>不再有 {@code needEscalate}（"≥2 个值才问模型"）</li>
 *   <li>不再有 {@code pickBest}（"我们的启发式挑哪个窗口"）</li>
 *   <li>跨页：窗口贴到页尾时，自动把下一页开头接上</li>
 * </ul>
 * <p>用法：{@code PilotMain <目录> [expected.csv]}
 */
public final class PilotMain {

    private static final String[] SCHEMAS = {"contract.yaml", "trade-notice.yaml"};
    private static final int MAX_WINDOWS_PER_FIELD = 5;
    private static final int FIELDS_PER_CALL = 3;
    private static final int CROSS_PAGE_CHARS = 250;

    private static final String SYSTEM = """
            你是严谨的合同条款抽取器。只输出 JSON，不输出任何解释性文字。
            你给出的 quote 必须是从候选片段中逐字复制的一段话。
            """;

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args.length > 0 ? args[0] : "samples");
        Path expected = args.length > 1 ? Path.of(args[1]) : null;

        List<DocSchema> schemas = new ArrayList<>();
        for (String n : SCHEMAS) {
            schemas.add(SchemaLoader.loadResource(n));
        }
        LlmClient llm = LlmClient.fromConfig();

        List<Path> pdfs;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            pdfs = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted(Comparator.comparing(Path::toString))
                    .collect(Collectors.toList());
        }

        Map<String, String> predicted = new LinkedHashMap<>();
        Counters counters = new Counters();

        for (Path pdf : pdfs) {
            String docId = dir.relativize(pdf).toString().replace('\\', '/');
            ParseResult parsed = PdfParser.parse(pdf);
            List<NormalizedText> pages = new ArrayList<>();
            StringBuilder whole = new StringBuilder();
            for (PageText p : parsed.pages()) {
                NormalizedText nt = TextNormalizer.normalize(p.text());
                pages.add(nt);
                whole.append(nt.normText()).append('\n');
            }
            Classification type = DocTypeClassifier.classify(schemas, whole.toString());
            DocSchema schema = schemas.stream()
                    .filter(s -> s.docType().equals(type.docType())).findFirst().orElse(null);
            if (schema == null) {
                System.out.println(docId + " → UNKNOWN，跳过");
                continue;
            }

            // 每个字段准备候选片段
            Map<String, DocSchema.FieldDef> defs = new LinkedHashMap<>();
            Map<String, List<String>> windowsByField = new LinkedHashMap<>();
            for (DocSchema.FieldDef def : schema.fields()) {
                if (!def.ruleBased()) {
                    continue;
                }
                List<String> wins = windows(pages, def);
                if (!wins.isEmpty()) {
                    defs.put(def.name(), def);
                    windowsByField.put(def.name(), wins);
                }
            }
            if (defs.isEmpty()) {
                continue;
            }

            // 字段分组调用：一组 ≤FIELDS_PER_CALL 个，避免一次性输出太长被截断
            List<Map.Entry<String, DocSchema.FieldDef>> entries = new ArrayList<>(defs.entrySet());
            for (int from = 0; from < entries.size(); from += FIELDS_PER_CALL) {
                int to = Math.min(from + FIELDS_PER_CALL, entries.size());
                Map<String, DocSchema.FieldDef> chunk = new LinkedHashMap<>();
                Map<String, List<String>> chunkWindows = new LinkedHashMap<>();
                for (Map.Entry<String, DocSchema.FieldDef> e : entries.subList(from, to)) {
                    chunk.put(e.getKey(), e.getValue());
                    chunkWindows.put(e.getKey(), windowsByField.get(e.getKey()));
                }
                // 先按组调用；失败（多为输出被截断）则退回"一次一个字段"，仍失败才标 ERROR
                String content = callOnce(llm, docId, chunk, chunkWindows, counters);
                if (content == null) {
                    System.out.println(docId + " → 组调用失败，改为逐字段重试");
                    for (Map.Entry<String, DocSchema.FieldDef> one : chunk.entrySet()) {
                        Map<String, DocSchema.FieldDef> single = new LinkedHashMap<>();
                        Map<String, List<String>> singleWin = new LinkedHashMap<>();
                        single.put(one.getKey(), one.getValue());
                        singleWin.put(one.getKey(), chunkWindows.get(one.getKey()));
                        String c1 = callOnce(llm, docId, single, singleWin, counters);
                        if (c1 == null) {
                            predicted.put(docId + "|" + one.getKey(), "ERROR");
                            System.out.printf("  %-16s %-8s → ERROR 调用失败%n", docId, one.getKey());
                        } else {
                            handleChunk(docId, single, singleWin, c1, predicted);
                        }
                    }
                    continue;
                }
                if (Boolean.getBoolean("pilot.raw")) {
                    System.err.println("[raw] " + docId + " :: " + content);
                }
                handleChunk(docId, chunk, chunkWindows, content, predicted);
            }
        }

        System.out.printf("%n调用 %d 次 / %d tokens / %.1f 秒%n",
                counters.calls, counters.tokens, counters.ms / 1000.0);

        if (expected != null) {
            compare(expected, predicted);
        }
    }

    /** 计数器（调用次数/tokens/耗时） */
    private static final class Counters {
        int calls;
        long tokens;
        long ms;
    }

    /** 调用一次；失败返回 null（不抛） */
    private static String callOnce(LlmClient llm, String docId,
                                   Map<String, DocSchema.FieldDef> defs,
                                   Map<String, List<String>> windows, Counters c) {
        try {
            long t0 = System.nanoTime();
            LlmClient.Reply reply = llm.chat(SYSTEM, buildPrompt(defs, windows), true);
            c.ms += (System.nanoTime() - t0) / 1_000_000L;
            c.calls++;
            c.tokens += reply.totalTokens();
            return reply.content();
        } catch (Exception e) {
            System.out.printf("  [call-fail] %s: %s%n", docId, e.getMessage());
            return null;
        }
    }

    /** 处理一组字段的模型返回 */
    private static void handleChunk(String docId, Map<String, DocSchema.FieldDef> defs,
                                    Map<String, List<String>> windowsByField,
                                    String content, Map<String, String> predicted) {
            for (Map.Entry<String, DocSchema.FieldDef> e : defs.entrySet()) {
                String field = e.getKey();
                DocSchema.FieldDef def = e.getValue();
                String sub = subObject(content, field);
                if (sub == null) {
                    System.out.printf("  %-16s %-8s → 模型没给这个字段%n", docId, field);
                    continue;
                }
                boolean found = bool(sub, "found");
                String value = str(sub, "value");
                String quote = str(sub, "quote");
                String reason = str(sub, "reason");

                if (!found || value == null || value.isBlank()) {
                    System.out.printf("  %-16s %-8s → NOT_FOUND  %s%n", docId, field, nz(reason));
                    predicted.put(docId + "|" + field, "ABSENT");
                    continue;
                }
                List<String> all = windowsByField.get(field);
                boolean verified = quote != null && !quote.isEmpty()
                        && all.stream().anyMatch(w -> w.contains(quote));
                if (!verified) {
                    System.out.printf("  %-16s %-8s → UNVERIFIED quote=%s%n",
                            docId, field, trunc(quote, 60));
                    predicted.put(docId + "|" + field, "UNVERIFIED");
                    continue;
                }
                List<String> tokensList = splitTokens(value);
                ValueSplitter.Split sp = ValueSplitter.split(def.type(), tokensList,
                        String.join("\n", all));
                List<String> written = postProcess(def, sp.written());
                String finalValue = String.join(",", written);
                predicted.put(docId + "|" + field,
                        written.isEmpty() ? "ABSENT" : finalValue);
                System.out.printf("  %-16s %-8s → %-22s quote=%s%n",
                        docId, field, finalValue, trunc(quote, 50));
            }
    }

    // ---------- 候选窗口 ----------

    private static List<String> windows(List<NormalizedText> pages, DocSchema.FieldDef def) {
        record Scored(String text, int score) {
        }
        List<Scored> scored = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            List<Segment> segs = SegmentLocator.locate(pages.get(i), i + 1,
                    def.keywords(), def.expandList());
            for (Segment seg : segs) {
                String text = seg.original();
                // 贴到页尾 → 接上下一页开头（解决跨页条款被切断）
                if (seg.normEnd() >= pages.get(i).normText().length() - 1 && i + 1 < pages.size()) {
                    String next = pages.get(i + 1).normText();
                    text = text + "\n……\n" + next.substring(0, Math.min(CROSS_PAGE_CHARS, next.length()));
                }
                int score = 0;
                for (String kw : def.keywords()) {
                    if (kw != null && text.contains(kw)) {
                        score += kw.length();
                    }
                }
                scored.add(new Scored(text, score));
            }
        }
        scored.sort(Comparator.comparingInt(Scored::score).reversed());
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (Scored s : scored) {
            String t = s.text().strip();
            if (t.isEmpty() || !seen.add(t)) {
                continue;
            }
            out.add(t);
            if (out.size() >= MAX_WINDOWS_PER_FIELD) {
                break;
            }
        }
        return out;
    }

    // ---------- prompt ----------

    private static String buildPrompt(Map<String, DocSchema.FieldDef> defs,
                                      Map<String, List<String>> windows) {
        StringBuilder sb = new StringBuilder();
        sb.append("你在从一份合同的若干候选片段中抽取多个字段。\n\n【字段定义与候选片段】\n");
        for (Map.Entry<String, DocSchema.FieldDef> e : defs.entrySet()) {
            String name = e.getKey();
            DocSchema.FieldDef def = e.getValue();
            sb.append("\n### ").append(name).append("  (").append(def.type()).append(")\n");
            sb.append("语义: ").append(def.semantics()).append('\n');
            List<String> ws = windows.get(name);
            for (int i = 0; i < ws.size(); i++) {
                sb.append("[").append(name).append("-").append(i + 1).append("]\n")
                        .append(ws.get(i)).append('\n');
            }
        }
        sb.append("""

                【要求】
                1. 只输出一个 JSON 对象，key 是字段名，value 是该字段的对象
                2. 每个字段对象格式: {"found":true,"value":"...","quote":"...","reason":"..."}
                3. value 归一化：百分比用小数（35% → 0.35），多个值用英文逗号分隔
                4. quote 必须逐字来自该字段对应的候选片段，不能改写、拼接或加省略号
                5. 候选片段里没有该字段时: {"found":false,"value":"","quote":"","reason":"..."}
                7. reason 不超过 40 个字，不要复述原文
                6. 不同字段的百分比不要混用：付款比例的不要放进违约金

                【输出格式示例】
                {"payment":{"found":true,"value":"0.30,0.70","quote":"...","reason":"..."},
                 "penalty":{"found":false,"value":"","quote":"","reason":"..."}}
                """);
        return sb.toString();
    }

    // ---------- JSON 抠字段 ----------

    /** 从 {"a":{...},"b":{...}} 里取出 key 对应的子对象文本 */
    private static String subObject(String json, String key) {
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) {
            return null;
        }
        int start = json.indexOf('{', k);
        if (start < 0) {
            return null;
        }
        int depth = 0;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') {
                i++;
                while (i < json.length() && json.charAt(i) != '"') {
                    if (json.charAt(i) == '\\') {
                        i++;
                    }
                    i++;
                }
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return json.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static boolean bool(String json, String key) {
        String v = raw(json, key);
        return v != null && v.startsWith("true");
    }

    private static String str(String json, String key) {
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) {
            return null;
        }
        int i = json.indexOf(':', k);
        if (i < 0) {
            return null;
        }
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= json.length() || json.charAt(i) != '"') {
            return null;
        }
        i++;
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\' && i < json.length()) {
                char e = json.charAt(i++);
                switch (e) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    default -> sb.append(e);
                }
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static String raw(String json, String key) {
        int k = json.indexOf("\"" + key + "\"");
        if (k < 0) {
            return null;
        }
        int i = json.indexOf(':', k) + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        return json.substring(i, Math.min(json.length(), i + 8));
    }

    // ---------- 后处理 ----------

    /** 连续重复折叠 + 单值字段取最大（与主链路保持一致） */
    private static List<String> postProcess(DocSchema.FieldDef def, List<String> values) {
        List<String> collapsed = new ArrayList<>();
        for (String v : values) {
            if (!collapsed.isEmpty() && collapsed.get(collapsed.size() - 1).equals(v)) {
                continue;
            }
            collapsed.add(v);
        }
        String type = def.type() == null ? "" : def.type().trim().toLowerCase();
        if (collapsed.size() > 1 && !type.startsWith("list")
                && (type.contains("percent") || type.contains("decimal"))) {
            String best = null;
            BigDecimal bestVal = null;
            for (String v : collapsed) {
                try {
                    BigDecimal d = new BigDecimal(v.replace(",", ""));
                    if (bestVal == null || d.compareTo(bestVal) > 0) {
                        bestVal = d;
                        best = v;
                    }
                } catch (NumberFormatException ignored) {
                    // 跳过非数值
                }
            }
            return best == null ? collapsed : List.of(best);
        }
        return collapsed;
    }

    private static List<String> splitTokens(String value) {
        List<String> out = new ArrayList<>();
        for (String p : value.replace("，", ",").split(",")) {
            String t = p.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    private static String trunc(String s, int n) {
        if (s == null) {
            return "(null)";
        }
        String t = s.replace("\n", " ");
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    private static String nz(String s) {
        return s == null ? "" : trunc(s, 60);
    }

    // ---------- 与标注对比 ----------

    private static void compare(Path expected, Map<String, String> predicted) throws IOException {
        int total = 0;
        int hit = 0;
        try (var r = Files.newBufferedReader(expected, java.nio.charset.StandardCharsets.UTF_8)) {
            String header = r.readLine();
            if (header == null) {
                return;
            }
            List<String> cols = parseLine(header.replace("\uFEFF", ""));
            int iDoc = cols.indexOf("doc");
            int iField = cols.indexOf("field");
            int iExp = cols.indexOf("expected");
            int iBasis = cols.indexOf("basis");
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> c = parseLine(line);
                if (c.size() <= Math.max(iExp, Math.max(iDoc, iField))) {
                    continue;
                }
                String basis = c.get(iBasis).trim();
                if (basis.isEmpty() || basis.equalsIgnoreCase("PENDING")) {
                    continue;
                }
                String key = c.get(iDoc).trim() + "|" + c.get(iField).trim();
                String exp = c.get(iExp).trim();
                if (!predicted.containsKey(key)) {
                    continue;
                }
                total++;
                String got = predicted.get(key);
                boolean pass = "ABSENT".equalsIgnoreCase(exp)
                        ? "ABSENT".equals(got)
                        : sameValues(exp, got);
                if (pass) {
                    hit++;
                } else {
                    System.out.printf("  ✗ %-34s 期望=%-20s 实际=%s%n", key, exp, got);
                }
            }
        }
        System.out.printf("%n试点命中: %d / %d%n", hit, total);
    }

    private static boolean sameValues(String exp, String got) {
        List<String> a = splitTokens(exp);
        List<String> b = splitTokens(got);
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            try {
                if (new BigDecimal(a.get(i)).compareTo(new BigDecimal(b.get(i))) != 0) {
                    return false;
                }
            } catch (NumberFormatException e) {
                if (!a.get(i).equals(b.get(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<String> parseLine(String line) {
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
        return out;
    }
}
