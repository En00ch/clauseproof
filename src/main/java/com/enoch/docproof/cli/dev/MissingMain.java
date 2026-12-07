package com.enoch.docproof.cli.dev;

import com.enoch.docproof.llm.LlmClient;
import com.enoch.docproof.missing.MissingInvestigator;
import com.enoch.docproof.missing.MissingInvestigator.Finding;
import com.enoch.docproof.retrieve.DocSearcher;
import com.enoch.docproof.retrieve.DocSearcher.Hit;
import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.schema.SchemaLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * L3 缺失检测的命令行入口。
 * <p>用法：{@code MissingMain <pdf> [schema=contract.yaml]}
 * <p>输出三档结论：MISSING（关键词 0 命中）/ SUSPECT（命中但没真正约定）/ PRESENT（不打印）。
 */
public final class MissingMain {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: MissingMain <pdf> [schema=contract.yaml]");
            return;
        }
        Path pdf = Path.of(args[0]);
        String schemaName = args.length > 1 ? args[1] : "contract.yaml";
        if (!Files.isRegularFile(pdf)) {
            System.out.println("找不到文件: " + pdf);
            return;
        }

        DocSchema schema = SchemaLoader.loadResource(schemaName);
        String name = pdf.getFileName().toString();

        // 只索引这一份：缺失检测是单文档任务
        DocSearcher searcher = DocSearcher.index(pdf.getParent(), List.of(name));
        int[] calls = new int[1];
        MissingInvestigator inv = new MissingInvestigator(LlmClient.fromConfig(), calls);

        List<Finding> findings = inv.check(schema, searcher, name);

        System.out.printf("文档: %s   清单项: %d   模型调用: %d%n%n",
                name, schema.missingCheck().size(), calls[0]);
        int missing = 0;
        int suspect = 0;
        for (Finding f : findings) {
            switch (f.status()) {
                case MISSING -> missing++;
                case SUSPECT -> suspect++;
                default -> {
                }
            }
            String tag = switch (f.status()) {
                case MISSING -> "缺失    ";
                case SUSPECT -> "疑似缺失";
                case PRESENT -> "已约定  ";
            };
            System.out.printf("%s %-10s %-7s %s%n", tag, f.label(),
                    f.votes().isEmpty() ? "" : f.votes(),
                    f.reason());
            for (Hit h : f.evidence()) {
                String q = h.quote().replace("\n", " ");
                if (q.length() > 92) {
                    q = q.substring(0, 92) + "…";
                }
                System.out.printf("        p%-3d [%4d,%4d] %s%n", h.page(), h.startIncl(), h.endIncl(), q);
            }
        }
        System.out.printf("%n汇总: 缺失 %d 项 / 疑似缺失 %d 项 / 成立 %d 项%n",
                missing, suspect, findings.size() - missing - suspect);
    }
}
