package com.enoch.docproof.llm;

/**
 * 极简 JSON 工具：只做两件事——转义字符串、从响应里抠字段。
 * <p>
 * 为什么不用 Jackson：Boot 4 带的是 Jackson 3（包名变了），引进来要处理版本和包名；
 * 而我们只需要 {@code "content"} 和 {@code "total_tokens"} 两个字段，手写更省事。
 * <p>
 * <b>限制</b>：它假设目标字段是字符串或整数，且 key 在整份响应里<b>第一次</b>出现。
 * 对 OpenAI 兼容的响应结构够用；换成别的协议要重新审。
 */
public final class Json {

    private Json() {
    }

    /** 转义成 JSON 字符串字面量（含引号） */
    public static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /** 取第一个 "key":"..." 的值，处理转义；找不到返回 null */
    public static String string(String json, String key) {
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) {
            return null;
        }
        int i = k + needle.length();
        while (i < json.length() && json.charAt(i) != ':') {
            i++;
        }
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= json.length() || json.charAt(i) != '"') {
            return null;
        }
        i++;
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '"') {
                return sb.toString();
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (i >= json.length()) {
                return null;
            }
            char e = json.charAt(i++);
            switch (e) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (i + 4 > json.length()) {
                        return null;
                    }
                    sb.append((char) Integer.parseInt(json.substring(i, i + 4), 16));
                    i += 4;
                }
                default -> sb.append(e);
            }
        }
        return null;
    }

    /** 取第一个 "key":true/false，找不到返回默认值 */
    public static boolean bool(String json, String key, boolean dft) {
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) {
            return dft;
        }
        int i = k + needle.length();
        while (i < json.length() && json.charAt(i) != ':') {
            i++;
        }
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (json.startsWith("true", i)) {
            return true;
        }
        if (json.startsWith("false", i)) {
            return false;
        }
        return dft;
    }

    /** 取第一个 "key":123 的整数，找不到返回默认值 */
    public static int integer(String json, String key, int dft) {
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) {
            return dft;
        }
        int i = k + needle.length();
        while (i < json.length() && json.charAt(i) != ':') {
            i++;
        }
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        int start = i;
        while (i < json.length() && (Character.isDigit(json.charAt(i)) || json.charAt(i) == '-')) {
            i++;
        }
        try {
            return Integer.parseInt(json.substring(start, i));
        } catch (Exception e) {
            return dft;
        }
    }
}
