package com.enoch.docproof.web;

import com.enoch.docproof.clause.ClauseType;
import com.enoch.docproof.config.Version;
import com.enoch.docproof.investigate.ChangeJudge;
import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.report.PairReportBuilder;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.store.Db;
import com.enoch.docproof.store.DocumentStore;
import com.enoch.docproof.store.RunStore;
import com.enoch.docproof.store.PairTopicStore;
import com.enoch.docproof.trace.Trace;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 配对任务：主合同 + 补充协议 → 逐主题判定（矛盾 / 变更 / 新增 / 无关）。
 *
 * <p><b>和单文档任务的差别</b>：单文档查"该有的有没有"；配对查"改了什么、
 * 改完之后还有哪些条款没跟着改"。
 *
 * <p>结果先落 JSON 文件（reports/web/pair-*.json），暂不拆表——
 * 配对结论的结构（主题 + 四类 + 证据对）和单文档的 issue 不是一回事，
 * 急着塞进同一张表反而会把 schema 撑歪。
 */
@Service
public class PairJobService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(PairJobService.class);

    /** 任务状态（内存，事实来源是 task 表） */
    public record PairState(String jobId, UUID taskId, String status, double progress,
                            String message, String error) {
    }

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private final Map<String, PairState> jobs = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final UploadStore uploads = new UploadStore("uploads");
    private final Path reportRoot = Path.of("reports/web");

    /**
     * 提交一对文件：落盘 → 两份文档入库 → 建 PAIR 任务 → 入队。
     */
    public PairState submit(org.springframework.web.multipart.MultipartFile main,
                            org.springframework.web.multipart.MultipartFile supp) throws Exception {
        if (main == null || main.isEmpty() || supp == null || supp.isEmpty()) {
            throw new IllegalArgumentException("需要两份 PDF（主合同 + 补充协议）");
        }
        UploadStore.Saved a = uploads.save(main);
        UploadStore.Saved b = uploads.save(supp);
        String version = Version.pipeline();

        UUID taskId;
        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);
            UUID docA = upsertDoc(conn, a);
            UUID docB = upsertDoc(conn, b);
            taskId = RunStore.createOrGetPair(conn, docA, docB, version);
            RunStore.progress(conn, taskId, RunStore.Status.QUEUED, 0, "已入队");
            conn.commit();
        }

        String jobId = UUID.randomUUID().toString();
        jobs.put(jobId, new PairState(jobId, taskId, "QUEUED", 0, "已入队", null));
        pool.submit(() -> run(jobId, taskId, a, b, version));
        return jobs.get(jobId);
    }

    private UUID upsertDoc(Connection conn, UploadStore.Saved saved) throws Exception {
        ParseResult parsed = PdfParser.parse(saved.path());
        UUID docId = DocumentStore.upsert(conn, saved.sha256(), saved.originalName(),
                parsed.pageCount(), "pdfbox", null);
        List<String> pages = new ArrayList<>(parsed.pages().size());
        for (PageText p : parsed.pages()) {
            pages.add(p.text());
        }
        DocumentStore.replacePages(conn, docId, pages);
        return docId;
    }

    private void run(String jobId, UUID taskId, UploadStore.Saved main, UploadStore.Saved supp,
                     String version) {
        update(jobId, taskId, RunStore.Status.INVESTIGATING, 0.2, "逐主题比对", null);
        Trace.reset();
        log.info("配对任务开始 jobId={} taskId={} main={} supp={}",
                jobId, taskId, main.originalName(), supp.originalName());
        try {
            // 两份文件按各自哈希存在不同分片目录，而检索器要求同一目录：
            // 每对任务建一个工作目录，把两份复制成 main.pdf / supp.pdf
            Path work = Path.of("uploads", "pairs", taskId.toString()).toAbsolutePath();
            Files.createDirectories(work);
            Path mainCopy = work.resolve("main.pdf");
            Path suppCopy = work.resolve("supp.pdf");
            Files.copy(main.path(), mainCopy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Files.copy(supp.path(), suppCopy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            String mainName = "main.pdf";
            String suppName = "supp.pdf";
            DocSearcher searcher = DocSearcher.index(work, List.of(mainName, suppName));
            LlmClient llm = LlmClient.fromConfig();
            List<String> topics = List.of("金额", "付款", "期限", "验收", "违约", "主体", "租赁", "质保");
            int[] calls = new int[1];
            // 调查循环：只在"证据不足"或"判为无关但两侧都有命中"时触发（见 PairReportBuilder）
            com.enoch.docproof.investigate.InvestigationAgent agent =
                    new com.enoch.docproof.investigate.InvestigationAgent(llm, searcher, mainName, suppName);
            List<PairReportBuilder.TopicResult> results = PairReportBuilder.collect(
                    searcher, new ClauseType(llm), new ChangeJudge(llm),
                    mainName, suppName,
                    topics, 3, calls, agent);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("taskId", taskId.toString());
            out.put("mainDoc", main.originalName());
            out.put("suppDoc", supp.originalName());
            List<Map<String, Object>> items = new ArrayList<>();
            for (PairReportBuilder.TopicResult r : results) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("topic", r.topic());
                m.put("verdict", String.valueOf(r.verdict()));
                m.put("reason", r.reason());
                m.put("risk", r.risk());
                m.put("votes", r.votes());
                m.put("unanimous", r.unanimous());
                List<Map<String, Object>> mainEv = new ArrayList<>();
                for (var h : r.main()) {
                    mainEv.add(Map.of("page", h.page(), "quote", h.quote()));
                }
                List<Map<String, Object>> suppEv = new ArrayList<>();
                for (var h : r.supp()) {
                    suppEv.add(Map.of("page", h.page(), "quote", h.quote()));
                }
                m.put("mainEvidence", mainEv);
                m.put("suppEvidence", suppEv);
                // 调查循环的结论单独放：它是多步推断，证据等级低于上面的判定
                m.put("agentAnswer", r.agentAnswer());
                m.put("agentTrigger", r.agentTrigger());
                m.put("agentSteps", r.agentSteps() == null ? 0 : r.agentSteps().size());
                items.add(m);
            }
            out.put("topics", items);
            out.put("calls", Trace.totalCalls());
            out.put("tokens", Trace.totalTokens());

            // 入库：DB 才是事实来源（可查历史、可统计），JSON 只是留档
            List<PairTopicStore.Row> rows = new ArrayList<>();
            for (PairReportBuilder.TopicResult r : results) {
                var me = r.main().isEmpty() ? null : r.main().get(0);
                var se = r.supp().isEmpty() ? null : r.supp().get(0);
                // 存每侧最多 2 条：判官可能引用了第二句，只存第一条会让"核对"对不上锚点
                String mainQuote = joinQuotes(r.main());
                String suppQuote = joinQuotes(r.supp());
                String caveat = r.caveat();
                // 交叉校验：判"新增"但主合同其实提到过该主题 → 结论可疑，标注出来
                if ("NEW".equals(String.valueOf(r.verdict()))) {
                    int hits = mainMentions(searcher, mainName, r.topic());
                    if (hits > 0) {
                        String note = "主合同对该主题有 " + hits + " 处表述，判为「新增」可能不准确，需人工确认";
                        caveat = (caveat == null || caveat.isBlank()) ? note : caveat + "；" + note;
                    }
                }
                rows.add(new PairTopicStore.Row(r.topic(), String.valueOf(r.verdict()),
                        r.reason(), r.risk(), caveat, r.votes(), r.unanimous(),
                        r.main().size(), r.supp().size(),
                        me == null ? null : me.page(), mainQuote,
                        se == null ? null : se.page(), suppQuote,
                        r.agentAnswer(), r.agentTrigger(),
                        r.agentSteps() == null ? 0 : r.agentSteps().size()));
            }
            try (Connection dbc = Db.open()) {
                dbc.setAutoCommit(false);
                PairTopicStore.replace(dbc, taskId, rows);
                dbc.commit();
            }

            Path json = reportRoot.resolve("pair-" + taskId + ".json");
            Files.createDirectories(json.toAbsolutePath().getParent());
            Files.writeString(json, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out),
                    StandardCharsets.UTF_8);

            try (Connection conn = Db.open()) {
                conn.setAutoCommit(false);
                RunStore.finish(conn, taskId, (int) Trace.totalCalls(),
                        (int) Trace.totalTokens(), 0);
                RunStore.step(conn, taskId, 1, "pair", taskId + ":pair", "{}", 0);
                conn.commit();
            }
            update(jobId, taskId, RunStore.Status.DONE, 1, "完成", null);
            log.info("配对任务完成 jobId={} taskId={} 主题={} 调用={} tokens={}",
                    jobId, taskId, results.size(), Trace.totalCalls(), Trace.totalTokens());
        } catch (Exception e) {
            try (Connection conn = Db.open()) {
                conn.setAutoCommit(false);
                RunStore.fail(conn, taskId, String.valueOf(e.getMessage()));
                conn.commit();
            } catch (Exception ignore) {
                // 写库失败也要让内存状态反映失败
            }
            log.error("配对任务失败 jobId={} taskId={}", jobId, taskId, e);
            update(jobId, taskId, RunStore.Status.FAILED, 1, "失败", String.valueOf(e.getMessage()));
        }
    }

    /** 每侧最多 2 条，带页码前缀；页面按 "‖" 拆分显示 */
    private static String joinQuotes(List<com.enoch.docproof.retrieve.DocSearcher.Hit> hits) {
        if (hits == null || hits.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hits.size() && i < 2; i++) {
            var h = hits.get(i);
            if (i > 0) {
                sb.append(" ‖ ");
            }
            sb.append("p").append(h.page()).append(": ")
              .append(h.quote().replace("\n", " ").strip());
        }
        return sb.toString();
    }

    /** 主题在主合同里出现几次（用于交叉校验"新增"判定） */
    private static int mainMentions(DocSearcher searcher, String mainName, String topic) {
        try {
            return searcher.search(topic, mainName, 3).size();
        } catch (Exception e) {
            return 0;
        }
    }

    private void update(String jobId, UUID taskId, RunStore.Status status, double progress,
                        String message, String error) {
        jobs.put(jobId, new PairState(jobId, taskId, status.name(), progress, message, error));
        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);
            RunStore.progress(conn, taskId, status, progress, message);
            conn.commit();
        } catch (Exception ignore) {
            // 进度写库失败不影响任务
        }
    }

    public PairState job(String jobId) {
        return jobs.get(jobId);
    }

    /**
     * 读配对结果：<b>从库里读</b>。
     * <p>文件只是留档，进程重启或换机器后库里还能查——这正是把结果入库的目的。
     */
    public Map<String, Object> result(UUID taskId) throws Exception {
        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);
            List<Map<String, Object>> topics = PairTopicStore.list(conn, taskId);
            if (topics.isEmpty()) {
                throw new IllegalStateException("结果还没生成");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("taskId", taskId.toString());
            // 两份文档名：从 task.doc_ids 按数组顺序取（[1] 主合同、[2] 补充协议）
            try (var ps = conn.prepareStatement(
                    "select d.file_name from task t "
                            + "join lateral unnest(t.doc_ids) with ordinality as x(doc_id, ord) on true "
                            + "join doc d on d.doc_id = x.doc_id "
                            + "where t.task_id = ? order by x.ord")) {
                ps.setObject(1, taskId);
                try (var rs = ps.executeQuery()) {
                    if (rs.next()) {
                        out.put("mainDoc", rs.getString(1));
                    }
                    if (rs.next()) {
                        out.put("suppDoc", rs.getString(1));
                    }
                }
            }
            out.put("topics", topics);
            double[] cost = RunStore.costOf(conn, taskId);
            out.put("calls", (int) cost[0]);
            out.put("tokens", (int) cost[1]);
            return out;
        }
    }
}
