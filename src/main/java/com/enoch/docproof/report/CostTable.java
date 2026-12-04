package com.enoch.docproof.report;

import com.enoch.docproof.trace.Trace;

/**
 * 成本归因表：每个阶段各花了几次调用、多少 token。
 * <p>单文档报告和配对报告共用这一块，避免两份报告的统计口径不一致。
 * <p><b>数字必须与实际调用同源</b>：页头显示的总次数也读这里，
 * 而不是调用方传进来的估算值——两个数对不上，成本表就没人信了。
 */
public final class CostTable {

    private CostTable() {
    }

    /** 渲染表格；没有记录时返回空串（报告里不出现空表） */
    public static String render() {
        var spans = Trace.spans();
        if (spans.isEmpty()) {
            return "";
        }
        StringBuilder html = new StringBuilder(1024);
        html.append("<h2>成本归因</h2>\n<table><tr><th>阶段</th><th>调用</th>")
                .append("<th>tokens</th><th>耗时(秒)</th></tr>\n");
        for (Trace.Span s : spans) {
            html.append("<tr><td>").append(Html.esc(s.name())).append("</td><td>")
                    .append(s.calls()).append("</td><td>").append(s.tokens())
                    .append("</td><td>").append(String.format("%.1f", s.ms() / 1000.0))
                    .append("</td></tr>\n");
        }
        html.append("<tr><td><b>合计</b></td><td><b>").append(Trace.totalCalls())
                .append("</b></td><td><b>").append(Trace.totalTokens())
                .append("</b></td><td><b>").append(String.format("%.1f", Trace.totalMs() / 1000.0))
                .append("</b></td></tr>\n</table>\n")
                .append("<div class=\"note\">阶段名含义：<code>classify</code> 文本性质判定，")
                .append("<code>judge</code> 关系判定，<code>agent</code> 调查循环，")
                .append("<code>missing</code> 缺失检查；失败调用也计入（token 记 0）。</div>\n");
        return html.toString();
    }

    /** 页头用的一行摘要 */
    public static String summary() {
        return Trace.totalCalls() + " 次 / " + Trace.totalTokens() + " tokens";
    }
}
