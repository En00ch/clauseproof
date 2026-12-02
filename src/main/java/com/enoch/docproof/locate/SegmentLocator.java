package com.enoch.docproof.locate;

import com.enoch.docproof.parse.NormalizedText;
import com.enoch.docproof.parse.Segment;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 定位：用关键词在归一化文本上找命中点，再开窗成 {@link Segment}。
 * <p>
 * 两种窗口：
 * <ul>
 *   <li><b>句子窗</b>（默认）：命中点向两侧扩到最近的换行/句号</li>
 *   <li><b>列表窗</b>（{@code expandList=true}）：识别编号列表，覆盖整个列表块</li>
 * </ul>
 * <p>
 * 为什么需要列表窗：合同里的付款条款常写成
 * <pre>
 * 第八条 款项支付
 * 1.支付时间：…
 * 2.支付方式：按季度支付。
 * 3.支付比例：25%。
 * </pre>
 * 句子窗只会截到第 3 行（25%），漏掉"按季度"这个关键前提，于是 25% 被误读成"合计"。
 */
public final class SegmentLocator {

    private static final int MAX_WINDOW = 400;
    private static final int HARD_BACK = 200;
    private static final int HARD_FWD = 200;
    /** 列表窗的上限，防止把整章都吞进来 */
    private static final int MAX_LIST_WINDOW = 1200;

    /** 列表/章节编号：第X条、一、、（一）、(1)、1）、1)、1.、1、、① */
    private static final Pattern MARKER = Pattern.compile(
            "^\\s*(第[一二三四五六七八九十百零]+[条章节]"
                    + "|[一二三四五六七八九十]+、"
                    + "|（[一二三四五六七八九十\\d]+）"
                    + "|\\([0-9]+\\)"
                    + "|\\d{1,2}[）)]"
                    + "|\\d{1,2}[.、]"
                    + "|[①-⑩])");

    private SegmentLocator() {
    }

    /** 去掉关键词里的空白，和"紧凑视图"保持同一口径 */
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

    public static List<Segment> locate(NormalizedText page, int pageNo, List<String> keywords) {
        return locate(page, pageNo, keywords, false);
    }

    public static List<Segment> locate(NormalizedText page, int pageNo, List<String> keywords,
                                       boolean expandList) {
        String norm = page.normText();
        if (norm.isEmpty() || keywords == null || keywords.isEmpty()) {
            return List.of();
        }
        List<int[]> lines = expandList ? lines(norm) : List.of();
        // 匹配在"紧凑视图"（抹掉空白）上做：PDF 为对齐字距会在词中间插空格，
        // 实测有 "合 同 金 额" 这种写法，直接 indexOf 会 0 命中且难以排查。
        String compact = page.compactText();

        List<int[]> ranges = new ArrayList<>();
        for (String kw : keywords) {
            if (kw == null || kw.isBlank()) {
                continue;
            }
            String needle = stripBlanks(kw);
            if (needle.isEmpty()) {
                continue;
            }
            int from = 0;
            while (true) {
                int ci = compact.indexOf(needle, from);
                if (ci < 0) {
                    break;
                }
                // 紧凑下标 → norm 下标：前者是"第几个非空白字符"，后者是真实位置
                int i = page.compactToNorm(ci);
                if (i < 0) {
                    break;
                }
                int endNorm = page.compactToNorm(ci + needle.length() - 1);
                int[] r = expandList ? blockOf(norm, lines, i) : window(norm, i, endNorm + 1);
                ranges.add(r != null ? r : window(norm, i, endNorm + 1));
                from = ci + Math.max(1, needle.length());
            }
        }
        if (ranges.isEmpty()) {
            return List.of();
        }

        ranges.sort(Comparator.comparingInt(r -> r[0]));
        List<int[]> merged = new ArrayList<>();
        for (int[] r : ranges) {
            if (!merged.isEmpty() && r[0] <= merged.get(merged.size() - 1)[1]) {
                int[] last = merged.get(merged.size() - 1);
                last[1] = Math.max(last[1], r[1]);
            } else {
                merged.add(new int[]{r[0], r[1]});
            }
        }

        List<Segment> out = new ArrayList<>(merged.size());
        for (int[] r : merged) {
            out.add(new Segment(pageNo, page, r[0], r[1]));
        }
        return out;
    }

