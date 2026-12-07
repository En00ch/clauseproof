package com.enoch.docproof.cli.produce;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 从一批**已生成的报告 HTML** 里汇总出一张总表。
 *
 * <p><b>为什么不从 checkpoint 读</b>：checkpoint 是运行记录，格式会变；
 * 而报告是磁盘上的事实。汇总页应该反映"现在有什么报告"，
 * 这样哪怕报告是分几次、用不同版本跑的，汇总也不会缺行或显示 0。
 *
 * <p>用法：{@code IndexMain <报告目录>}，输出同目录下 {@code index.html}
 */
public final class IndexMain {

    /** 从单份报告里抠出来的统计 */
    private record Row(String file, String doc, String type, int pages,
                       int values, int missing, int suspect, int violations) {
    }

    private static final Pattern DOC = Pattern.compile("^([^<\\s]+)</div>");
    private static final Pattern TYPE = Pattern.compile("类型 <code>([A-Z_]+)</code>");
    private static final Pattern PAGES = Pattern.compile("(\\d+) 页");
    private static final Pattern VALUES = Pattern.compile("<b>(\\d+)</b><span>字段值</span>");
    private static final Pattern MISSING = Pattern.compile("<b>(\\d+)</b><span>缺失项</span>");
    private static final Pattern SUSPECT = Pattern.compile("<b>(\\d+)</b><span>疑似缺失</span>");
    private static final Pattern VIOLATION = Pattern.compile("<b>(\\d+)</b><span>越界</span>");

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: IndexMain <报告目录>");
            return;
        }
        Path dir = Path.of(args[0]);
        Path index = build(dir);
        System.out.println("汇总页: " + index);
    }

    /** 扫描目录里的报告，写 index.html；没有报告时返回 null */
    public static Path build(Path dir) throws Exception {
        List<Path> reports;
        try (Stream<Path> st = Files.list(dir)) {
            reports = st.filter(p -> p.getFileName().toString().endsWith("-report.html"))
                    .sorted()
                    .collect(Collectors.toList());
        }
        if (reports.isEmpty()) {
            return null;
        }
        List<Row> rows = new ArrayList<>();
        for (Path r : reports) {
            Row row = parse(r);
            if (row != null) {
                rows.add(row);
            }
        }
        rows.sort(Comparator.comparingInt((Row x) -> -(x.missing() + x.suspect())));

        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
                .append("<title>批量检查汇总</title><style>")
                .append("body{font:15px/1.6 -apple-system,\"Microsoft YaHei\",sans-serif;")
                .append("max-width:920px;margin:40px auto;padding:0 24px;color:#1a1a1a}")
                .append("table{width:100%;border-collapse:collapse;font-size:14px}")
                .append("th,td{text-align:left;padding:8px 10px;border-bottom:1px solid #e5e7eb}")
                .append("th{color:#6b7280;font-size:12px;white-space:nowrap}")
                .append("td{white-space:nowrap} .n{color:#b91c1c;font-weight:600}")
                .append("a{color:#1d4ed8;text-decoration:none} a:hover{text-decoration:underline}")
                .append("</style></head><body><h1>批量检查汇总</h1>")
                .append("<p style=\"color:#6b7280;font-size:13px\">共 ")
                .append(rows.size())
                .append(" 份，按「缺失 + 疑似缺失」降序。点文件名看单份报告。</p>")
                .append("<table><tr><th>文档</th><th>类型</th><th>页</th><th>字段</th>")
                .append("<th>缺失</th><th>疑似</th><th>越界</th></tr>");
        int tm = 0;
        int ts = 0;
        int tv = 0;
        for (Row r : rows) {
            tm += r.missing();
            ts += r.suspect();
            tv += r.violations();
            sb.append("<tr><td><a href=\"").append(r.file()).append("\">").append(r.doc())
                    .append("</a></td><td>").append(r.type())
                    .append("</td><td>").append(r.pages()).append("</td><td>").append(r.values())
                    .append("</td><td class=\"").append(r.missing() > 0 ? "n" : "").append("\">")
                    .append(r.missing()).append("</td><td class=\"")
                    .append(r.suspect() > 0 ? "n" : "").append("\">").append(r.suspect())
                    .append("</td><td>").append(r.violations()).append("</td></tr>");
        }
        sb.append("</table><p style=\"color:#6b7280;font-size:13px;margin-top:16px\">合计：缺失 ")
                .append(tm).append(" 项 / 疑似缺失 ").append(ts).append(" 项 / 越界 ")
                .append(tv).append(" 项</p></body></html>");

        Path out = dir.resolve("index.html");
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
        return out;
    }

    private static Row parse(Path report) throws Exception {
        String html = Files.readString(report, StandardCharsets.UTF_8);
        String file = report.getFileName().toString();
        Matcher t = TYPE.matcher(html);
        Matcher p = PAGES.matcher(html);
        String doc = file.replaceAll("-report\\.html$", ".pdf");
        return new Row(file, doc,
                t.find() ? t.group(1) : "?",
                p.find() ? Integer.parseInt(p.group(1)) : 0,
                num(html, VALUES), num(html, MISSING), num(html, SUSPECT), num(html, VIOLATION));
    }

    private static int num(String html, Pattern pattern) {
        Matcher m = pattern.matcher(html);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }
}
