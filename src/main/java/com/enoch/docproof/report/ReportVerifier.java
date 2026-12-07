package com.enoch.docproof.report;

import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PageText;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 报告级证据校验：把报告里写出来的每条证据，拿回 PDF 原文核对。
 *
 * <p><b>为什么必须自动跑</b>：可验证性是本项目的核心承诺，但它此前只是
 * 生成时的保证（ClaimCheck）。报告一旦改版式、拼字符串或换切片口径，
 * 偏移就可能悄悄错位——而<b>没有任何东西会发现</b>。
 * 把校验挂在生成之后，"改坏了"会立刻暴露，而不是等人去抽查。
 *
 * <p><b>区间口径</b>：{@code Hit.endIncl} 是<b>闭区间</b>——
 * {@code DocSearcher.addHit} 里写的是 {@code text.substring(ts, te + 1)}。
 *
 * <p><b>三种可接受的形态差异</b>（不算失败）：
 * 严格一致 / 仅空白差异（PDF 换行在 HTML 里变空格）/ 被截断（clip 加了省略号）。
 */
public final class ReportVerifier {

    /** 校验结果 */
    public record Result(int offsetTotal, int offsetOk, int whitespaceOnly, int clipped,
                         int pageTotal, int pageOk, List<String> failures) {

        public boolean passed() {
            return failures.isEmpty();
        }

        /** 一句话摘要，给生成流程打印 */
        public String summary() {
            if (offsetTotal == 0 && pageTotal == 0) {
                return "无可校验证据";
            }
            return String.format("证据 %d/%d 可回原文%s",
                    offsetOk + pageOk, offsetTotal + pageTotal,
                    passed() ? "" : "，失败 " + failures.size() + " 条");
        }
    }

    /** 带偏移的证据：<div class="q">p2 [626,656] …</div> */
    private static final Pattern OFFSET_EVIDENCE = Pattern.compile(
            "<div class=\"q\">p(\\d+)\\s*\\[(\\d+),(\\d+)\\]\\s?(.*?)</div>", Pattern.DOTALL);

    /**
     * 高亮版证据：{@code <div class="q" data-page="2" data-start="626" data-end="656">…<mark>命中</mark>…</div>}
     * <p>新版报告用它代替"[start,end] 原文"的纯文本写法：人要看上下文，机器要偏移。
     * 校验方式是"<mark> 里的内容必须逐字等于原文 [start,end] 切片"。
     */
    private static final Pattern HIGHLIGHT_EVIDENCE = Pattern.compile(
            "<div class=\"q\" data-page=\"(\\d+)\" data-start=\"(\\d+)\" data-end=\"(\\d+)\"[^>]*>(.*?)</div>",
            Pattern.DOTALL);

    /** 只有页码的证据：<td class="q">p4 &nbsp;…</td> */
    private static final Pattern PAGE_EVIDENCE = Pattern.compile(
            "<td class=\"q\">p(\\d+)\\s*(?:&nbsp;)?\\s*(.*?)</td>", Pattern.DOTALL);

    private ReportVerifier() {
    }

    /**
     * 校验一份报告。
     *
     * @param html   报告文件
     * @param parsed 对应的解析结果（复用，避免重复解析 PDF）
     */
    public static Result verify(Path html, ParseResult parsed) {
        List<String> failures = new ArrayList<>();
        int offsetTotal = 0;
        int offsetOk = 0;
        int whitespaceOnly = 0;
        int clipped = 0;
        int pageTotal = 0;
        int pageOk = 0;
        String content;
        try {
            content = Files.readString(html, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return new Result(0, 0, 0, 0, 0, 0, List.of("读报告失败：" + e.getMessage()));
        }

        Matcher m = OFFSET_EVIDENCE.matcher(content);
        while (m.find()) {
            offsetTotal++;
            int page = Integer.parseInt(m.group(1));
            int start = Integer.parseInt(m.group(2));
            int end = Integer.parseInt(m.group(3));
            String shown = unescape(m.group(4)).strip();
            String text = pageText(parsed, page);
            if (text == null) {
                failures.add("p" + page + " 页码越界");
                continue;
            }
            if (end + 1 > text.length()) {
                failures.add("p" + page + " [" + start + "," + end + "] 超出页长 " + text.length());
                continue;
            }
            String actual = text.substring(start, end + 1).strip();
            boolean truncated = shown.endsWith("…") || shown.endsWith("...");
            String shownBare = truncated
                    ? shown.replaceAll("(\\.\\.\\.|…)$", "").strip() : shown;
            if (truncated && squash(actual).startsWith(squash(shownBare))) {
                offsetOk++;
                clipped++;
            } else if (actual.equals(shown)) {
                offsetOk++;
            } else if (squash(actual).equals(squash(shown))) {
                offsetOk++;
                whitespaceOnly++;
            } else {
                failures.add("p" + page + " [" + start + "," + end + "]\n      报告: " + clip(shown)
                        + "\n      原文: " + clip(actual));
            }
        }

        Matcher hm = HIGHLIGHT_EVIDENCE.matcher(content);
        while (hm.find()) {
            offsetTotal++;
            int page = Integer.parseInt(hm.group(1));
            int start = Integer.parseInt(hm.group(2));
            int end = Integer.parseInt(hm.group(3));
            String inner = hm.group(4);
            Matcher mk = Pattern.compile("<mark>(.*?)</mark>", Pattern.DOTALL).matcher(inner);
            String shown = mk.find() ? unescape(mk.group(1)).strip() : "";
            String text = pageText(parsed, page);
            if (text == null || end + 1 > text.length()) {
                failures.add("p" + page + " 偏移越界");
                continue;
            }
            String actual = text.substring(start, end + 1).strip();
            if (squash(actual).equals(squash(shown))) {
                offsetOk++;
            } else {
                failures.add("p" + page + " 高亮片段与原文不符\n      报告: " + clip(shown)
                        + "\n      原文: " + clip(actual));
            }
        }

        Matcher pm = PAGE_EVIDENCE.matcher(content);
        while (pm.find()) {
            pageTotal++;
            int page = Integer.parseInt(pm.group(1));
            String shown = unescape(pm.group(2)).strip();
            String text = pageText(parsed, page);
            if (text == null) {
                failures.add("p" + page + " 页码越界");
                continue;
            }
            String bare = shown.replaceAll("(\\.\\.\\.|…)$", "").strip();
            String compact = squash(bare);
            if (compact.isEmpty() || squash(text).contains(compact)) {
                pageOk++;
            } else {
                failures.add("p" + page + "\n      报告: " + clip(shown));
            }
        }

        return new Result(offsetTotal, offsetOk, whitespaceOnly, clipped, pageTotal, pageOk, failures);
    }

    private static String pageText(ParseResult parsed, int page) {
        List<PageText> pages = parsed.pages();
        if (page < 1 || page > pages.size()) {
            return null;
        }
        return pages.get(page - 1).text();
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