    /** 每行的 [start, endExclusive] */
    private static List<int[]> lines(String norm) {
        List<int[]> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < norm.length(); i++) {
            if (norm.charAt(i) == '\n') {
                out.add(new int[]{start, i});
                start = i + 1;
            }
        }
        out.add(new int[]{start, norm.length()});
        return out;
    }

    /**
     * 章节级标题：{@code 第X条/章/节} 或 {@code 一、二、…}。
     * <p>用来判断"这个列表块到哪为止"。
     * <p><b>不能把 {@code 1、} / {@code （1）} 算进来</b>——那是块内的条目，用它停会把块切碎。
     */
    private static final Pattern HEADING = Pattern.compile(
            "^\\s*(第[一二三四五六七八九十百零]+[条章节]"
                    + "|[一二三四五六七八九十]+、"
                    + "|（[一二三四五六七八九十]+）)");

    /**
     * 命中点若落在编号列表的一行里，返回整个列表块（含上方的章节标题行）。
     * <p>不在列表里返回 {@code null}，调用方回退到句子窗。
     * <p><b>向下不按"编号"截断</b>：列表中间常有续行（如"自筹资金：¥862600.00 元"），
     * 按编号截会在续行处断掉，把真正的条款漏在后面。所以只在遇到下一个章节标题或超长时停。
     */
    private static int[] blockOf(String norm, List<int[]> lines, int hit) {
        int idx = -1;
        for (int i = 0; i < lines.size(); i++) {
            int[] ln = lines.get(i);
            if (hit >= ln[0] && hit <= ln[1]) {
                idx = i;
                break;
            }
        }
        if (idx < 0 || !isMarker(norm, lines.get(idx))) {
            return null;
        }
        int s = idx;
        while (s > 0 && isMarker(norm, lines.get(s - 1))) {
            s--;
        }
        int start = lines.get(s)[0];

        int e = idx;
        while (e + 1 < lines.size()) {
            int[] nx = lines.get(e + 1);
            String t = norm.substring(nx[0], nx[1]);
            if (HEADING.matcher(t).find()) {
                break;                    // 下一节开始
            }
            if (nx[1] - start > MAX_LIST_WINDOW) {
                break;                    // 超长保护
            }
            e++;
        }
        int end = Math.min(lines.get(e)[1], start + MAX_LIST_WINDOW);
        return new int[]{start, end};
    }

    private static boolean isMarker(String norm, int[] line) {
        String text = norm.substring(line[0], line[1]);
        return MARKER.matcher(text).find();
    }

    /**
     * 句子窗：命中点向两侧扩到最近的<b>句子终止符</b>。
     * <p><b>不把换行当边界</b>——PDF 的 {@code \n} 是排版换行，一句话常被切成两三行。
     * 早期版本遇到 {@code \n} 就停，导致关键词和它修饰的数字落在两个窗口里
     * （实测 table-01："…合同金⏎额的 30%"，窗口只截到上一行，30% 取不到）。
     * <p><b>冒号不算终止符</b>："付款方式：" 后面紧跟的就是内容，以冒号为界会把值切掉。
     * <p><b>半角句点按上下文判断</b>：见 {@link #isTerminator}。
     */
    private static int[] window(String norm, int hitStart, int hitEnd) {
        int start = hitStart;
        while (start > 0 && hitStart - start < HARD_BACK) {
            if (isTerminator(norm, start - 1)) {
                break;
            }
            start--;
        }
        int end = hitEnd;
        while (end < norm.length() && end - hitEnd < HARD_FWD) {
            boolean stop = isTerminator(norm, end);
            end++;
            if (stop) {
                break;
            }
        }
        if (end - start > MAX_WINDOW) {
            start = Math.max(0, hitStart - MAX_WINDOW / 2);
            end = Math.min(norm.length(), hitEnd + MAX_WINDOW / 2);
        }
        return new int[]{start, end};
    }

    /**
     * 句子终止符判断。
     * <p>中文标点直接算；<b>半角句点 {@code .} 要看上下文</b>：
     * <table border="1">
     *   <tr><th>场景</th><th>例子</th><th>前一位</th><th>后一位</th><th>是否边界</th></tr>
     *   <tr><td>小数</td><td>862600.00</td><td>数字</td><td>数字</td><td>否</td></tr>
     *   <tr><td>列表编号</td><td>2.合同金额…</td><td>数字</td><td>中文</td><td>是</td></tr>
     *   <tr><td>英文句号</td><td>…as follows. The</td><td>字母</td><td>空格</td><td>是</td></tr>
     * </table>
     * <p>规则：<b>前后都是数字 → 小数点，不算边界</b>。
     * <p>为什么必须加这一条：实测 table-02 第 3 页，关键词「合同金额」向左一直退到
     * 上一个中文句号（在表格行里），把前面 341 个字符全吞进窗口；而这句话本身是
     * 以列表编号「2.」开头的，句点就在关键词左边一位。
     */
    public static boolean isTerminator(String norm, int idx) {
        if (idx < 0 || idx >= norm.length()) {
            return false;
        }
        char c = norm.charAt(idx);
        if (c == '。' || c == '；' || c == '！' || c == '？') {
            return true;
        }
        if (c == '.') {
            boolean prevDigit = idx > 0 && Character.isDigit(norm.charAt(idx - 1));
            boolean nextDigit = idx + 1 < norm.length() && Character.isDigit(norm.charAt(idx + 1));
            return !(prevDigit && nextDigit);
        }
        return false;
    }
}
