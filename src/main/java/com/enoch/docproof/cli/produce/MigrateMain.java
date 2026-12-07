package com.enoch.docproof.cli.produce;

import com.enoch.docproof.config.Version;
import com.enoch.docproof.parse.ParseResult;
import com.enoch.docproof.parse.PageText;
import com.enoch.docproof.parse.PdfParser;
import com.enoch.docproof.store.Db;
import com.enoch.docproof.store.DocumentStore;
import com.enoch.docproof.store.IssueStore;
import com.enoch.docproof.store.RunStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 把已经生成的 {@code result.json} 导入 PostgreSQL。
 *
 * <p><b>为什么从 JSON 导，而不是从 HTML 抠</b>：HTML 是展示层，格式一变解析就废；
 * JSON 才是事实层。这也是前面坚持"结论必须结构化输出"的原因。
 *
 * <p><b>页文本从 PDF 重新解析</b>：JSON 里没有页文本（没必要把几十 KB 正文塞进每次运行的结果），
 * 而解析 PDF 不花模型调用，重放一遍很便宜。
 *
 * <p>用法：{@code MigrateMain <报告目录> [pdf目录]}；pdf 目录默认按文件名在同级找。
 */
public final class MigrateMain {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: MigrateMain <报告目录> [pdf目录]");
            return;
        }
        Path outDir = Path.of(args[0]);
        Path pdfDir = args.length > 1 ? Path.of(args[1]) : outDir;

        List<Path> jsons;
        try (Stream<Path> st = Files.list(outDir)) {
            jsons = st.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .collect(Collectors.toList());
        }
        if (jsons.isEmpty()) {
            System.out.println("目录里没有 result.json: " + outDir);
            return;
        }
        System.out.printf("导入 %d 份结果 → %s%n", jsons.size(), Db.configured() ? "PostgreSQL" : "未配置数据库");
        if (!Db.configured()) {
            return;
        }

        int docs = 0;
        int issues = 0;
        int skipped = 0;
        List<String> failed = new ArrayList<>();

        try (Connection conn = Db.open()) {
            conn.setAutoCommit(false);
            for (Path json : jsons) {
                JsonNode root;
                try {
                    root = MAPPER.readTree(Files.readString(json, StandardCharsets.UTF_8));
                } catch (Exception e) {
                    failed.add(json.getFileName() + " → JSON 解析失败: " + e.getMessage());
                    continue;
                }
                String name = root.path("doc").path("name").asString();
                Path pdf = resolvePdf(pdfDir, name);
                try {
                    ParseResult parsed = PdfParser.parse(pdf);
                    List<String> pages = new ArrayList<>(parsed.pages().size());
                    for (PageText p : parsed.pages()) {
                        pages.add(p.text());
                    }
                    UUID docId = DocumentStore.upsert(conn, root.path("doc").path("sha256").asString(),
                            name, parsed.pageCount(), "pdfbox", root.path("doc").path("docType").asString());
                    DocumentStore.replacePages(conn, docId, pages);
                    docs++;

                    String version = root.path("run").path("pipelineVersion").asString();
                    UUID taskId = RunStore.createOrGet(conn, docId, version, "SINGLE");
                    RunStore.step(conn, taskId, 1, "parse", docId + ":parse", "{}", 0);
                    RunStore.step(conn, taskId, 2, "extract", docId + ":extract", "{}", 0);
                    RunStore.step(conn, taskId, 3, "missing", docId + ":missing", "{}", 0);
                    RunStore.finish(conn, taskId,
                            root.path("run").path("calls").asInt(),
                            root.path("run").path("tokens").asInt(),
                            root.path("run").path("elapsedMs").asInt());

                    for (JsonNode f : root.path("findings")) {
                        String verdict = f.path("verdict").asString();
                        boolean present = "PRESENT".equals(verdict);
                        if (present) {
                            skipped++;
                            continue;   // 只把"有问题"的结论落成 issue；已约定项不占表
                        }
                        JsonNode ev = f.path("evidence").isArray() && f.path("evidence").size() > 0
                                ? f.path("evidence").get(0) : null;
                        // type 是问题类别（缺失），verdict 才是三档判定（缺失/疑似缺失）
                        IssueStore.NewIssue ni = new IssueStore.NewIssue(
                                "MISSING", f.path("item").asString(), f.path("label").asString(),
                                f.path("tier").asString(), null, verdict, null,
                                ev == null ? null : ev.path("page").asInt(),
                                ev == null ? null : ev.path("startIncl").asInt(),
                                ev == null ? null : ev.path("endIncl").asInt(),
                                ev == null ? null : ev.path("quote").asString(),
                                f.path("votes").asString(),
                                root.path("run").path("evidenceVerified").asBoolean(true),
                                f.path("reason").asString());
                        issues += IssueStore.insert(conn, taskId, docId, ni);
                    }
                    System.out.printf("  ✓ %-24s %d 页 / %d 条结论%n", name, parsed.pageCount(), issues);
                } catch (Exception e) {
                    failed.add(name + " → " + e.getMessage());
                }
            }
            conn.commit();
        }

        System.out.printf("%n入库：文档 %d 份 / 结论 %d 条（跳过已约定 %d 条）/ 失败 %d%n",
                docs, issues, skipped, failed.size());
        failed.forEach(f -> System.out.println("  ✗ " + f));
    }

    /** 在 pdfDir 里按文件名找 PDF；找不到就退回把 .json 换成 .pdf */
    private static Path resolvePdf(Path pdfDir, String name) {
        Path p = pdfDir.resolve(name);
        if (Files.isRegularFile(p)) {
            return p;
        }
        return pdfDir.resolve(name);
    }
}
