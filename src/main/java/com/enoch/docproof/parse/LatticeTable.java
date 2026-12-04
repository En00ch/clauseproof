package com.enoch.docproof.parse;

import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.cos.COSName;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 靠<b>表格线</b>还原表格结构（lattice）。
 * <p><b>为什么自己做</b>：tabula-java 的算法可用，但它把 PDFBox 2.x 的 978 个类一起打了包，
 * 与项目的 PDFBox 3.0.3 冲突，不能在同一个 classpath 上跑。
 * <p>做法分三步：
 * <ol>
 *   <li>收集本页的水平线/垂直线（{@link PDFGraphicsStreamEngine} 给出路径段）</li>
 *   <li>按坐标聚类得到行边界与列边界，交点围成单元格</li>
 *   <li>字符按坐标落进单元格——这样"第 1 期 / 预付 30%"这种跨行文字不会被别的列打断</li>
 * </ol>
 * <p><b>坐标约定</b>：PDF 的绘图坐标是"左下原点、y 向上"，
 * 而 PDFBox 取文本用的 {@code getYDirAdj()} 是"左上原点、y 向下"。
 * 本类对外统一用<b>绘图坐标</b>，转换只发生在 {@link #toYUp} 一处。
 */
public final class LatticeTable {

    /** 一个单元格（绘图坐标，y 向上） */
    public record Cell(int row, int col, double x1, double y1, double x2, double y2) {
        public boolean contains(double x, double yUp) {
            return x >= x1 - TOL && x <= x2 + TOL && yUp >= y1 - TOL && yUp <= y2 + TOL;
        }
    }

    /** 一页的网格：行边界、列边界、单元格 */
    public record Grid(List<Double> rowYs, List<Double> colXs, List<Cell> cells,
                       double top, double bottom) {
        public boolean empty() {
            return cells.isEmpty();
        }
    }

    private static final double TOL = 2.0;
    /** 一眼看成"整页边框"的线要排除：跨度超过页宽/页高 90% */
    private static final double BORDER_RATIO = 0.9;

    private LatticeTable() {
    }

    /** 检测某页的表格网格；没有表格返回空网格 */
    public static Grid detect(PDDocument doc, int page1Based) throws IOException {
        PDPage page = doc.getPage(page1Based - 1);
        double pageH = page.getMediaBox().getHeight();
        double pageW = page.getMediaBox().getWidth();

        Segments seg = new Segments();
        seg.processPage(page);

        List<double[]> hs = new ArrayList<>();   // {y, x1, x2}
        List<double[]> vs = new ArrayList<>();   // {x, y1, y2}
        for (double[] s : seg.list) {
            double dx = Math.abs(s[0] - s[2]);
            double dy = Math.abs(s[1] - s[3]);
            if (dy < 0.5 && dx > 4) {
                if (dx < pageW * BORDER_RATIO) {
                    hs.add(new double[]{s[1], Math.min(s[0], s[2]), Math.max(s[0], s[2])});
                }
            } else if (dx < 0.5 && dy > 4) {
                if (dy < pageH * BORDER_RATIO) {
                    vs.add(new double[]{s[0], Math.min(s[1], s[3]), Math.max(s[1], s[3])});
                }
            }
        }
        if (hs.size() < 2 || vs.size() < 2) {
            return new Grid(List.of(), List.of(), List.of(), 0, 0);
        }

        List<Double> rowYs = cluster(hs.stream().map(a -> a[0]).toList());
        List<Double> colXs = cluster(vs.stream().map(a -> a[0]).toList());
        if (rowYs.size() < 2 || colXs.size() < 2) {
            return new Grid(List.of(), List.of(), List.of(), 0, 0);
        }

        // 真正的 lattice 判定：一个格子成立，要求四条边都真的有线。
        // 早期版本用"所有行边界 × 所有列边界"的笛卡尔积造格，
        // 一条孤立的横线加一条孤立竖线就能凭空造出格子，
        // 把正文文字吸进去渲染成乱码（实测 table-02 第 5 页）。
        List<Cell> cells = new ArrayList<>();
        for (int r = 0; r + 1 < rowYs.size(); r++) {
            for (int c = 0; c + 1 < colXs.size(); c++) {
                double x1 = colXs.get(c);
                double x2 = colXs.get(c + 1);
                double y1 = rowYs.get(r);
                double y2 = rowYs.get(r + 1);
                if (hasH(hs, y1, x1, x2) && hasH(hs, y2, x1, x2)
                        && hasV(vs, x1, y1, y2) && hasV(vs, x2, y1, y2)) {
                    cells.add(new Cell(cells.size() / 1000, c, x1, y1, x2, y2));
                }
            }
        }
        if (cells.isEmpty()) {
            return new Grid(List.of(), List.of(), List.of(), 0, 0);
        }
        // 重新编号行/列，保证 row/col 索引与 cells 一致
        List<Cell> renumbered = new ArrayList<>();
        for (int i = 0; i < cells.size(); i++) {
            Cell old = cells.get(i);
            renumbered.add(new Cell(i / Math.max(1, colXs.size() - 1), old.col(), old.x1(), old.y1(), old.x2(), old.y2()));
        }
        cells = renumbered;
        return new Grid(rowYs, colXs, cells, rowYs.get(0), rowYs.get(rowYs.size() - 1));
    }

    /** 某条水平边界上，是否有一条线覆盖 [x1,x2] */
    private static boolean hasH(List<double[]> hs, double y, double x1, double x2) {
        for (double[] h : hs) {
            if (Math.abs(h[0] - y) <= TOL && h[1] <= x1 + TOL && h[2] >= x2 - TOL) {
                return true;
            }
        }
        return false;
    }

    /** 某条垂直边界上，是否有一条线覆盖 [y1,y2] */
    private static boolean hasV(List<double[]> vs, double x, double y1, double y2) {
        for (double[] v : vs) {
            if (Math.abs(v[0] - x) <= TOL && v[1] <= y1 + TOL && v[2] >= y2 - TOL) {
                return true;
            }
        }
        return false;
    }

    /** 一维聚类：差在 TOL 内的算同一条边界 */
    private static List<Double> cluster(List<Double> raw) {
        List<Double> sorted = new ArrayList<>(raw);
        sorted.sort(Double::compareTo);
        List<Double> out = new ArrayList<>();
        for (double v : sorted) {
            if (out.isEmpty() || Math.abs(v - out.get(out.size() - 1)) > TOL) {
                out.add(v);
            }
        }
        return out;
    }

    /** 文本坐标（y 向下）→ 绘图坐标（y 向上） */
    public static double toYUp(double yDirAdj, double pageH) {
        return pageH - yDirAdj;
    }

    /** 收集路径段：只关心直线与矩形，曲线忽略 */
    private static final class Segments extends PDFGraphicsStreamEngine {

        final List<double[]> list = new ArrayList<>();
        private double mx;
        private double my;

        Segments() throws IOException {
            super((PDPage) null);
        }

        Segments(PDPage page) throws IOException {
            super(page);
        }

        @Override
        public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {
            line(p0, p1);
            line(p1, p2);
            line(p2, p3);
            line(p3, p0);
        }

        private void line(Point2D a, Point2D b) {
            list.add(new double[]{a.getX(), a.getY(), b.getX(), b.getY()});
        }

        @Override
        public void drawImage(PDImage image) {
        }

        @Override
        public void clip(int windingRule) {
        }

        @Override
        public void moveTo(float x, float y) {
            mx = x;
            my = y;
        }

        @Override
        public void lineTo(float x, float y) {
            list.add(new double[]{mx, my, x, y});
            mx = x;
            my = y;
        }

        @Override
        public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {
        }

        @Override
        public Point2D getCurrentPoint() {
            return new Point2D.Double(mx, my);
        }

        @Override
        public void closePath() {
        }

        @Override
        public void endPath() {
        }

        @Override
        public void strokePath() {
        }

        @Override
        public void fillPath(int windingRule) {
        }

        @Override
        public void fillAndStrokePath(int windingRule) {
        }

        @Override
        public void shadingFill(COSName shadingName) {
        }


    }

    /** 只为收集字符坐标的 stripper */
    public static List<TextPosition> positions(PDDocument doc, int page1Based) throws IOException {
        Collector c = new Collector();
        c.setSortByPosition(true);
        c.setStartPage(page1Based);
        c.setEndPage(page1Based);
        c.getText(doc);
        return c.all;
    }

    private static final class Collector extends PDFTextStripper {

        private final List<TextPosition> all = new ArrayList<>();

        Collector() throws IOException {
            super();
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
            all.addAll(textPositions);
        }
    }

    /** 按单元格聚字，返回 row → 每列文字 */
    public static List<List<String>> cellTexts(Grid grid, List<TextPosition> positions, double pageH) {
        if (grid.empty()) {
            return List.of();
        }
        int rows = grid.rowYs().size() - 1;
        int cols = grid.colXs().size() - 1;
        List<List<List<TextPosition>>> buckets = new ArrayList<>();
        for (int r = 0; r < rows; r++) {
            List<List<TextPosition>> line = new ArrayList<>();
            for (int c = 0; c < cols; c++) {
                line.add(new ArrayList<>());
            }
            buckets.add(line);
        }

        for (TextPosition tp : positions) {
            String u = tp.getUnicode();
            if (u == null || u.isBlank()) {
                continue;
            }
            double x = tp.getXDirAdj();
            double yUp = toYUp(tp.getYDirAdj(), pageH);
            for (Cell cell : grid.cells()) {
                if (cell.contains(x, yUp)) {
                    buckets.get(cell.row()).get(cell.col()).add(tp);
                    break;
                }
            }
        }

        // 绘图坐标 y 向上，而阅读顺序是从上到下 → 反转行序
        List<List<String>> out = new ArrayList<>();
        for (int r = rows - 1; r >= 0; r--) {
            List<String> row = new ArrayList<>();
            for (int c = 0; c < cols; c++) {
                List<TextPosition> cell = buckets.get(r).get(c);
                cell.sort(Comparator.comparingDouble(TextPosition::getYDirAdj)
                        .thenComparingDouble(TextPosition::getXDirAdj));
                row.add(join(cell));
            }
            out.add(row);
        }
        return out;
    }

    private static boolean isLatin(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    /** 单元格内拼字：同一视觉行内直接接，西文换行处补空格 */
    private static String join(List<TextPosition> cell) {
        StringBuilder sb = new StringBuilder();
        double lastY = Double.NaN;
        for (TextPosition tp : cell) {
            String u = tp.getUnicode();
            if (u == null || u.isEmpty()) {
                continue;
            }
            // 换行处：中文之间不补空格（中文不需要词间空格，补了反而把词切断），
            // 只在西文字母/数字之间补，避免把英文单词粘成一串。
            if (!Double.isNaN(lastY) && Math.abs(tp.getYDirAdj() - lastY) > 2.0
                    && sb.length() > 0 && isLatin(sb.charAt(sb.length() - 1)) && isLatin(u.charAt(0))) {
                sb.append(' ');
            }
            sb.append(u);
            lastY = tp.getYDirAdj();
        }
        return sb.toString().strip();
    }
}
