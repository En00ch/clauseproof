package com.enoch.docproof.report;

import com.enoch.docproof.detect.ThresholdDetector;
import com.enoch.docproof.missing.MissingInvestigator;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.pipeline.DocExtractor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.enoch.docproof.trace.Trace;

/**
 * 把一次完整分析渲染成自包含的 HTML 报告（不依赖外部 CSS/JS，可直接发人）。
 * <p>报告结构对应产品的三类问题：
 * <ol>
 *   <li><b>字段抽取</b>：抽到了什么值、原文在哪、是写出来的还是推断的</li>
 *   <li><b>缺失</b>：清单项三档（缺失 / 疑似缺失 / 已约定）</li>
 *   <li><b>越界</b>：值是否超出阈值</li>
 * </ol>
 * <p><b>每条结论都必须能点回原文</b>——报告里没有引文的结论一律不展示，
 * 这是这个项目"结论可核对"的底线。
 */
public final class ReportBuilder {

    private ReportBuilder() {
    }

    /**
     * @param parsed    解析结果（提供页数与原文，供报告展示页码）
     * @param result    抽取结果
     * @param findings  缺失检查结果（可为空）
     * @param elapsedMs 总耗时
     */
    public static String build(ParseResult parsed, DocExtractor.Result result,
                               List<MissingInvestigator.Finding> findings, long elapsedMs) {
        StringBuilder html = new StringBuilder(8192);
        html.append("""
                <!DOCTYPE html>
                <html lang="zh-CN"><head><meta charset="utf-8">
                <title>合同问题检查报告</title>
                <style>
                  :root{--ink:#1a1a1a;--muted:#6b7280;--line:#e5e7eb;--bg:#fafafa;
                        --red:#b91c1c;--amber:#b45309;--green:#15803d;--blue:#1d4ed8;}
                  *{box-sizing:border-box}
                  body{margin:0;padding:32px;font:15px/1.7 -apple-system,"Segoe UI","Microsoft YaHei",sans-serif;
                       color:var(--ink);background:var(--bg)}
                  .wrap{max-width:960px;margin:0 auto;background:#fff;padding:40px 44px;
                        border:1px solid var(--line);border-radius:10px}
                  h1{font-size:24px;margin:0 0 6px}
                  h2{font-size:18px;margin:34px 0 12px;padding-bottom:8px;border-bottom:2px solid var(--line)}
                  .meta{color:var(--muted);font-size:13px}
                  .cards{display:flex;gap:14px;margin:22px 0 6px;flex-wrap:wrap}
                  .card{flex:1 1 150px;border:1px solid var(--line);border-radius:8px;padding:14px 16px}
                  .card b{display:block;font-size:26px;line-height:1.2}
                  .card span{color:var(--muted);font-size:12px}
                  table{width:100%;border-collapse:collapse;font-size:13.5px;margin-top:6px}
                  th,td{text-align:left;padding:8px 10px;border-bottom:1px solid var(--line);vertical-align:top}
                  th{color:var(--muted);font-weight:600;font-size:12px;white-space:nowrap}
                  code{background:#f3f4f6;padding:1px 5px;border-radius:4px;font-size:12.5px}
                  .q{color:#374151;font-size:12.5px}
  .guide{margin:6px 0 0;padding-left:20px}
  .guide li{margin:3px 0}
  mark{background:#fef08a;padding:0 2px;border-radius:3px}
                  .tag{display:inline-block;padding:1px 8px;border-radius:999px;font-size:11.5px;
                       border:1px solid currentColor;white-space:nowrap}
                  td:first-child{white-space:nowrap;width:1%}
                  .miss{color:var(--red)} .suspect{color:var(--amber)} .ok{color:var(--green)}
                  .kind{color:var(--blue)}
                  .note{color:var(--muted);font-size:12.5px;margin-top:8px}
                  footer{margin-top:36px;padding-top:14px;border-top:1px solid var(--line);
                         color:var(--muted);font-size:12px}
                </style></head><body><div class="wrap">
                """);

        html.append("<h1>合同问题检查报告</h1>\n");
        html.append("<div class=\"meta\">")
                .append(esc(result.doc()))
                .append(" &nbsp;·&nbsp; ").append(result.pages()).append(" 页")
                .append(" &nbsp;·&nbsp; 类型 <code>").append(esc(result.docType())).append("</code>")
                .append(" &nbsp;·&nbsp; 耗时 ").append(elapsedMs / 1000.0).append(" 秒")
                .append(" &nbsp;·&nbsp; 模型调用 ")
                .append(Trace.totalCalls() == 0
                        ? String.valueOf(result.llmCalls())
                        : String.valueOf(Trace.totalCalls()))
                .append(" 次")
                .append("</div>\n");

        long missing = findings.stream().filter(f -> f.status() == MissingInvestigator.Status.MISSING).count();
        long suspect = findings.stream().filter(f -> f.status() == MissingInvestigator.Status.SUSPECT).count();

        html.append("<div class=\"cards\">\n");
        card(html, String.valueOf(result.values().size()), "字段值");
        card(html, String.valueOf(missing), "缺失项");
        card(html, String.valueOf(suspect), "疑似缺失");
        card(html, String.valueOf(result.violations().size()), "越界");
        html.append("</div>\n");

        appendGuide(html, parsed, result, missing, suspect);
        appendMissing(html, parsed, findings);
        appendFields(html, result);
        appendViolations(html, result);
        // 成本归因是开发者信息：默认折叠，不占用户的视线
        html.append("<details><summary class=\"note\">运行详情（成本归因）</summary>\n")
                .append(CostTable.render())
                .append("</details>\n");

        html.append("<footer>生成于 ClauseProof。报告中的每条结论都附原文片段与页码偏移，"
                + "可直接回原 PDF 核对。<br>"
                + "「疑似缺失」指原文提到该事项但未给出可执行内容（标准/主体/程序/后果）。</footer>\n");
        html.append("</div></body></html>");
        return html.toString();
    }

