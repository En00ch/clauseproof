package com.enoch.docproof.config;

import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 读 Spring Boot 风格的分环境配置，供<b>命令行工具</b>使用。
 * <p>为什么要自己读：{@code ParseReportMain} 这类工具是 {@code java -cp} 直接跑的，
 * 没有 Spring 容器。等以后加 Web 层，Spring 会原生读同一批文件，无需改动。
 * <p>
 * 解析顺序（后者覆盖前者）：
 * <ol>
 *   <li>{@code application.yml}</li>
 *   <li>{@code application-{profile}.yml}（profile 默认取 {@code spring.profiles.default}）</li>
 *   <li>环境变量（{@code llm.api-key} ← {@code LLM_API_KEY}）</li>
 * </ol>
 * 然后统一解析 {@code ${VAR:default}} 占位符。
 */
public final class AppConfig {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?}");

    private static volatile AppConfig instance;

    private final Map<String, String> props;

    private AppConfig(Map<String, String> props) {
        this.props = props;
    }

    public static AppConfig get() {
        if (instance == null) {
            synchronized (AppConfig.class) {
                if (instance == null) {
                    instance = load();
                }
            }
        }
        return instance;
    }

    public String get(String key, String dflt) {
        String v = props.get(key);
        return (v == null || v.isBlank()) ? dflt : v;
    }

    public int getInt(String key, int dflt) {
        try {
            return Integer.parseInt(get(key, String.valueOf(dflt)));
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    /** 便于测试时注入 */
    static AppConfig of(Map<String, String> raw) {
        return new AppConfig(resolveAll(raw));
    }

    private static AppConfig load() {
        Map<String, Object> merged = new LinkedHashMap<>();
        deepMerge(merged, readYaml("application.yml"));

        String profile = resolveProfile(merged);
        if (profile != null && !profile.isBlank()) {
            Map<String, Object> over = readYaml("application-" + profile.trim() + ".yml");
            if (over != null) {
                deepMerge(merged, over);
            }
        }

        Map<String, String> flat = new LinkedHashMap<>();
        flatten("", merged, flat);

        // 环境变量覆盖：llm.api-key ← LLM_API_KEY
        for (String key : new java.util.ArrayList<>(flat.keySet())) {
            String env = envName(key);
            String v = System.getenv(env);
            if (v != null && !v.isBlank()) {
                flat.put(key, v);
            }
        }
        return new AppConfig(resolveAll(flat));
    }

    /** 显式 active 优先；否则用 application.yml 里的 spring.profiles.default */
    private static String resolveProfile(Map<String, Object> merged) {
        String active = System.getProperty("spring.profiles.active");
        if (active == null || active.isBlank()) {
            active = System.getenv("SPRING_PROFILES_ACTIVE");
        }
        if (active != null && !active.isBlank()) {
            return active.split(",")[0];
        }
        Object dft = lookup(merged, "spring.profiles.default");
        return dft == null ? null : dft.toString();
    }

    private static Map<String, String> resolveAll(Map<String, String> raw) {
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            out.put(e.getKey(), resolve(e.getValue(), raw));
        }
        return out;
    }

    private static String resolve(String value, Map<String, String> raw) {
        if (value == null || !value.contains("${")) {
            return value;
        }
        Matcher m = PLACEHOLDER.matcher(value);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String name = m.group(1).trim();
            String dft = m.group(2);
            String v = raw.get(name);
            if (v == null || v.isBlank()) {
                v = System.getenv(envName(name));
            }
            if (v == null || v.isBlank()) {
                v = dft;
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String envName(String key) {
        return key.replace('.', '_').replace('-', '_').toUpperCase();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readYaml(String name) {
        try (InputStream in = AppConfig.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                return null;
            }
            Object o = new Yaml().load(in);
            return o instanceof Map ? (Map<String, Object>) o : null;
        } catch (Exception e) {
            throw new IllegalStateException("读取配置失败: " + name, e);
        }
    }

    @SuppressWarnings("unchecked")
    private static void deepMerge(Map<String, Object> base, Map<String, Object> over) {
        if (over == null) {
            return;
        }
        for (Map.Entry<String, Object> e : over.entrySet()) {
            Object cur = base.get(e.getKey());
            if (cur instanceof Map && e.getValue() instanceof Map) {
                deepMerge((Map<String, Object>) cur, (Map<String, Object>) e.getValue());
            } else {
                base.put(e.getKey(), e.getValue());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void flatten(String prefix, Map<String, Object> src, Map<String, String> out) {
        for (Map.Entry<String, Object> e : src.entrySet()) {
            String key = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            Object v = e.getValue();
            if (v instanceof Map) {
                flatten(key, (Map<String, Object>) v, out);
            } else if (v != null) {
                out.put(key, v.toString());
            }
        }
    }

    private static Object lookup(Map<String, Object> map, String dotted) {
        Object cur = map;
        for (String part : dotted.split("\\.")) {
            if (!(cur instanceof Map)) {
                return null;
            }
            cur = ((Map<?, ?>) cur).get(part);
        }
        return cur;
    }
}
