package com.enoch.docproof.trace;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 调用轨迹：把每次模型调用归到"哪一步"，算清钱花在哪。
 *
 * <p><b>为什么需要</b>：报告里只说"调用 21 次"没有意义——用户想知道
 * 是判定花的、还是调查循环花的；砍掉哪一块能省钱。
 * 没有归因，调优只能靠猜。
 *
 * <p><b>为什么用静态 + ThreadLocal</b>：{@code LlmClient.chat} 是全项目唯一的调用出口，
 * 但它不该知道"这次调用属于哪个业务步骤"。用 {@link #stage(String)} 由调用方打标，
 * 客户端只负责记账——职责不混，也不用把 tracer 一路传下去。
 *
 * <p><b>线程安全</b>：当前是单线程批处理；ThreadLocal 保证换到并发也不串。
 */
public final class Trace {

    /** 一个阶段的累计开销 */
    public static final class Span {
        private final String name;
        private int calls;
        private long tokens;
        private long ms;

        Span(String name) {
            this.name = name;
        }

        public String name() {
            return name;
        }

        public int calls() {
            return calls;
        }

        public long tokens() {
            return tokens;
        }

        public long ms() {
            return ms;
        }

        void add(long t, long m) {
            calls++;
            tokens += t;
            ms += m;
        }
    }

    private static final ThreadLocal<String> CURRENT = ThreadLocal.withInitial(() -> "other");
    private static final ThreadLocal<Map<String, Span>> SPANS =
            ThreadLocal.withInitial(LinkedHashMap::new);

    private Trace() {
    }

    /** 标记接下来的调用属于哪个步骤 */
    public static void stage(String name) {
        CURRENT.set(name == null || name.isBlank() ? "other" : name);
    }

    /** 由 LlmClient 在每次调用后登记 */
    public static void record(long tokens, long ms) {
        SPANS.get().computeIfAbsent(CURRENT.get(), Span::new).add(tokens, ms);
    }

    public static List<Span> spans() {
        return new ArrayList<>(SPANS.get().values());
    }

    public static long totalCalls() {
        return spans().stream().mapToLong(Span::calls).sum();
    }

    public static long totalTokens() {
        return spans().stream().mapToLong(Span::tokens).sum();
    }

    public static long totalMs() {
        return spans().stream().mapToLong(Span::ms).sum();
    }

    public static void reset() {
        SPANS.get().clear();
        CURRENT.set("other");
    }
}
