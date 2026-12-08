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
        } catch (Exception e) {
            try (Connection conn = Db.open()) {
                conn.setAutoCommit(false);
                RunStore.fail(conn, taskId, String.valueOf(e.getMessage()));
                conn.commit();
            } catch (Exception ignore) {
                // 写库失败也要让内存状态反映失败
            }
            update(jobId, taskId, RunStore.Status.FAILED, 1, "失败", String.valueOf(e.getMessage()));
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

    /** 读结果 JSON（文件即事实，重跑会覆盖） */
    public Map<String, Object> result(UUID taskId) throws Exception {
        Path json = reportRoot.resolve("pair-" + taskId + ".json");
        if (!Files.exists(json)) {
            throw new IllegalStateException("结果还没生成");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = MAPPER.readValue(Files.readString(json, StandardCharsets.UTF_8),
                Map.class);
        return m;
    }
}
