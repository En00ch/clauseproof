package com.enoch.docproof.tools;

import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.PdfParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 报告级校验：把报告里写出来的每一条证据，拿回 PDF 原文核对一遍。
 *
 * <p><b>为什么需要它</b>：可验证性是这个项目的核心卖点，但在此之前它只是
 * <b>生成时的保证</b>（ClaimCheck 在抽取阶段校验过）。报告一旦改版式、
 * 拼接字符串或换了切片口径，偏移就可能悄悄错位——而<b>没有任何东西会发现</b>。
 *
 * <p>这个工具把"可验证"变成一条能跑的测试：
 * <ol>
 *   <li>带偏移的证据：按 [startIncl, endIncl] 回原文切出，逐字比对</li>
 *   <li>只有页码的证据（字段抽取）：在那一页里找这句话，判断"能定位"还是"找不到"</li>
 * </ol>
 *
 * <p><b>区间口径</b>：{@code Hit.endIncl} 是<b>闭区间</b>——
 * {@code DocSearcher.addHit} 里写的是 {@code text.substring(ts, te + 1)}，
 * 所以这里也必须按 {@code te + 1} 切，否则永远少一个字。
 *
 * <p>用法：{@code ReportVerifyMain <报告.html> <对应pdf>}
 */
public final class ReportVerifyMain {

    /** 带偏移的证据：<div class="q">p2 [626,656] …</div> */
    private static final Pattern OFFSET_EVIDENCE = Pattern.compile(
            "<div class=\"q\">p(\\d+)\\s*\\[(\\d+),(\\d+)\\]\\s?(.*?)</div>", Pattern.DOTALL);

    /** 只有页码的证据：<td class="q">p4 &nbsp;…</td> */
    private static final Pattern PAGE_EVIDENCE = Pattern.compile(
            "<td class=\"q\">p(\\d+)\\s*(?:&nbsp;)?\\s*(.*?)</td>", Pattern.DOTALL);

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: ReportVerifyMain <报告.html> <对应pdf>");
            return;
        }
        Path report = Path.of(args[0]);
        Path pdf = Path.of(args[1]);
        if (!Files.isRegularFile(report) || !Files.isRegularFile(pdf)) {
            System.out.println("找不到文件");
            return;
        }

        String html = Files.readString(report, StandardCharsets.UTF_8);
        ParseResult parsed = PdfParser.parse(pdf);

        int offsetTotal = 0;
        int offsetOk = 0;
        int whitespaceOnly = 0;
        int clipped = 0;
        List<String> offsetFail = new ArrayList<>();
        Matcher m = OFFSET_EVIDENCE.matcher(html);
        while (m.find()) {
            offsetTotal++;
            int page = Integer.parseInt(m.group(1));
            int start = Integer.parseInt(m.group(2));
            int end = Integer.parseInt(m.group(3));
            String shown = unescape(m.group(4)).strip();
            String text = pageText(parsed, page);
            if (text == null) {
                offsetFail.add("p" + page + " 页码越界");
                continue;
            }
            if (end + 1 > text.length()) {
                offsetFail.add("p" + page + " [" + start + "," + end + "] 超出页长 " + text.length());
                continue;
            }
            String actual = text.substring(start, end + 1).strip();
            // 报告渲染时会用 clip() 把长引文截断并加 "…"：位置没错，只是显示不下。
            boolean truncated = shown.endsWith("…") || shown.endsWith("...");
            String shownBare = truncated ? shown.replaceAll("(\\.\\.\\.|…)$", "").strip() : shown;
            boolean prefixHit = truncated && squash(actual).startsWith(squash(shownBare));
            if (prefixHit) {
                offsetOk++;
                clipped++;
            } else if (actual.equals(shown)) {
                offsetOk++;
            } else if (squash(actual).equals(squash(shown))) {
                // PDF 的换行在报告里渲染成空格——位置和文字都对，只是空白形态不同。
                // 这不算失败：报告是 HTML，换行符本来就无法原样显示。
                offsetOk++;
                whitespaceOnly++;
            } else {
                offsetFail.add("p" + page + " [" + start + "," + end + "]\n      报告: " + clip(shown)
                        + "\n      原文: " + clip(actual));
            }
        }

        int pageTotal = 0;
        int pageOk = 0;
        List<String> pageFail = new ArrayList<>();
        Matcher pm = PAGE_EVIDENCE.matcher(html);
        while (pm.find()) {
            pageTotal++;
            int page = Integer.parseInt(pm.group(1));
            String shown = unescape(pm.group(2)).strip();
            String text = pageText(parsed, page);
            if (text == null) {
                pageFail.add("p" + page + " 页码越界");
                continue;
            }
            // 字段证据同样会被 clip() 截断：去掉省略号再判断"是否包含"
            String shownBare = shown.replaceAll("(\\.\\.\\.|…)$", "").strip();
            String compactShown = squash(shownBare);
            if (compactShown.isEmpty() || squash(text).contains(compactShown)) {
                pageOk++;
            } else {
                pageFail.add("p" + page + "\n      报告: " + clip(shown));
            }
        }

        System.out.printf("报告: %s%nPDF : %s%n%n", report.getFileName(), pdf.getFileName());
        if (offsetTotal == 0 && pageTotal == 0) {
            System.out.println("报告里没有找到任何证据（不是通过当前模板生成的？）");
            return;
        }
        if (offsetTotal > 0) {
            System.out.printf("带偏移的证据: %d 条，可回原文 %d 条（%s）｜仅空白差异 %d、被截断 %d%n",
                    offsetTotal, offsetOk, rate(offsetOk, offsetTotal), whitespaceOnly, clipped);
            if (!offsetFail.isEmpty()) {
                System.out.println("  ✗ 不命中：");
                offsetFail.forEach(f -> System.out.println("    " + f));
            }
        }
        if (pageTotal > 0) {
            System.out.printf("只有页码的证据: %d 条，该页能找到 %d 条（%s）%n",
                    pageTotal, pageOk, rate(pageOk, pageTotal));
            if (!pageFail.isEmpty()) {
                System.out.println("  ✗ 找不到：");
                pageFail.forEach(f -> System.out.println("    " + f));
            }
        }
        boolean pass = offsetFail.isEmpty() && pageFail.isEmpty();
        System.out.println();
        System.out.println(pass ? "结论：报告里的证据全部可回到原文 ✓"
                : "结论：有证据对不上原文 ✗（改版式或切片口径后要查这里）");
    }

    /**
     * 取第 page 页的最终文本。
     * <p>坐标基准就是 {@link PageText#text()}——所有 start/end 都是它的下标，
     * 所以这里直接 substring 就是"回原文"。
     */
    private static String pageText(ParseResult parsed, int page) {
        List<PageText> pages = parsed.pages();
        if (page < 1 || page > pages.size()) {
            return null;
        }
        return pages.get(page - 1).text();
    }

    private static String rate(int ok, int total) {
        return total == 0 ? "-" : String.format("%.0f%%", ok * 100.0 / total);
    }

    private static String squash(String s) {
        return s.replaceAll("[\\s\\u00a0\\u3000]", "");
    }

    private static String unescape(String s) {
        return s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&");
    }

    private static String clip(String s) {
        String t = s.replace("\n", "⏎");
        return t.length() <= 90 ? t : t.substring(0, 90) + "…";
    }
}
