package com.enoch.docproof.parse;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 按<b>坐标</b>重建一页的文本，替代 PDFBox 默认的分块输出。
 * <p><b>为什么需要</b>：{@code PDFTextStripper} 即使开了 {@code setSortByPosition}，
 * 也是按"文本块"分批输出。表格里一个单元格换行后，会和相邻列的内容交错：
 * <pre>
 * 1 30,000.00 2026-05-18 青神县阳光农业科技服务中 件起10日内
 * 心 ，预付合同 是
 * 总额的30.
 * 0%。
 * </pre>
 * <p>做法是把字符级坐标（{@link TextPosition}）重新组装：
 * <ol>
 *   <li>按 y 聚类 → 同一 y 的字符属于同一行（容差取字号的一半）</li>
 *   <li>行内按 x 排序</li>
 *   <li>x 间隙大于阈值 → 补分隔符，保住单元格边界</li>
 * </ol>
 * <p><b>偏移模型不变</b>：这里产出的就是"原文 text"，后续 NormalizedText 照常建立
 * norm 副本与删除表，页码内偏移仍然指向这段文本，引用校验照旧成立。
 */
public final class PositionTextBuilder {

    /** y 方向的行容差：同一条基线上下半个字号内算同一行 */
    private static final double LINE_TOLERANCE_RATIO = 0.5;

    /** x 方向的分隔阈值：间隙超过"0.6 个字符宽"就补一个空格 */
    private static final double GAP_RATIO = 0.6;

    private PositionTextBuilder() {
    }

    /**
     * 取一页的文本。
     *
     * @param doc  已打开的文档
     * @param page 1 基页码
     */
    public static String pageText(PDDocument doc, int page) throws IOException {
        Collector collector = new Collector();
        collector.setSortByPosition(true);
        collector.setStartPage(page);
        collector.setEndPage(page);
        collector.getText(doc);
        return collector.build();
    }

    /**
     * 表格感知的页面文本：表格区按"单元格 | 单元格"逐行输出，其余保持原样。
     * <p>为什么要把表格区单独处理：PDF 里单元格的多行文字会和相邻列交错，
     * 靠 y 分行切不开（实测 gov-07 第 3 页："预付合同 / 总金额的30. / 0%。" 被拆成三行，
     * 和"是""件起10日内"混在一起）。靠表格线切成格子之后，一格里的话才连得起来。
     */
    public static String pageTextLattice(PDDocument doc, int page) throws IOException {
        LatticeTable.Grid grid = LatticeTable.detect(doc, page);
        if (grid.empty()) {
            return pageText(doc, page);
        }
        double pageH = doc.getPage(page - 1).getMediaBox().getHeight();
        List<org.apache.pdfbox.text.TextPosition> all = LatticeTable.positions(doc, page);

        // 表格在"y 向下"坐标里的上下界
        double yUpMax = grid.rowYs().get(grid.rowYs().size() - 1);
        double yUpMin = grid.rowYs().get(0);
        double bandTop = LatticeTable.toYUp(yUpMax, pageH);
        double bandBottom = LatticeTable.toYUp(yUpMin, pageH);

        // 归格：只有落进单元格的字符才进表格文本；其余一律保留成普通文本。
        // 早期版本把"落在表格带内但没归格"的字符直接丢弃，
        // 实测 table-02 第 5 页正文被整页吞掉——一个字符都不许丢。
        java.util.Set<String> assignedKey = new java.util.HashSet<>();
        for (var tp : all) {
            double yUp = LatticeTable.toYUp(tp.getYDirAdj(), pageH);
            for (var cell : grid.cells()) {
                if (cell.contains(tp.getXDirAdj(), yUp)) {
                    assignedKey.add(tp.getUnicode() + "@" + tp.getXDirAdj() + "," + tp.getYDirAdj());
                    break;
                }
            }
        }

        StringBuilder table = new StringBuilder();
        for (List<String> row : LatticeTable.cellTexts(grid, all, pageH)) {
            List<String> nonEmpty = new ArrayList<>();
            for (String c : row) {
                if (c != null && !c.isBlank()) {
                    nonEmpty.add(c.strip());
                }
            }
            if (!nonEmpty.isEmpty()) {
                table.append(String.join(" | ", nonEmpty)).append('\n');
            }
        }

        java.util.List<org.apache.pdfbox.text.TextPosition> rest = new ArrayList<>();
        for (var tp : all) {
            String key = tp.getUnicode() + "@" + tp.getXDirAdj() + "," + tp.getYDirAdj();
            if (!assignedKey.contains(key)) {
                rest.add(tp);
            }
        }
        String above = joinLines(rest.stream().filter(tp -> tp.getYDirAdj() < bandTop - 2).toList());
        String middle = joinLines(rest.stream().filter(tp -> tp.getYDirAdj() >= bandTop - 2
                && tp.getYDirAdj() <= bandBottom + 2).toList());
        String below = joinLines(rest.stream().filter(tp -> tp.getYDirAdj() > bandBottom + 2).toList());
        return above + table + middle + below;
    }