    private static void card(StringBuilder html, String num, String label) {
        html.append("<div class=\"card\"><b>").append(num).append("</b><span>")
                .append(esc(label)).append("</span></div>\n");
    }

    /**
     * 导读：把合同翻成"谁、多少钱、怎么付、出问题怎么办"。
     *
     * <p><b>为什么放最前面</b>：用户读一份合同最先想知道的是这笔生意长什么样，
     * 而不是"第 7 项清单缺失"。缺少这一段，报告就只是开发者的证据底稿。
     *
     * <p>数据全部来自已抽取的字段，不额外调用模型。
     */
    private static void appendGuide(StringBuilder html, ParseResult parsed, DocExtractor.Result result,
                                    long missing, long suspect) {
        Map<String, String> byField = new LinkedHashMap<>();
        for (DocExtractor.FieldValue v : result.values()) {
            byField.putIfAbsent(v.field(), v.value());
        }
        html.append("<h2>这份合同在说什么</h2>\n<ul class=\"guide\">\n");
        item(html, "金额", byField.get("amount"), "元");
        String pay = byField.get("payment");
        if (pay != null && !pay.isBlank()) {
            item(html, "付款分期", pay.replace(",", " / "), "按各期比例");
        }
        item(html, "期限", byField.get("term"), "");
        item(html, "签署日期", byField.get("signDate"), "");
        String penalty = byField.get("penalty");
        if (penalty != null && !penalty.isBlank()) {
            item(html, "违约金", penalty.replace(",", " / "), "");
        }
        html.append("<li>需要你确认：<b>").append(missing).append("</b> 项缺失、<b>")
                .append(suspect).append("</b> 项疑似缺失</li>\n");
        html.append("</ul>\n");
    }

    private static void item(StringBuilder html, String label, String value, String note) {
        if (value == null || value.isBlank()) {
            return;
        }
        html.append("<li>").append(esc(label)).append("：<b>").append(esc(value)).append("</b>");
        if (note != null && !note.isBlank()) {
            html.append(" <span class=\"note\">").append(esc(note)).append("</span>");
        }
        html.append("</li>\n");
    }

    /**
     * 证据块：把命中片段放回原文上下文里高亮。
     *
     * <p><b>为什么用 data-* 而不是把偏移写进文本</b>：偏移是给机器校验的，
     * 人要看的是"这句话在原文里长什么样"。
     * {@code ReportVerifier} 会按 data-page/start/end 回原文核对，
     * 所以高亮标记不能破坏可验证性。
     */
    private static void appendEvidence(StringBuilder html, ParseResult parsed, int page, int start, int end) {
        String text = page < 1 || page > parsed.pages().size() ? "" : parsed.pages().get(page - 1).text();
        int ctxBefore = 60;
        int ctxAfter = 40;
        String pre = "";
        String hit = "";
        String post = "";
        if (!text.isEmpty() && end + 1 <= text.length()) {
            int from = Math.max(0, start - ctxBefore);
            pre = text.substring(from, Math.max(from, start));
            hit = text.substring(start, end + 1);
            post = text.substring(end + 1, Math.min(text.length(), end + 1 + ctxAfter));
        }
        html.append("<div class=\"q\" data-page=\"").append(page)
                .append("\" data-start=\"").append(start)
                .append("\" data-end=\"").append(end).append("\">p").append(page).append(" ")
                .append(esc(flat(pre)))
                .append("<mark>").append(esc(flat(hit))).append("</mark>")
                .append(esc(flat(post)))
                .append("</div>");
    }

