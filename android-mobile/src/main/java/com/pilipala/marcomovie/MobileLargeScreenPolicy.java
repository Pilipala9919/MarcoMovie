package com.pilipala.marcomovie;

/** Content density decisions are based on the measured pane, not the device label. */
final class MobileLargeScreenPolicy {
    static final int DETAIL_CONTENT_MAX_DP = 1120;
    static final int SEARCH_CONTENT_MAX_DP = 1240;

    private MobileLargeScreenPolicy() {}

    static boolean splitDetailContent(float innerWidthDp, float fontScale) {
        return innerWidthDp >= (fontScale >= 1.3f ? 960 : 800);
    }

    static int searchColumns(float paneDp, float fontScale) {
        if (fontScale >= 1.3f) paneDp *= 0.85f;
        if (paneDp >= 990) return 7;
        if (paneDp >= 840) return 6;
        if (paneDp >= 700) return 5;
        if (paneDp >= 560) return 4;
        if (paneDp >= 380) return 3;
        return paneDp >= 220 ? 2 : 1;
    }

    static int searchSidebarDp(float stageDp, boolean preferred) {
        if (!preferred || stageDp < 360) return 0;
        return stageDp >= 840 ? 156 : stageDp >= 600 ? 124 : 96;
    }

    static int homeExtraColumns(float paneDp) {
        return paneDp >= 1230 ? 3 : paneDp >= 1060 ? 2 : paneDp >= 890 ? 1 : 0;
    }

    static int playerDeckWidth(int viewportPx, int marginPx, int capPx) {
        return Math.min(Math.max(0, viewportPx - 2 * marginPx), capPx);
    }

    static int reflowResultRow(int firstVisibleItem, int columns, int rowCount) {
        if (rowCount <= 0) return 0;
        return Math.min(rowCount - 1, Math.max(0, firstVisibleItem) / Math.max(1, columns));
    }
}
