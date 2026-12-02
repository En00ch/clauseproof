package com.enoch.docproof.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 校验"模型给出的理由"里引用的数字，是否真的在给它的原文里出现过。
 * <p><b>为什么需要</b>：实测出现过程序在理由里写"违约金按 0.05% 计算"，
 * 而全文检索不到 0.05%——数字是编的。理由字段是自由文本，
 * 前面所有校验（引文逐字比对、偏移自检）都管不到它，
 * 但报告会把它展示给用户，于是"结论可核对"这条底线在这里破了个洞。
 * <p><b>只查带单位的量词</b>（%、年、日、天、元、万元、亿元、小时、个工作日），
 * 不查裸数字：模型常写"第 3 条""2.1.6 条"，那是条款编号，
 * 用裸数字匹配会产生大量误报。
 */
public final class ClaimCheck {

    private ClaimCheck() {
    }

    /** 量词：数字后面跟这些才算"事实性数字"，才需要能被原文佐证 */
    private static final Pattern QUANTITY = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(%|年|个月|个工作日|个?小时|日|天|元|万元|亿元)");

    /**
     * 返回理由里<b>在原文中找不到</b>的数字（含量词），空列表表示全部可核对。
     *
     * @param claim    模型给的理由 / 风险说明
     * @param evidence 给模型看的原文（多句拼起来的）
     */
    public static List<String> unverified(String claim, String evidence) {
        List<String> bad = new ArrayList<>();
        if (claim == null || claim.isBlank()) {
            return bad;
        }
        String ev = stripBlanks(evidence);
        Matcher m = QUANTITY.matcher(claim);
        while (m.find()) {
            String num = m.group(1);
            String unit = m.group(2);
            // 原文与理由都要抹空白后比："3 年" 与 "3年" 视为同一个
            if (!ev.contains(num + unit) && !ev.contains(num + unit.replace("个", ""))) {
                bad.add(num + unit);
            }
        }
        return bad;
    }

    private static String stripBlanks(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r' && c != '\u00A0' && c != '\u3000') {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
