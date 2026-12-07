package com.enoch.docproof.cli.produce;

import com.enoch.docproof.review.ReviewStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 最小 Web：把报告目录挂到本地端口，并在页面里注入"接受 / 驳回"按钮。
 *
 * <p><b>为什么用 JDK 自带 HttpServer</b>：这个项目的服务器只需要做两件事——
 * 发静态报告、收一条复核记录。引 Spring Boot 要多 30 秒启动和一堆配置，
 * 而 {@code jdk.httpserver} 是标准库，零依赖。
 *
 * <p>用法：{@code ReviewServerMain <报告目录> [端口=8088] [复核文件=reviews/reviews.jsonl]}
 * <p>页面上的驳回会要求填理由——<b>理由才是回流成标注的原料</b>，没有理由的驳回只是情绪。
 */
public final class ReviewServerMain {

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args.length > 0 ? args[0] : "reports");
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 8088;
        Path store = Path.of(args.length > 2 ? args[2] : "reviews/reviews.jsonl");

        if (!Files.isDirectory(dir)) {
            System.out.println("找不到报告目录: " + dir);
            return;
        }
        ReviewStore reviews = new ReviewStore(store);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);

        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            if ("/review".equals(path) && "POST".equalsIgnoreCase(ex.getRequestMethod())) {
                handleReview(ex, reviews);
                return;
            }
            if ("/stats".equals(path)) {
                int[] s;
                try {
                    s = reviews.stats();
                } catch (IOException e) {
                    s = new int[]{0, 0};
                }
                respond(ex, 200, "application/json",
                        "{\"accept\":" + s[0] + ",\"reject\":" + s[1] + "}");
                return;
            }
            if ("/".equals(path) || path.isBlank()) {
                respond(ex, 200, "text/html; charset=utf-8", index(dir));
                return;
            }
            // 单份报告：注入复核脚本
            String name = path.startsWith("/r/") ? path.substring(3) : path.substring(1);
            Path file = dir.resolve(name).normalize();
            if (!file.startsWith(dir) || !Files.isRegularFile(file)) {
                respond(ex, 404, "text/plain; charset=utf-8", "not found");
                return;
            }
            String html = Files.readString(file, StandardCharsets.UTF_8);
            respond(ex, 200, "text/html; charset=utf-8", injectReview(html, name));
        });

        server.start();
        System.out.printf("复核服务已启动: http://127.0.0.1:%d/%n", port);
        System.out.printf("报告目录: %s%n复核记录: %s%n", dir.toAbsolutePath(), store.toAbsolutePath());
    }

    /** 报告列表页 */
    private static String index(Path dir) throws IOException {
        List<String> files;
        try (Stream<Path> st = Files.list(dir)) {
            files = st.filter(p -> p.getFileName().toString().endsWith(".html"))
                    .map(p -> p.getFileName().toString())
                    .sorted()
                    .collect(Collectors.toList());
        }
        StringBuilder sb = new StringBuilder("""
                <!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8">
                <title>ClauseProof 复核</title>
                <style>body{font:15px/1.7 -apple-system,"Microsoft YaHei",sans-serif;
                max-width:760px;margin:40px auto;padding:0 24px;color:#1a1a1a}
                a{color:#1d4ed8;text-decoration:none}a:hover{text-decoration:underline}
                li{margin:8px 0} .m{color:#6b7280;font-size:13px}</style></head><body>
                <h1>ClauseProof 复核</h1>
                <p class="m">点开报告，对每条结论点「接受」或「驳回」。驳回要写理由——理由会回流成标注。</p>
                <ul>
                """);
        for (String f : files) {
            sb.append("<li><a href=\"/r/").append(f).append("\">").append(f).append("</a></li>\n");
        }
        sb.append("</ul><p class=\"m\">复核统计: <a href=\"/stats\">/stats</a></p></body></html>");
        return sb.toString();
    }

    /**
     * 往报告里注入复核脚本。
     * <p>不改生成报告的那部分代码：报告是静态产物，注入放在服务端，
     * 这样"离线打开 HTML"和"通过服务打开"是同一份文件，不会出现两个版本。
     */
    private static String injectReview(String html, String docName) {
        String script = """
                <style>
                .rv{white-space:nowrap}
                .rv button{margin-right:6px;padding:2px 10px;border-radius:6px;border:1px solid #d1d5db;
                           background:#fff;cursor:pointer;font-size:12px}
                .rv button.ok{border-color:#15803d;color:#15803d}
                .rv button.no{border-color:#b91c1c;color:#b91c1c}
                .rv .done{color:#6b7280;font-size:12px}
                </style>
                <script>
                const DOC = "__DOC__";
                function post(item, verdict, decision, reason, truth){
                  return fetch('/review', {
                    method:'POST',
                    headers:{'Content-Type':'application/x-www-form-urlencoded'},
                    body: new URLSearchParams({doc:DOC, item:item, verdict:verdict,
                                               decision:decision, reason:reason||'',
                                               truth:truth||''})
                  });
                }
                document.querySelectorAll('table').forEach(table=>{
                  const rows = table.querySelectorAll('tr');
                  rows.forEach(tr=>{
                    const tds = tr.querySelectorAll('td');
                    if (tds.length < 2) return;
                    const item = tds[0].innerText.trim();
                    const verdict = tds[1].innerText.trim();
                    if (!item || item.length > 20) return;
                    const cell = document.createElement('td');
                    cell.className = 'rv';
                    const ok = document.createElement('button');
                    ok.textContent='接受'; ok.className='ok';
                    ok.onclick=()=>{ post(item, verdict,'ACCEPT','').then(()=>{
                        cell.innerHTML='<span class="done">已接受</span>'; }); };
                    const no = document.createElement('button');
                    no.textContent='驳回'; no.className='no';
                    // 驳回时必须选"真值"：光有"报告错了"没法当标注，还得知道正确的是什么
                    no.onclick=()=>{
                      cell.innerHTML='';
                      const sel = document.createElement('select');
                      [['MISSING','缺失'],['SUSPECT','疑似缺失'],['PRESENT','已约定']].forEach(([v,t])=>{
                        const o=document.createElement('option'); o.value=v; o.textContent=t; sel.appendChild(o);
                      });
                      const inp = document.createElement('input');
                      inp.placeholder='理由（回流成标注的备注）';
                      inp.style.cssText='width:180px;margin:0 6px';
                      const okBtn = document.createElement('button');
                      okBtn.textContent='确定'; okBtn.className='ok';
                      okBtn.onclick=()=>{
                        if(!inp.value.trim()){ inp.focus(); return; }
                        post(item, verdict,'REJECT',inp.value,sel.value).then(()=>{
                          cell.innerHTML='<span class="done">已改判为 '+sel.options[sel.selectedIndex].text+'</span>'; });
                      };
                      cell.appendChild(sel); cell.appendChild(inp); cell.appendChild(okBtn);
                    };
                    cell.appendChild(ok); cell.appendChild(no);
                    tr.appendChild(cell);
                  });
                });
                </script>
                """.replace("__DOC__", docName.replace("\"", ""));
        int i = html.lastIndexOf("</body>");
        return i < 0 ? html + script : html.substring(0, i) + script + html.substring(i);
    }

    private static void handleReview(HttpExchange ex, ReviewStore store) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> form = parseForm(body);
        String doc = form.getOrDefault("doc", "");
        String item = form.getOrDefault("item", "");
        String verdict = form.getOrDefault("verdict", "");
        String decision = form.getOrDefault("decision", "");
        String reason = form.getOrDefault("reason", "");
        String truth = form.getOrDefault("truth", "");
        if (doc.isBlank() || item.isBlank() || decision.isBlank()) {
            respond(ex, 400, "application/json", "{\"error\":\"missing fields\"}");
            return;
        }
        store.append(new ReviewStore.Record(doc, item, verdict, decision, reason, truth, ReviewStore.now()));
        respond(ex, 200, "application/json", "{\"ok\":true}");
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String part : body.split("&")) {
            int k = part.indexOf('=');
            if (k <= 0) {
                continue;
            }
            m.put(URLDecoder.decode(part.substring(0, k), StandardCharsets.UTF_8),
                    URLDecoder.decode(part.substring(k + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private static void respond(HttpExchange ex, int code, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