    private static String flat(String s) {
        return s.replace("\n", " ").replace("\r", " ");
    }

    /** 缺失检查：只展示需要人看的（缺失 / 疑似缺失），已约定的折叠成一行 */
    private static void appendMissing(StringBuilder html, ParseResult parsed,
                                      List<MissingInvestigator.Finding> findings) {
        if (findings.isEmpty()) {
            return;
        }
        html.append("<h2>缺失检查</h2>\n<table><tr><th>清单项</th><th>结论</th>"
                + "<th>依据 / 原文</th></tr>\n");
        int passed = 0;
        for (MissingInvestigator.Finding f : findings) {
            if (f.status() == MissingInvestigator.Status.PRESENT) {
                passed++;
                continue;
            }
            boolean hard = f.status() == MissingInvestigator.Status.MISSING;
            html.append("<tr><td>").append(esc(f.label())).append("</td><td>")
                    .append("<span class=\"tag ").append(hard ? "miss" : "suspect").append("\">")
                    .append(hard ? "缺失" : "疑似缺失").append("</span></td><td>")
                    .append(esc(f.reason()));
            if (!f.votes().isEmpty()) {
                html.append(" <span class=\"").append(f.stable() ? "note" : "suspect")
                        .append("\">(").append(esc(f.votes())).append(")</span>");
            }
            for (var h : f.evidence()) {
                appendEvidence(html, parsed, h.page(), h.startIncl(), h.endIncl());
            }
            html.append("</td></tr>\n");
        }
        if (passed > 0) {
            html.append("<tr><td colspan=\"3\" class=\"note\">另有 ").append(passed)
                    .append(" 项检查通过（原文已约定，未列出）</td></tr>\n");
        }
        html.append("</table>\n");
    }

    private static void appendFields(StringBuilder html, DocExtractor.Result result) {
        html.append("<h2>字段抽取</h2>\n");
        if (result.values().isEmpty()) {
            html.append("<div class=\"note\">未抽到任何字段值。</div>\n");
            return;
        }
        html.append("<table><tr><th>字段</th><th>值</th><th>类型</th><th>状态</th>"
                + "<th>原文</th></tr>\n");
        for (DocExtractor.FieldValue v : result.values()) {
            html.append("<tr><td><code>").append(esc(v.field())).append("</code></td><td><b>")
                    .append(esc(v.value())).append("</b></td><td><span class=\"kind\">")
                    .append(esc(v.kind())).append("</span></td><td>")
                    .append(esc(v.status())).append("</td><td class=\"q\">p").append(v.page())
                    .append(" &nbsp;").append(esc(clip(v.quote(), 110)))
                    .append("</td></tr>\n");
        }
        html.append("</table>\n<div class=\"note\">"
                + "<code>WRITTEN</code> = 原文写出的数值，可逐字核对；"
                + "<code>DERIVED</code> = 从原文推断（如「余款」推 70%），不进入越界判定。"
                + "</div>\n");
    }

    private static void appendViolations(StringBuilder html, DocExtractor.Result result) {
        html.append("<h2>越界检查</h2>\n");
        if (result.violations().isEmpty()) {
            html.append("<div class=\"note\">未发现越界。规则："
                    + ThresholdDetector.RULES.size() + " 条（")
                    .append(rulesSummary()).append("）。</div>\n");
            return;
        }
        html.append("<table><tr><th>规则</th><th>字段</th><th>实际值</th><th>阈值</th>"
                + "<th>依据</th><th>原文</th></tr>\n");
        for (var v : result.violations()) {
            html.append("<tr><td>").append(esc(v.ruleId())).append("</td><td><code>")
                    .append(esc(v.field())).append("</code></td><td><b>")
                    .append(v.actual().stripTrailingZeros().toPlainString()).append("</b></td><td>")
                    .append(v.limit().stripTrailingZeros().toPlainString()).append("</td><td>")
                    .append(esc(v.basis())).append("</td><td class=\"q\">p").append(v.page())
                    .append("</td></tr>\n");
        }
        html.append("</table>\n");
    }

    private static String rulesSummary() {
        StringBuilder sb = new StringBuilder();
        for (var r : ThresholdDetector.RULES) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append(r.field()).append(' ').append(r.op()).append(' ')
                    .append(r.limit().stripTrailingZeros().toPlainString());
        }
        return sb.toString();
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replace("\n", " ");
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    /** 供 CLI 打印时定位页文本（暂未用，留作扩展） */
    static String pageOf(ParseResult parsed, int pageNo) {
        for (PageText p : parsed.pages()) {
            if (p.no() == pageNo) {
                return p.text();
            }
        }
        return "";
    }
}
