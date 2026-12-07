package com.enoch.docproof.cli.dev;

import com.enoch.docproof.llm.LlmClient;

/**
 * 连通性自检：一次最小调用，确认 key / base-url / 网络都通。
 * <p>用法：{@code java -cp ... LlmSmokeMain}
 */
public final class LlmSmokeMain {

    public static void main(String[] args) throws Exception {
        LlmClient c = LlmClient.fromConfig();
        System.out.println("调用模型…");
        LlmClient.Reply r = c.chat(
                "你是一个只输出 JSON 的助手。",
                "用 JSON 回答：{\"ok\":true,\"echo\":\"收到\"}",
                true);
        System.out.println("--- 模型返回 ---");
        System.out.println(r.content());
        System.out.println("--- 统计 ---");
        System.out.println("tokens=" + r.totalTokens() + "  ms=" + r.elapsedMs());
    }
}
