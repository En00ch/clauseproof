package com.enoch.docproof.web;

import com.enoch.docproof.config.Version;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.report.ReportJob;
import com.enoch.docproof.report.ResultJson;
import com.enoch.docproof.store.Db;
import com.enoch.docproof.store.DocumentStore;
import com.enoch.docproof.store.IssueStore;
import com.enoch.docproof.store.RunStore;
import com.enoch.docproof.store.ValueStore;
import com.enoch.docproof.trace.Trace;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 异步任务服务：提交立刻返回 jobId，跑完把结果写库。
 *
 * <p><b>为什么必须异步</b>：一份 2 页合同要 60–90 秒，49 页要几分钟。
 * 同步 HTTP 请求必然超时，而且用户看不到任何进度。
 *
 * <p><b>线程池为什么只有 2 个线程</b>：模型调用是瓶颈且要花钱，
 * 并发开大会把配额打满、也会让日志难以阅读。2 个线程 + 队列在这里是对的。
 *
 * <p><b>重启后 RUNNING 任务会悬空</b>：启动时把它们标成 FAILED，
 * 否则用户会看到永远"运行中"的任务。允许重跑比假装还在跑更诚实。
 */
@Service
public class JobService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(JobService.class);

    /** 任务在内存里的实时状态（只用于展示，事实来源是 task 表） */
    public record JobState(String jobId, UUID taskId, String status, double progress,
                           String message, String error) {
    }

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private final Map<String, JobState> jobs = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final UploadStore uploads = new UploadStore("uploads");
    private final Path reportRoot = Path.of("reports/web");

    /**
     * 提交一份 PDF：落盘 → 建 task → 入队。
     *
     * @return jobId 与 taskId
     */
    public JobState submit(org.springframework.web.multipart.MultipartFile file) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件为空");
        }
        String name = file.getOriginalFilename() == null ? "upload.pdf" : file.getOriginalFilename();
        if (!name.toLowerCase().endsWith(".pdf")) {
            throw new IllegalArgumentException("只接受 PDF");
        }
        UploadStore.Saved saved = uploads.save(file);
        String version = Version.pipeline();

        UUID taskId;
        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);   // 显式事务：JDBC 默认 autocommit=true，直接 commit() 会报错
            // 文档先入库（拿到 doc_id），任务再挂上去
            ParseResult parsed = PdfParser.parse(saved.path());
            UUID docId = DocumentStore.upsert(conn, saved.sha256(), name, parsed.pageCount(),
                    "pdfbox", null);
            List<String> pages = new ArrayList<>(parsed.pages().size());
            for (PageText p : parsed.pages()) {
                pages.add(p.text());
            }
            DocumentStore.replacePages(conn, docId, pages);
            taskId = RunStore.createOrGet(conn, docId, version, "SINGLE");
            // 幂等：这份文档在当前流水线版本下已经跑完 → 不再重复调用模型（等于重复计费）
            if ("DONE".equals(RunStore.status(conn, taskId))) {
                String jobId = UUID.randomUUID().toString();
                jobs.put(jobId, new JobState(jobId, taskId, "DONE", 1, "已完成（命中缓存）", null));
                return jobs.get(jobId);
            }
            RunStore.progress(conn, taskId, RunStore.Status.QUEUED, 0, "已入队");
            conn.commit();
        }

        String jobId = UUID.randomUUID().toString();
        jobs.put(jobId, new JobState(jobId, taskId, "QUEUED", 0, "已入队", null));
        pool.submit(() -> run(jobId, taskId, saved.path(), name, version));
        return jobs.get(jobId);
    }

    private void run(String jobId, UUID taskId, Path pdf, String name, String version) {
        update(jobId, taskId, RunStore.Status.PARSING, 0.1, "解析与抽取", null);
        Trace.reset();
        log.info("任务开始 jobId={} taskId={} file={}", jobId, taskId, name);
        try {
            Path out = reportRoot.resolve(name.replaceAll("\\.pdf$", "") + "-report.html");
            Files.createDirectories(out.toAbsolutePath().getParent());
            long t0 = System.nanoTime();
            ReportJob.Summary summary = ReportJob.run(pdf, out, "contract.yaml");
            long elapsed = (System.nanoTime() - t0) / 1_000_000L;

            update(jobId, taskId, RunStore.Status.CHECKING, 0.9, "写入结论", null);
            persist(taskId, ResultJson.jsonPathFor(out), version);

            try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);   // 显式事务：JDBC 默认 autocommit=true，直接 commit() 会报错
                RunStore.finish(conn, taskId, (int) Trace.totalCalls(),
                        (int) Trace.totalTokens(), (int) elapsed);
                conn.commit();
            }
            update(jobId, taskId, RunStore.Status.DONE, 1, summary.evidenceSummary(), null);
            log.info("任务完成 jobId={} taskId={} 类型={} 页数={} 调用={} tokens={} 耗时={}ms {}",
                    jobId, taskId, summary.docType(), summary.pages(),
                    Trace.totalCalls(), Trace.totalTokens(), elapsed, summary.evidenceSummary());
        } catch (Exception e) {
            try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);   // 显式事务：JDBC 默认 autocommit=true，直接 commit() 会报错
                RunStore.fail(conn, taskId, e.getMessage());
                conn.commit();
            } catch (Exception ignore) {
                // 写库也失败时，至少让内存状态反映失败
            }
            // 必须打栈：只存 message 的话，线上排查只能看到一句 "replacement is null"
            log.error("任务失败 jobId={} taskId={} file={}", jobId, taskId, name, e);
            update(jobId, taskId, RunStore.Status.FAILED, 1, "失败", e.getMessage());
        }
    }

    /** 把报告 JSON 里的结论写进 issue 表（与 MigrateMain 同一套映射） */
    private void persist(UUID taskId, Path json, String version) throws Exception {
        JsonNode root = MAPPER.readTree(Files.readString(json, StandardCharsets.UTF_8));
        String sha = root.path("doc").path("sha256").asString();
        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);   // 显式事务：JDBC 默认 autocommit=true，直接 commit() 会报错
            DocumentStore.Doc doc = DocumentStore.find(conn, sha);
            if (doc == null) {
                throw new IllegalStateException("文档未入库: " + sha);
            }
            // 字段值先入库：页面要靠它说清"金额多少、怎么付款"
            java.util.List<ValueStore.Value> vals = new java.util.ArrayList<>();
            for (JsonNode v : root.path("values")) {
                vals.add(new ValueStore.Value(v.path("field").asString(), v.path("value").asString(),
                        v.path("kind").asString(), v.path("status").asString(),
                        v.path("source").asString(),
                        v.hasNonNull("page") ? v.path("page").asInt() : null,
                        v.hasNonNull("startIncl") ? v.path("startIncl").asInt() : null,
                        v.hasNonNull("endIncl") ? v.path("endIncl").asInt() : null,
                        v.path("quote").asString()));
            }
            ValueStore.replace(conn, doc.id(), vals);

            for (JsonNode f : root.path("findings")) {
                String verdict = f.path("verdict").asString();
                // PRESENT 也要入库：页面要能说"7 项里 6 项已约定"，
                // 否则干净合同看起来像"什么都没查"
                JsonNode ev = f.path("evidence").isArray() && f.path("evidence").size() > 0
                        ? f.path("evidence").get(0) : null;
                IssueStore.insert(conn, taskId, doc.id(), new IssueStore.NewIssue(
                        "MISSING", f.path("item").asString(), f.path("label").asString(),
                        f.path("tier").asString(), null, verdict, null,
                        ev == null ? null : ev.path("page").asInt(),
                        ev == null ? null : ev.path("startIncl").asInt(),
                        ev == null ? null : ev.path("endIncl").asInt(),
                        ev == null ? null : ev.path("quote").asString(),
                        f.path("votes").asString(),
                        root.path("run").path("evidenceVerified").asBoolean(true),
                        f.path("reason").asString()));
            }
            // 矛盾单独落成 type=CONFLICT 的 issue：它和"缺失"是两类问题，
            // 但共用同一张表——页面按 type 分区展示即可，不必再建表
            int ci = 0;
            for (JsonNode c : root.path("conflicts")) {
                JsonNode a = c.path("a");
                ci++;
                IssueStore.insert(conn, taskId, doc.id(), new IssueStore.NewIssue(
                        "CONFLICT", "conflict-" + c.path("ruleId").asString() + "-" + ci,
                        "矛盾", "core", null, null, null,
                        a.path("page").asInt(), a.path("startIncl").asInt(), a.path("endIncl").asInt(),
                        a.path("text").asString(), null, true, c.path("note").asString()));
            }

            // 歧义列举：只对"疑似缺失"跑（通常 1-2 条）。
            // 为什么只对疑似：确定缺失/已约定没有"两种读法"可列，跑了是浪费。
            com.enoch.docproof.ambiguity.AmbiguityLister lister =
                    new com.enoch.docproof.ambiguity.AmbiguityLister(
                            com.enoch.docproof.llm.LlmClient.fromConfig(), new int[1]);
            java.util.Set<String> done = new java.util.HashSet<>();
            for (JsonNode f : root.path("findings")) {
                if (!"SUSPECT".equals(f.path("verdict").asString())) {
                    continue;
                }
                String item = f.path("item").asString();
                if (!done.add(item)) {
                    continue;
                }
                JsonNode ev = f.path("evidence").isArray() && f.path("evidence").size() > 0
                        ? f.path("evidence").get(0) : null;
                String quote = ev == null ? null : ev.path("quote").asString();
                if (quote == null || quote.isBlank()) {
                    continue;
                }
                Trace.stage("ambiguity:" + item);
                var listing = lister.list(quote);
                if (!listing.ambiguous()) {
                    continue;
                }
                List<Map<String, Object>> readings = new ArrayList<>();
                for (var r : listing.readings()) {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("reading", r.reading());
                    m.put("impact", r.impact());
                    readings.add(m);
                }
                IssueStore.saveAmbiguities(conn, taskId, item,
                        MAPPER.writeValueAsString(Map.of("readings", readings)));
            }

            RunStore.step(conn, taskId, 1, "parse", doc.id() + ":parse", "{}", 0);
            RunStore.step(conn, taskId, 2, "extract", doc.id() + ":extract", "{}", 0);
            RunStore.step(conn, taskId, 3, "missing", doc.id() + ":missing", "{}", 0);
            conn.commit();
        }
    }

    private void update(String jobId, UUID taskId, RunStore.Status status, double progress,
                        String message, String error) {
        jobs.put(jobId, new JobState(jobId, taskId, status.name(), progress, message, error));
        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);   // 显式事务：JDBC 默认 autocommit=true，直接 commit() 会报错
            RunStore.progress(conn, taskId, status, progress, message);
            conn.commit();
        } catch (Exception ignore) {
            // 进度写库失败不影响任务本身
        }
    }

    public JobState job(String jobId) {
        return jobs.get(jobId);
    }

    /**
     * 结果：从库里读，不依赖内存——进程重启也能查历史。
     *
     * <p>每条结论额外带 {@code pre/hit/post} 三段：服务端按偏移从 page 表切好，
     * 前端只负责显示。**偏移换算只留在一处**，免得前后端各算一套、迟早对不上。
     */
    public Map<String, Object> result(UUID taskId) throws Exception {
        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);   // 显式事务：JDBC 默认 autocommit=true
            List<Map<String, Object>> list = IssueStore.listByTask(conn, taskId);
            int[] c = IssueStore.counts(conn, taskId);
            UUID docId = RunStore.docIdOf(conn, taskId);
            java.util.Map<Integer, String> pageCache = new java.util.HashMap<>();
            if (docId != null) {
                for (Map<String, Object> f : list) {
                    Object pageObj = f.get("page");
                    Object startObj = f.get("startIncl");
                    Object endObj = f.get("endIncl");
                    if (!(pageObj instanceof Number p) || !(startObj instanceof Number s)
                            || !(endObj instanceof Number e)) {
                        continue;
                    }
                    int page = p.intValue();
                    int start = s.intValue();
                    int end = e.intValue();
                    String text = pageCache.computeIfAbsent(page, pn -> {
                        try {
                            return pageText(conn, docId, pn);
                        } catch (Exception ex) {
                            return "";
                        }
                    });
                    if (text == null || text.isEmpty() || end + 1 > text.length()
                            || start < 0 || start >= text.length()) {
                        continue;
                    }
                    f.put("pre", flat(text.substring(Math.max(0, start - 60), start)));
                    f.put("hit", flat(text.substring(start, end + 1)));
                    f.put("post", flat(text.substring(end + 1, Math.min(text.length(), end + 41))));
                }
            }
            java.util.List<Map<String, Object>> values = docId == null
                    ? java.util.List.of() : ValueStore.list(conn, docId);
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("taskId", taskId.toString());
            out.put("values", values);
            out.put("findings", list);
            out.put("missing", c[0]);
            out.put("suspect", c[1]);
            // 出处命中：带锚点的结论里，证据能回原文的比例。
            // 只统计"有锚点"的结论——没有引文的结论谈不上命中，不能算进分母。
            int withAnchor = 0;
            int verified = 0;
            for (Map<String, Object> f : list) {
                if (f.get("page") == null) {
                    continue;
                }
                withAnchor++;
                if (Boolean.TRUE.equals(f.get("evidenceVerified"))) {
                    verified++;
                }
            }
            Map<String, Object> evidence = new java.util.LinkedHashMap<>();
            evidence.put("verified", verified);
            evidence.put("total", withAnchor);
            out.put("evidence", evidence);
            double[] cost = RunStore.costOf(conn, taskId);
            // 成本估算：用配置的混合单价，不假装精确，页面显示"约 ¥x"
            double pricePerM = parseDouble(com.enoch.docproof.config.AppConfig.get()
                    .get("llm.price-per-1m-tokens", "2.0"), 2.0);
            Map<String, Object> costMap = new java.util.LinkedHashMap<>();
            costMap.put("calls", (int) cost[0]);
            costMap.put("tokens", (int) cost[1]);
            costMap.put("elapsedMs", (int) cost[2]);
            costMap.put("cny", ((int) cost[1]) / 1_000_000.0 * pricePerM);
            out.put("cost", costMap);

            // 页数：右侧面板的"第 n 页 / 共 m 页"要用
            try (var ps = conn.prepareStatement("select page_count from doc where doc_id = ?")) {
                ps.setObject(1, docId);
                try (var rs = ps.executeQuery()) {
                    if (rs.next()) {
                        out.put("pages", rs.getInt(1));
                    }
                }
            }
            return out;
        }
    }

    /**
     * 某一页的原文。右侧原文面板用：整页文本 + 页号，
     * 高亮区间由结论里的 start/end 提供（同一套坐标，不在前端重算）。
     */
    public Map<String, Object> pageText(UUID taskId, int pageNo) throws Exception {
        try (Connection conn = Db.open()) {
            UUID docId = RunStore.docIdOf(conn, taskId);
            if (docId == null) {
                throw new IllegalStateException("任务不存在或没有关联文档");
            }
            String text = pageText(conn, docId, pageNo);
            if (text == null || text.isEmpty()) {
                throw new IllegalStateException("第 " + pageNo + " 页没有文本");
            }
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("page", pageNo);
            out.put("text", text);
            return out;
        }
    }

    private static double parseDouble(String s, double dflt) {
        try {
            return Double.parseDouble(s.trim());
        } catch (Exception e) {
            return dflt;
        }
    }

    /**
     * 最近的检查记录（历史列表用）。
     *
     * <p>只列 DONE 的任务：失败的任务对用户没有价值，点进去也只有一行错误。
     * 计数用子查询而不是 JOIN——issue 与 pair_topic 会形成笛卡尔积，数字会翻倍。
     */
    public java.util.List<Map<String, Object>> recent(int limit) throws Exception {
        try (Connection conn = Db.open()) {
            String sql = """
                    select t.task_id, t.kind, t.calls, t.elapsed_ms, t.created_at,
                           (select file_name from doc where doc_id = t.doc_ids[1]) as name,
                           (select count(*) from issue i
                             where i.task_id = t.task_id and i.verdict = 'MISSING') as missing,
                           (select count(*) from issue i
                             where i.task_id = t.task_id and i.verdict = 'SUSPECT') as suspect,
                           (select count(*) from pair_topic p
                             where p.task_id = t.task_id and p.verdict <> 'IRRELEVANT') as changed
                      from task t
                     where t.status = 'DONE'
                     order by t.created_at desc
                     limit ?
                    """;
            java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
            try (var ps = conn.prepareStatement(sql)) {
                ps.setInt(1, Math.max(1, Math.min(limit, 100)));
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> m = new java.util.LinkedHashMap<>();
                        m.put("taskId", rs.getString("task_id"));
                        m.put("kind", rs.getString("kind"));
                        m.put("name", rs.getString("name"));
                        m.put("calls", rs.getInt("calls"));
                        m.put("elapsedMs", rs.getInt("elapsed_ms"));
                        m.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
                        m.put("missing", rs.getInt("missing"));
                        m.put("suspect", rs.getInt("suspect"));
                        m.put("changed", rs.getInt("changed"));
                        out.add(m);
                    }
                }
            }
            return out;
        }
    }

    private static String pageText(Connection conn, UUID docId, int pageNo) throws Exception {
        try (var ps = conn.prepareStatement(
                "SELECT text FROM page WHERE doc_id = ? AND page_no = ?")) {
            ps.setObject(1, docId);
            ps.setInt(2, pageNo);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "";
            }
        }
    }

    private static String flat(String s) {
        return s.replace("\n", " ").replace("\r", " ");
    }
}
