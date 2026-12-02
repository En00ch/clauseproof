package com.enoch.docproof.report;

/**
 * 报告渲染的公共部分：样式、转义、截断。
 * <p>单文档报告和配对报告共用一套外观，避免两边样式漂移。
 */
public final class Html {

    private Html() {
    }

    /** 内联样式：自包含，不依赖外部文件，直接发人就能看 */
    public static final String CSS = """
            :root{--ink:#1a1a1a;--muted:#6b7280;--line:#e5e7eb;--bg:#fafafa;
                  --red:#b91c1c;--amber:#b45309;--green:#15803d;--blue:#1d4ed8;}
            *{box-sizing:border-box}
            body{margin:0;padding:32px;font:15px/1.7 -apple-system,"Segoe UI","Microsoft YaHei",sans-serif;
                 color:var(--ink);background:var(--bg)}
            .wrap{max-width:1000px;margin:0 auto;background:#fff;padding:40px 44px;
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
            td:first-child{white-space:nowrap;width:1%}
            code{background:#f3f4f6;padding:1px 5px;border-radius:4px;font-size:12.5px}
            .q{color:#374151;font-size:12.5px}
            .tag{display:inline-block;padding:1px 8px;border-radius:999px;font-size:11.5px;
                 border:1px solid currentColor;white-space:nowrap}
            .miss{color:var(--red)} .suspect{color:var(--amber)} .ok{color:var(--green)}
            .kind{color:var(--blue)} .conflict{color:var(--red);font-weight:600}
            .note{color:var(--muted);font-size:12.5px;margin-top:8px}
            footer{margin-top:36px;padding-top:14px;border-top:1px solid var(--line);
                   color:var(--muted);font-size:12px}
            """;

    /** HTML 转义 */
    public static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    /** 压平换行并截断，用于表格里的原文片段 */
    public static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replace("\n", " ").strip();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /** 页面开头：DOCTYPE + 样式 */
    public static String head(String title) {
        return "<!DOCTYPE html>\n<html lang=\"zh-CN\"><head><meta charset=\"utf-8\">\n<title>"
                + esc(title) + "</title>\n<style>\n" + CSS + "</style></head><body><div class=\"wrap\">\n";
    }

    /** 页面结尾 */
    public static String tail(String footerText) {
        return "<footer>" + footerText + "</footer>\n</div></body></html>";
    }
}
