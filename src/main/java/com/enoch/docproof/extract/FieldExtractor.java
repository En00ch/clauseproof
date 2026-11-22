package com.enoch.docproof.extract;

import com.enoch.docproof.parse.Segment;
import com.enoch.docproof.schema.DocSchema;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抽取（档 1：正则）。<b>0 次模型调用。</b>
 * <p>
 * 关键机制：正则在**归一化文本**上跑（所以能吃全角和行内换行），
 * 但 {@code quote} 取的是**原文切片**——因为引用必须是原文，不能因为我们内部做了归一化就变形。
 * <p>
 * 坐标不用 indexOf 反查：正则在 normText 上的 {@code m.start()/m.end()} 直接就是位置，
 * 用删除表换算成原文下标即可。
 */
public final class FieldExtractor {

    /** 一个抽出来的值 */
    public record Value(String value, String quote, int page, int startIncl, int endIncl) {
    }

    /** 一个字段的抽取结果（可能多值，比如付款比例有 3 个） */
    public record Extracted(String field, String method, List<Value> values) {
        public boolean isEmpty() {
            return values.isEmpty();
        }

        public Value first() {
            return values.isEmpty() ? null : values.get(0);
        }
    }

    private FieldExtractor() {
    }

    /** 没有 pattern 的字段返回 null —— W1 不调模型，所以这类字段暂时抽不了 */
    public static Extracted extract(DocSchema.FieldDef def, List<Segment> segments) {
        if (!def.ruleBased()) {
            return null;
        }
        Pattern p = Pattern.compile(def.pattern());
        List<Value> values = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (Segment seg : segments) {
            Matcher m = p.matcher(seg.normalized());
            while (m.find()) {
                int ns = seg.normStart() + m.start();
                int ne = seg.normStart() + m.end();
                int ts = seg.pageText().startIncl(ns);
                int te = seg.pageText().endIncl(ne);

                // quote 必须取原文切片，不能用 m.group()
                String quote = seg.pageText().text().substring(ts, te + 1);
                String key = seg.page() + ":" + ts + ":" + te;
                if (!seen.add(key)) {
                    continue;
                }
                String raw = m.groupCount() >= 1 && m.group(1) != null ? m.group(1) : m.group();
                values.add(new Value(normalize(def.type(), raw), quote, seg.page(), ts, te));
            }
        }
        return new Extracted(def.name(), "RULE", values);
    }

    /**
     * 按字段类型把原始串归一化。
     * <p>decimal：去掉千分位，《1,000,000.00》→《1000000.00》
     * <p>percent：《35%》→《0.35》
     */
    static String normalize(String type, String raw) {
        String t = type == null ? "" : type.toLowerCase();
        String s = raw.trim();
        try {
            if (t.contains("percent")) {
                BigDecimal v = new BigDecimal(s.replace("%", "").trim());
                return v.divide(new BigDecimal("100"), 6, RoundingMode.HALF_UP)
                        .stripTrailingZeros().toPlainString();
            }
            if (t.contains("decimal")) {
                return new BigDecimal(s.replace(",", "").trim())
                        .stripTrailingZeros().toPlainString();
            }
        } catch (NumberFormatException ignored) {
            // 解析不了就原样返回，交给下游判
        }
        return s;
    }
}