    /** 把一批字符按行组装成文本（与 Collector.build 同口径，但作用于子集） */
    private static String joinLines(List<org.apache.pdfbox.text.TextPosition> subset) throws IOException {
        if (subset.isEmpty()) {
            return "";
        }
        Collector c = new Collector();
        c.all.addAll(subset);
        return c.build();
    }

    /** 只为收集 TextPosition 而存在的 stripper */
    private static final class Collector extends PDFTextStripper {

        private final List<TextPosition> all = new ArrayList<>();

        Collector() throws IOException {
            super();
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
            all.addAll(textPositions);
        }

        @Override
        protected void endPage(org.apache.pdfbox.pdmodel.PDPage page) throws IOException {
            // 一页只取一次，不需要额外动作
        }

        String build() {
            if (all.isEmpty()) {
                return "";
            }
            List<TextPosition> sorted = new ArrayList<>(all);
            sorted.sort(Comparator.comparingDouble(TextPosition::getYDirAdj)
                    .thenComparingDouble(TextPosition::getXDirAdj));

            List<List<TextPosition>> lines = new ArrayList<>();
            List<TextPosition> cur = new ArrayList<>();
            double lineY = Double.NaN;
            double tolerance = 0;

            for (TextPosition tp : sorted) {
                if (cur.isEmpty()) {
                    cur.add(tp);
                    lineY = tp.getYDirAdj();
                    tolerance = Math.max(1.5, tp.getFontSizeInPt() * LINE_TOLERANCE_RATIO);
                    continue;
                }
                if (Math.abs(tp.getYDirAdj() - lineY) <= tolerance) {
                    cur.add(tp);
                } else {
                    lines.add(cur);
                    cur = new ArrayList<>();
                    cur.add(tp);
                    lineY = tp.getYDirAdj();
                    tolerance = Math.max(1.5, tp.getFontSizeInPt() * LINE_TOLERANCE_RATIO);
                }
            }
            if (!cur.isEmpty()) {
                lines.add(cur);
            }

            StringBuilder sb = new StringBuilder(all.size() * 2);
            for (List<TextPosition> line : lines) {
                line.sort(Comparator.comparingDouble(TextPosition::getXDirAdj));
                String text = joinLine(line);
                if (!text.isBlank()) {
                    sb.append(text).append('\n');
                }
            }
            return sb.toString();
        }

        /** 行内拼接：字符紧邻就直接接，间隙大就补空格（保住列边界） */
        private static String joinLine(List<TextPosition> line) {
            StringBuilder sb = new StringBuilder(line.size() * 2);
            TextPosition prev = null;
            for (TextPosition tp : line) {
                String u = tp.getUnicode();
                if (u == null || u.isEmpty()) {
                    continue;
                }
                if (prev != null) {
                    double gap = tp.getXDirAdj() - (prev.getXDirAdj() + prev.getWidthDirAdj());
                    double unit = Math.max(1.0, prev.getWidthDirAdj());
                    if (gap > unit * GAP_RATIO) {
                        sb.append(' ');
                    }
                }
                sb.append(u);
                prev = tp;
            }
            return sb.toString();
        }
    }
}
