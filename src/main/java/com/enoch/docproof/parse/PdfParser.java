package com.enoch.docproof.parse;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * L1 解析：PDF → 逐页文本。
 * <p>
 * 视频：<b>不产出任何业务语义</b>，只产出"可按字符定位的文本"。
 * <p>
 * 三步：抽文本 → 清洗控制字符 → 剔除重复的页眉页脚。
 * <p>
 * 注意：这里剔除的页眉页脚会改变文本，所以必须在"定稿"之前做——
 * 一旦 page.text 入库、偏移算好，再改就全废了。
 */
public final class PdfParser {

    /** 只有前/后 N 行参与页眉页脚检测 */
    private static final int HEAD_SCAN_LINES = 2;
    /** ≥80% 页面重复 → 高置信，直接删 */
    private static final double REMOVE_RATIO = 0.8;
    /** 40%–80% → 疑似，不删，只记 warning */
    private static final double SUSPECT_RATIO = 0.4;
    /** 少于 3 页不做页眉页脚剔除（1–2 页里"重复"没有统计意义） */
    private static final int MIN_PAGES_FOR_HEADER = 3;
    /** 页眉页脚一般很短，超过这个长度不认为是页眉 */
    private static final int MAX_HEADER_LEN = 60;

    private PdfParser() {
    }

    public static ParseResult parse(Path file) throws IOException {
        long t0 = System.nanoTime();
        List<ParseResult.Warning> warnings = new ArrayList<>();

        try (PDDocument doc = Loader.loadPDF(file.toFile())) {
            int pageCount = doc.getNumberOfPages();
            List<String> raw = new ArrayList<>(pageCount);

            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            // 取文本方式可切换：默认沿用 PDFBox 分块输出，设 -Ddocproof.layout=position
            // 改用坐标重建（表格页更整洁），便于对比后再决定是否切换默认值。
            String layout = System.getProperty("docproof.layout", "stripper");
            boolean byPosition = "position".equalsIgnoreCase(layout);
            boolean byLattice = "lattice".equalsIgnoreCase(layout);

            for (int p = 1; p <= pageCount; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String text;
                try {
                    if (byLattice) {
                        text = PositionTextBuilder.pageTextLattice(doc, p);
                    } else if (byPosition) {
                        text = PositionTextBuilder.pageText(doc, p);
                    } else {
                        text = stripper.getText(doc);
                    }
                } catch (Exception e) {
                    warnings.add(new ParseResult.Warning(
                            p, ParseResult.Warning.EXTRACT_FAILED, e.getMessage()));
                    text = "";
                }
                text = cleanControls(text);
                if (text.isBlank()) {
                    warnings.add(new ParseResult.Warning(
                            p, ParseResult.Warning.NO_TEXT_LAYER, "该页未提取到文本"));
                }
                raw.add(text);
            }

            HeaderScan scan = scanHeaders(raw);
            Set<String> repeated = scan.autoRemove();
            int removed = 0;
            int rawEmpty = 0;
            List<PageText> pages = new ArrayList<>(pageCount);
            for (int i = 0; i < raw.size(); i++) {
                String rawText = raw.get(i);
                if (rawText.isBlank()) {
                    rawEmpty++;
                }
                String[] lines = rawText.split("\n", -1);
                List<String> kept = new ArrayList<>(lines.length);
                for (String line : lines) {
                    if (!repeated.isEmpty() && repeated.contains(lineKey(line))) {
                        removed++;
                        continue;
                    }
                    kept.add(line);
                }
                String finalText = String.join("\n", kept).strip();
                if (finalText.isBlank() && !rawText.isBlank()) {
                    warnings.add(new ParseResult.Warning(
                            i + 1, ParseResult.Warning.BLANK_AFTER_HEADER,
                            "该页剔除页眉后为空（原本只有页码）"));
                }
                pages.add(new PageText(i + 1, finalText));
            }

            if (removed > 0) {
                warnings.add(new ParseResult.Warning(
                        0, ParseResult.Warning.HEADER_REMOVED, "剔除页眉页脚 " + removed + " 行"));
            }
            // 40%–80% 的疑似页眉：不删，留痕
            scan.suspects().forEach((key, count) -> warnings.add(new ParseResult.Warning(
                    0, ParseResult.Warning.SUSPECT_HEADER,
                    "疑似页眉未处理（" + count + "/" + pageCount + " 页）：" + preview(key))));
            return new ParseResult(pages, warnings, removed, rawEmpty, elapsedMs(t0));

        } catch (InvalidPasswordException e) {
            warnings.add(new ParseResult.Warning(
                    0, ParseResult.Warning.ENCRYPTED, "文件加密，无法解析"));
            return new ParseResult(List.of(), warnings, 0, 0, elapsedMs(t0));
        }
    }

