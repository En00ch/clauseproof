package com.enoch.docproof.detect;

import com.enoch.docproof.extract.FieldExtractor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 越界检测：拿字段值跟阈值比。<b>0 次模型调用。</b>
 * <p>
 * 规则硬编码在 Java 里（不是 DSL）——只有 2–4 条，做成配置反而更绕。
 * <p>
 * 每条规则都必须带 {@code basis}，它会原样出现在报告里：
 * 面试官问"你凭什么说 35% 就超标"，答案在规则里，不在模型嘴里。
 */
public final class ThresholdDetector {

    public record Rule(String id, String field, String op, BigDecimal limit, String basis) {
    }

    public record Violation(String ruleId, String field, BigDecimal actual,
                            BigDecimal limit, String basis, int page, int startIncl, int endIncl) {
    }

    /** 容忍误差：付款比例合计可能因为四舍五入差一点 */
    private static final BigDecimal EPS = new BigDecimal("0.001");

    public static final List<Rule> RULES = List.of(
            new Rule("r1", "penalty", "<=", new BigDecimal("0.30"), "司法实践常见违约金上限"),
            new Rule("r2", "payment", "==", BigDecimal.ONE, "付款比例合计应为 100%")
    );

    private ThresholdDetector() {
    }

    public static List<Violation> detect(Map<String, FieldExtractor.Extracted> fields) {
        List<Violation> out = new ArrayList<>();
        for (Rule r : RULES) {
            FieldExtractor.Extracted ex = fields.get(r.field());
            if (ex == null || ex.isEmpty()) {
                continue;
            }
            // 求和类规则的前提：抽到 ≥2 个数才有"合计"可言。
            // 只抽到 1 个数（比如只抓到"每季度 25%"）就判"合计≠100%"，是冤枉。
            boolean isSum = "payment".equals(r.field());
            if (isSum && ex.values().size() < 2) {
                continue;
            }
            BigDecimal actual = isSum ? sum(ex) : parse(ex.first().value());
            if (actual == null) {
                continue;
            }
            if (violates(actual, r.op(), r.limit())) {
                FieldExtractor.Value v = ex.first();
                out.add(new Violation(r.id(), r.field(), actual, r.limit(), r.basis(),
                        v.page(), v.startIncl(), v.endIncl()));
            }
        }
        return out;
    }

    private static boolean violates(BigDecimal actual, String op, BigDecimal limit) {
        int c = actual.compareTo(limit);
        return switch (op) {
            case "<=" -> c > 0;
            case ">=" -> c < 0;
            case "==" -> actual.subtract(limit).abs().compareTo(EPS) > 0;
            default -> false;
        };
    }

    private static BigDecimal sum(FieldExtractor.Extracted ex) {
        BigDecimal s = BigDecimal.ZERO;
        for (FieldExtractor.Value v : ex.values()) {
            BigDecimal b = parse(v.value());
            if (b == null) {
                return null;
            }
            s = s.add(b);
        }
        return s;
    }

    private static BigDecimal parse(String s) {
        try {
            return new BigDecimal(s);
        } catch (Exception e) {
            return null;
        }
    }
}
