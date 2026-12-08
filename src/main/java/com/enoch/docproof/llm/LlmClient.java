package com.enoch.docproof.llm;

import com.enoch.docproof.config.AppConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import com.enoch.docproof.trace.Trace;

/**
 * 最小可用的 LLM 客户端：OpenAI 兼容的 /chat/completions。
 * <p>
 * <b>配置不写死在代码里</b>：从 {@code .llm.properties} 读（已 gitignore），
 * 也可用环境变量 {@code LLM_API_KEY} / {@code LLM_BASE_URL} / {@code LLM_MODEL} 覆盖。
 * <p>
 * 只做一件事：发一轮对话，拿回 content 字符串 + token 数。不重试、不缓存、不记 trace——
 * 那些是 L7 保障层的事，这里保持"笨"。
 */
public final class LlmClient {


    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final HttpClient http;
    private final Duration timeout;
    private final int maxTokens;

    public LlmClient(String baseUrl, String apiKey, String model, Duration timeout, String proxy, int maxTokens) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.timeout = timeout;
        this.maxTokens = maxTokens;
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20));
        if (proxy != null && !proxy.isBlank()) {
            String[] hp = proxy.split(":");
            b.proxy(ProxySelector.of(new InetSocketAddress(hp[0], Integer.parseInt(hp[1]))));
        }
        this.http = b.build();
    }

    /** 从 application.yml + application-{profile}.yml / 环境变量装配 */
    public static LlmClient fromConfig() {
        AppConfig cfg = AppConfig.get();
        String key = cfg.get("llm.api-key", null);
        if (key == null || key.isBlank()) {
            throw new IllegalStateException(
                    "缺 llm.api-key：填 src/main/resources/application-local.yml，"
                            + "或设环境变量 LLM_API_KEY");
        }
        return new LlmClient(
                cfg.get("llm.base-url", "https://api.deepseek.com"),
                key,
                cfg.get("llm.model", "deepseek-v4-pro"),
                Duration.ofSeconds(cfg.getInt("llm.timeout-seconds", 120)),
                cfg.get("llm.proxy", ""),
                cfg.getInt("llm.max-tokens", 3000));
    }

    public record Reply(String content, int totalTokens, long elapsedMs) {
    }

    /**
     * @param system   系统提示（可为 null）
     * @param user     用户内容
     * @param jsonMode 是否要求模型只输出 JSON（response_format=json_object）
     */
    /**
     * 调模型；<b>失败自动重试</b>。
     *
     * <p><b>为什么必须重试</b>：一次报告要 20+ 次串行调用，任何一次网络抖动
     * 都会让整份文档失败——真实网络下这是常态，不重试等于不可用。
     *
     * <p><b>为什么 4xx 不重试</b>：参数错误、鉴权失败重试一百次也一样，只会拖长失败。
     *
     * <p>失败的调用也记账（token 记 0），否则"合计调用"会少算，让人误以为很省。
     */
    public Reply chat(String system, String user, boolean jsonMode) throws IOException, InterruptedException {
        int attempts = 3;
        IOException last = null;
        for (int i = 1; i <= attempts; i++) {
            try {
                return chat0(system, user, jsonMode);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            } catch (IOException e) {
                Trace.record(0, 0);
                last = e;
                if (String.valueOf(e.getMessage()).contains("HTTP 4")) {
                    throw e;   // 4xx 重试无意义
                }
                if (i < attempts) {
                    try {
                        Thread.sleep(800L * i);   // 0.8s、1.6s 退避
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ie;
                    }
                }
            }
        }
        throw last == null ? new IOException("调用失败") : last;
    }

    private Reply chat0(String system, String user, boolean jsonMode) throws IOException, InterruptedException {
        StringBuilder body = new StringBuilder(1024);
        body.append("{\"model\":").append(q(model)).append(",\"temperature\":0,\"max_tokens\":").append(maxTokens).append(",");
        if (jsonMode) {
            body.append("\"response_format\":{\"type\":\"json_object\"},");
        }
        body.append("\"messages\":[");
        if (system != null && !system.isBlank()) {
            body.append("{\"role\":\"system\",\"content\":").append(q(system)).append("},");
        }
        body.append("{\"role\":\"user\",\"content\":").append(q(user)).append("}]}");

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();

        long t0 = System.nanoTime();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        long ms = (System.nanoTime() - t0) / 1_000_000L;

        String raw = resp.body();
        if (Boolean.getBoolean("llm.debug")) {
            System.err.println("[llm-http] " + (raw.length() > 1200 ? raw.substring(0, 1200) + "..." : raw));
        }
        if (resp.statusCode() != 200) {
            throw new IOException("HTTP " + resp.statusCode() + " → " + truncate(raw, 400));
        }
        // finish_reason=length 说明输出被截断：content 是残缺 JSON，绝不能当有效结果解析
        String finish = Json.string(raw, "finish_reason");
        if ("length".equals(finish)) {
            throw new IOException("模型输出被截断（finish_reason=length，max_tokens 不足）："
                    + truncate(raw, 160));
        }
        String content = Json.string(raw, "content");
        if (content == null || content.isBlank()) {
            // 空 content 绝不能当成"模型没找到答案"——很可能是思维链把 token 吃光了。
            throw new IOException("模型返回空 content（finish_reason=" + finish
                    + "，可能是 max_tokens 不足）：" + truncate(raw, 200));
        }
        int tokens = Json.integer(raw, "total_tokens", 0);
        // 记账：由调用方用 Trace.stage(...) 打标，这里只负责归集
        Trace.record(tokens, ms);
        return new Reply(content, tokens, ms);
    }

    private static String q(String s) {
        return Json.quote(s);
    }

    private static String truncate(String s, int n) {
        return s == null ? "" : (s.length() <= n ? s : s.substring(0, n) + "…");
    }

    private static String firstNonBlank(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