    /**
     * 清洗控制字符。
     * <p>硬规矩（§15.1.10）：{@code \u0000} 必须在这里清掉——
     * 放到入库阶段清会改变长度，偏移全错；不清则 PostgreSQL 直接报错。
     */
    private static String cleanControls(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r') {
                // \r\n 的 \r 丢弃；孤立的 \r 当换行
                if (i + 1 < s.length() && s.charAt(i + 1) == '\n') {
                    continue;
                }
                sb.append('\n');
                continue;
            }
            if (c == '\n' || c == '\t') {
                sb.append(c);
                continue;
            }
            // 其余 C0 控制字符、DEL、BOM 一律丢弃
            if (c < 0x20 || c == 0x7F || c == '\uFEFF') {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 扫描页眉页脚，分两档（<b>不是一刀切</b>）：
     * <ul>
     *   <li><b>≥80%</b> 页面重复 → 高置信，自动删除</li>
     *   <li><b>40%–80%</b> → 疑似，<b>不删</b>，只记 {@code SUSPECT_HEADER} 给人看</li>
     * </ul>
     * 阈值都是 {@code max(3, ceil(页数 × 比例))}——少于 3 页没有统计意义。
     *
     * <p>为什么不用单阈值：0.6 这个数是拍脑袋定的，实测 36 份样本里
     * 真页眉是 83%–100%、偶然重复是 ≤33%，<b>中间是空的</b>，
     * 所以 0.6 在样本上根本没被考验过。分两档后，模棱两可的会留痕而不是被悄悄删掉。
     */
    private static HeaderScan scanHeaders(List<String> raw) {
        int n = raw.size();
        if (n < MIN_PAGES_FOR_HEADER) {
            return new HeaderScan(Set.of(), Map.of());
        }
        Map<String, Integer> counter = new HashMap<>();
        for (String text : raw) {
            String[] lines = text.split("\n", -1);
            int last = lines.length - 1;
            Set<String> seenThisPage = new HashSet<>();
            for (int i = 0; i < lines.length; i++) {
                boolean inZone = i < HEAD_SCAN_LINES || i > last - HEAD_SCAN_LINES;
                if (!inZone) {
                    continue;
                }
                String rawLine = lines[i].trim();
                if (rawLine.isEmpty() || rawLine.length() > MAX_HEADER_LEN) {
                    continue;
                }
                String key = lineKey(rawLine);
                if (seenThisPage.add(key)) {
                    counter.merge(key, 1, Integer::sum);
                }
            }
        }

        int removeThr = Math.max(MIN_PAGES_FOR_HEADER, (int) Math.ceil(n * REMOVE_RATIO));
        int suspectThr = Math.max(MIN_PAGES_FOR_HEADER, (int) Math.ceil(n * SUSPECT_RATIO));

        Set<String> autoRemove = new LinkedHashSet<>();
        Map<String, Integer> suspects = new LinkedHashMap<>();
        counter.entrySet().stream()
                .sorted((a, b) -> b.getValue() - a.getValue())
                .forEach(e -> {
                    if (e.getValue() >= removeThr) {
                        autoRemove.add(e.getKey());
                    } else if (e.getValue() >= suspectThr) {
                        suspects.put(e.getKey(), e.getValue());
                    }
                });
        return new HeaderScan(autoRemove, suspects);
    }

    /** 页眉扫描结果：确定要删的 + 疑似但不动它的 */
    record HeaderScan(Set<String> autoRemove, Map<String, Integer> suspects) {
    }

    private static String preview(String s) {
        return s.length() <= 30 ? s : s.substring(0, 30) + "…";
    }

    private static long elapsedMs(long t0) {
        return (System.nanoTime() - t0) / 1_000_000L;
    }

    /**
     * 页眉页脚比对用的归一化键：<b>把数字抹平</b>。
     * <p>
     * 真实页眉长这样：
     * <pre>
     * 第 1 页 共 25 页
     * 第 2 页 共 25 页
     * </pre>
     * 逐字比对永远匹配不上。抹平后都变成 {@code "第 # 页 共 # 页"}，才能跨页统计。
     */
    static String lineKey(String line) {
        return line.trim().replaceAll("\\d+", "#");
    }
}
