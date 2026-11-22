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

    public LlmClient(String baseUrl, String apiKey, String model, Duration timeout, String proxy) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.timeout = timeout;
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
                cfg.get("llm.model", "deepseek-chat"),
                Duration.ofSeconds(cfg.getInt("llm.timeout-seconds", 120)),
                cfg.get("llm.proxy", ""));
    }

    public record Reply(String content, int totalTokens, long elapsedMs) {
    }

    /**
     * @param system   系统提示（可为 null）
     * @param user     用户内容
     * @param jsonMode 是否要求模型只输出 JSON（response_format=json_object）
     */
    public Reply chat(String system, String user, boolean jsonMode) throws IOException, InterruptedException {
        StringBuilder body = new StringBuilder(1024);
        body.append("{\"model\":").append(q(model)).append(",\"temperature\":0,\"max_tokens\":1200,");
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
        if (resp.statusCode() != 200) {
            throw new IOException("HTTP " + resp.statusCode() + " → " + truncate(raw, 400));
        }
        String content = Json.string(raw, "content");
        if (content == null) {
            throw new IOException("响应里没有 content：" + truncate(raw, 400));
        }
        return new Reply(content, Json.integer(raw, "total_tokens", 0), ms);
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
