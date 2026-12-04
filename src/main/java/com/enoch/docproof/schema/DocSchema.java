package com.enoch.docproof.schema;

import java.util.List;

/**
 * 一个文档类型的整套配置（一个 yaml 文件）。
 * <p>三段：{@code detect}（判类型）、{@code fields}（抽值）、{@code missingCheck}（查有没有）。
 */
public record DocSchema(
        String docType,
        int version,
        List<DetectGroup> detectGroups,
        List<String> mustHave,
        List<String> mustNotHave,
        List<FieldDef> fields,
        List<ChecklistItem> missingCheck) {

    /**
     * 判类型的特征词组。
     * <p>一个组里任意一个词命中，权重只计一次——这样加同义词不会拉低分母。
     */
    public record DetectGroup(int weight, List<String> words) {
    }

    /** 要抽值的字段 */
    public record FieldDef(String name, String semantics, String type,
                           String pattern, List<String> keywords, String expand) {
        /** 有正则可以走规则，没有只能走模型 */
        public boolean ruleBased() {
            return pattern != null && !pattern.isBlank();
        }

        /** expand: list → 定位时扩展到整个编号列表块（付款条款这种多行列表要用） */
        public boolean expandList() {
            return "list".equalsIgnoreCase(expand);
        }
    }

    /** 只要确认"有没有"的清单项 */
    /**
     * 清单项。
     *
     * @param tier 分层，决定"查不到时怎么报"：
     *             {@code core} 写"缺失"，{@code observe} 只进"可补充项"。
     *             缺省视为 core（老配置不写 tier 也能跑）。
     */
    public record ChecklistItem(String item, String label, String field,
                                List<String> keywords, String tier) {

        /** 有对应字段 → 缺失判定看字段状态；否则靠关键词 */
        public boolean hasField() {
            return field != null && !field.isBlank();
        }

        /** 必查项：查不到要在报告里写"缺失" */
        public boolean core() {
            return tier == null || tier.isBlank() || "core".equalsIgnoreCase(tier);
        }
    }

    /** 判类型的满分 = 各组权重之和 */
    public int fullScore() {
        return detectGroups.stream().mapToInt(DetectGroup::weight).sum();
    }
}
