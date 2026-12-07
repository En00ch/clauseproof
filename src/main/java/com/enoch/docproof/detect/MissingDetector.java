package com.enoch.docproof.detect;

import com.enoch.docproof.schema.DocSchema;
import com.enoch.docproof.parse.TextSearch;

import java.util.ArrayList;
import java.util.List;

/**
 * 缺失检测：清单项逐条查，<b>0 命中 = 缺失</b>，0 次模型调用。
 * <p>
 * 判定规则（§15.3.2）：
 * <ul>
 *   <li>清单项<b>有对应字段</b> → 应该看字段 status（NOT_FOUND 即缺失）</li>
 *   <li>清单项<b>无字段</b> → 靠关键词检索</li>
 * </ul>
 * <b>W1 注意</b>：抽取还没写，所有项暂时都走关键词检索。
 * W2 接入字段后，{@code hasField()} 的分支才生效——所以这里先留好结构。
 */
public final class MissingDetector {

    private MissingDetector() {
    }

    /** 一条"缺失"结论 */
    public record Finding(String item, String label, List<String> keywords, int hitCount, String how) {
    }

    public static List<Finding> detect(DocSchema schema, String normText) {
        List<Finding> out = new ArrayList<>();
        for (DocSchema.ChecklistItem it : schema.missingCheck()) {
            // TODO W2: it.hasField() 时改成查字段 status
            int hits = TextSearch.countAny(normText, it.keywords());
            if (hits == 0) {
                out.add(new Finding(it.item(), it.label(), it.keywords(), 0, "KEYWORD"));
            }
        }
        return out;
    }
}
