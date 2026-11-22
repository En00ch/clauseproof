package com.enoch.docproof.classify;

import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.text.TextSearch;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 判文档类型：<b>整篇打分一次，0 次模型调用</b>。
 * <p>
 * 公式：{@code confidence = Σ(命中词权重) / fullScore}，每个词只计一次。
 * <p>
 * 为什么每词只计一次：{@code fullScore} 是权重之和，如果按频次累加，
 * score 可能超过满分，confidence 会 &gt; 1。证据里仍然记频次，只是不打分。
 */
public final class DocTypeClassifier {

    /** 低于这个值就"没把握"，需要走模型兜底（W2 再做） */
    public static final double MIN_CONFIDENCE = 0.6;

    private DocTypeClassifier() {
    }

    public record Classification(String docType,
                                 double confidence,
                                 boolean confident,
                                 Map<String, Integer> evidence) {
    }

    public static Classification classify(List<DocSchema> schemas, String text) {
        Classification best = null;
        for (DocSchema s : schemas) {
            if (!passesGate(s, text)) {
                continue;   // 互斥特征不满足，直接淘汰
            }
            int score = 0;
            Map<String, Integer> evidence = new LinkedHashMap<>();
            for (DocSchema.DetectGroup g : s.detectGroups()) {
                // 组内任意一个词命中，该组权重只计一次
                String hitWord = null;
                int hits = 0;
                for (String w : g.words()) {
                    int c = TextSearch.count(text, w);
                    if (c > 0) {
                        hits += c;
                        if (hitWord == null) {
                            hitWord = w;
                        }
                    }
                }
                if (hitWord != null) {
                    score += g.weight();
                    evidence.put(hitWord, hits);
                }
            }
            int full = s.fullScore();
            double conf = full == 0 ? 0 : (double) score / full;
            if (best == null || conf > best.confidence()) {
                best = new Classification(s.docType(), conf, conf >= MIN_CONFIDENCE, evidence);
            }
        }
        return best != null ? best
                : new Classification("UNKNOWN", 0, false, Map.of());
    }

    /**
     * 互斥特征闸门。
     * <p>公告必有「证券代码 / 股份代号」，合同正文没有——这条比词频权重可靠得多。
     * <ul>
     *   <li>{@code mustHave}：<b>至少命中一个</b>（A 股叫证券代码，港股叫股份代号）</li>
     *   <li>{@code mustNotHave}：<b>命中任意一个即淘汰</b></li>
     * </ul>
     * <p>实测：不加闸门时，"关于签署合同的公告"会因正文引用合同条款而误判成 CONTRACT（9/56 错）。
     */
    private static boolean passesGate(DocSchema s, String text) {
        if (!s.mustHave().isEmpty()) {
            boolean any = s.mustHave().stream().anyMatch(w -> TextSearch.count(text, w) > 0);
            if (!any) {
                return false;
            }
        }
        for (String w : s.mustNotHave()) {
            if (TextSearch.count(text, w) > 0) {
                return false;
            }
        }
        return true;
    }
}
