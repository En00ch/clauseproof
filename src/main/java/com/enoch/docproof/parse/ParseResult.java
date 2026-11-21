package com.enoch.docproof.parse;

import java.util.List;

/**
 * L1 的产物：一份文档解析出的所有页 + 解析期的告警。
 */
public record ParseResult(
        List<PageText> pages,
        List<Warning> warnings,
        int headerLinesRemoved,
        int rawEmptyPages,
        long elapsedMs) {

    /**
     * 解析期的非致命告警。<b>必须结构化</b>（code + page），否则没法统计。
     */
    public record Warning(int page, String code, String message) {

        public static final String NO_TEXT_LAYER = "NO_TEXT_LAYER";
        public static final String EXTRACT_FAILED = "EXTRACT_FAILED";
        public static final String ENCRYPTED = "ENCRYPTED";
        public static final String TABLE_SPLIT = "TABLE_SPLIT";
        public static final String HEADER_REMOVED = "HEADER_REMOVED";
        /** 剔除页眉后变空：原本只有页码，不是抽取失败 */
        public static final String BLANK_AFTER_HEADER = "BLANK_AFTER_HEADER";
        /** 疑似页眉（40%–80% 页面重复）：不自动删，留痕给人看 */
        public static final String SUSPECT_HEADER = "SUSPECT_HEADER";
    }

    public int pageCount() {
        return pages.size();
    }

    public int charCount() {
        return pages.stream().mapToInt(p -> p.text().length()).sum();
    }

    /**
     * 抽取阶段就没抽到字的页数（真·空白页 / 扫描页）。
     * <p><b>不含</b>"原本只有页码、剔除页眉后变空"的页——
     * 那种是正常现象，单独用 {@link Warning#BLANK_AFTER_HEADER} 记。
     */
    public int emptyPages() {
        return rawEmptyPages;
    }

    public double avgCharsPerPage() {
        return pages.isEmpty() ? 0 : (double) charCount() / pages.size();
    }

    /** OK / PARTIAL（有页没抽出东西）/ UNSUPPORTED（加密等） */
    public String status() {
        if (pages.isEmpty()) {
            return "UNSUPPORTED";
        }
        boolean anyBad = warnings.stream().anyMatch(w ->
                ParseResult.Warning.NO_TEXT_LAYER.equals(w.code())
                        || ParseResult.Warning.EXTRACT_FAILED.equals(w.code()));
        return anyBad ? "PARTIAL" : "OK";
    }
}
