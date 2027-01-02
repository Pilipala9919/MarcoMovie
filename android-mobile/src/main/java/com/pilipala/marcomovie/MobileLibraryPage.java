package com.pilipala.marcomovie;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * Redesigned Mobile Library Page ({@code 片库}, Day/Night {@link MobileTheme} + {@link MobileIcons} +
 * {@link MobileMotion}): - Spring-sliding 4-way {@link MobileSectionGroup#segmentedControl}: {@code
 * 历史 · 收藏 · 追剧 · 离线} - Top-right 1-tap vector Cloud Sync status capsule (WebDAV & LAN sync) - Clean
 * borderless Inset Grouped {@code bgCard} lists with {@code 0.5dp} inset hairline dividers, {@link
 * MobileBottomSheet#showConfirm} destructive guards, and 1-tap empty-state CTAs.
 */
final class MobileLibraryPage {
    static final int HISTORY_LAYOUT_LIST = 0;
    static final int HISTORY_LAYOUT_GRID = 1;
    static final int HISTORY_LAYOUT_CARDS = 2;
    static final int HISTORY_LAYOUT_TIMELINE = 3;

    static final int FAVORITES_LAYOUT_LIST = 0;
    static final int FAVORITES_LAYOUT_STACK = 1;
    static final int FAVORITES_LAYOUT_GRID = 2;
    static final int FAVORITES_LAYOUT_ROWS = 3;

    private static final String[] HISTORY_LAYOUT_NAMES = {"详情列表", "海报墙", "剧照大卡", "时间轴"};

    private static int selectedWeekday = 0;
    private static final java.util.WeakHashMap<android.view.ViewGroup, Runnable>
            CONTENT_REFRESHERS = new java.util.WeakHashMap<>();

    /**
     * Incrementally refreshes ONLY the list body inside a warm Library tab container without
     * rebuilding the profile header, segmented bar, or outer scroll chrome.
     */
    static boolean refreshContentIfAttached(android.view.ViewGroup container) {
        if (container == null || !UiCompat.isAttached(container)) return false;
        if (MobileRootShell.librarySubTab == 3 && MobileDownloads.refreshIfAttached(container)) {
            return true;
        }
        Runnable refresher = CONTENT_REFRESHERS.get(container);
        if (refresher == null) return false;
        refresher.run();
        return true;
    }

    private MobileLibraryPage() {}

    static int clampHistoryLayout(int raw) {
        return raw >= HISTORY_LAYOUT_LIST && raw <= HISTORY_LAYOUT_TIMELINE
                ? raw
                : HISTORY_LAYOUT_LIST;
    }

    static String historyLayoutLabel(int mode) {
        return HISTORY_LAYOUT_NAMES[clampHistoryLayout(mode)];
    }

    static int clampFavoritesLayout(int raw) {
        return raw >= FAVORITES_LAYOUT_LIST && raw <= FAVORITES_LAYOUT_ROWS
                ? raw
                : FAVORITES_LAYOUT_LIST;
    }

    static void openHistoryAndFavoritesPage(MainActivity a, boolean scrollToFavorites) {
        MobileHistoryGalleryPage.open(a, scrollToFavorites);
    }

    /**
     * Pure-JVM stacked-postcard geometry helper: returns {@code [offsetYPx, scale, rotationDeg,
     * alpha]} for card {@code index} out of {@code count} given {@code activeIndex} and {@code
     * cardHeightPx}. Ensures every card stays cleanly legible and bounded inside the stack stage.
     */
    static float[] computeStackedPostcardPose(
            int index, int count, int activeIndex, float cardHeightPx) {
        if (count <= 0) return new float[] {0f, 1f, 0f, 1f};
        int safeCount = Math.max(1, count);
        int safeActive = Math.max(0, Math.min(safeCount - 1, activeIndex));
        float safeH = Math.max(80f, Float.isFinite(cardHeightPx) ? cardHeightPx : 200f);
        float pitch = Math.max(safeH * 0.24f, Math.min(safeH * 0.34f, 64f));

        if (index == safeActive) {
            float baseY = index * pitch;
            float liftY = index < safeCount - 1 ? -safeH * 0.06f : 0f;
            return new float[] {Math.max(0f, baseY + liftY), 1.0f, 0f, 1.0f};
        }
        if (index < safeActive) {
            int depthAbove = safeActive - index;
            float y = index * pitch;
            float scale = Math.max(0.91f, 1.0f - depthAbove * 0.018f);
            float rot =
                    ((index % 2 == 0) ? -1.4f : 1.4f) * Math.min(1.25f, 0.55f + depthAbove * 0.22f);
            float alpha = Math.max(0.76f, 1.0f - depthAbove * 0.05f);
            return new float[] {y, scale, rot, alpha};
        }
        int depthBelow = index - safeActive;
        // Part cards underneath the focused postcard downward so the focused card's full artwork is
        // revealed!
        float revealDrop = safeH * 0.62f;
        float y = safeActive * pitch + revealDrop + (depthBelow - 1) * (pitch * 0.92f);
        float scale = Math.max(0.92f, 0.985f - (depthBelow - 1) * 0.014f);
        float rot = ((index % 2 == 0) ? 1.2f : -1.2f) * Math.min(1.2f, 0.5f + depthBelow * 0.18f);
        float alpha = Math.max(0.80f, 0.96f - (depthBelow - 1) * 0.04f);
        return new float[] {y, scale, rot, alpha};
    }

    static int computeProgressPercent(long positionMs, long durationMs) {
        if (durationMs <= 0L || positionMs <= 0L) return 0;
        int pct = Math.round((positionMs * 100f) / durationMs);
        return Math.max(1, Math.min(100, pct));
    }

    static String classifyTimelineBucket(long updatedMs, long nowMs) {
        if (updatedMs <= 0L) return "更早";
        long diff = Math.max(0L, nowMs - updatedMs);
        Calendar nowCal = Calendar.getInstance();
        nowCal.setTimeInMillis(nowMs);
        nowCal.set(Calendar.HOUR_OF_DAY, 0);
        nowCal.set(Calendar.MINUTE, 0);
        nowCal.set(Calendar.SECOND, 0);
        nowCal.set(Calendar.MILLISECOND, 0);
        long startOfToday = nowCal.getTimeInMillis();
        long startOfYesterday = startOfToday - 86_400_000L;
        long startOfWeek = startOfToday - 6L * 86_400_000L;
        if (updatedMs >= startOfToday) return "今天";
        if (updatedMs >= startOfYesterday) return "昨天";
        if (updatedMs >= startOfWeek || diff < 7L * 86_400_000L) return "本周";
        return "更早";
    }

    static String formatRelativeWatchTime(long updatedMs, long nowMs) {
        if (updatedMs <= 0L) return "";
        long diffSec = Math.max(0L, (nowMs - updatedMs) / 1000L);
        if (diffSec < 90L) return "刚刚";
        long mins = diffSec / 60L;
        if (mins < 60L) return mins + " 分钟前";
        long hrs = mins / 60L;
        if (hrs < 24L) return hrs + " 小时前";
        long days = hrs / 24L;
        if (days == 1L) return "昨天";
        if (days < 7L) return days + " 天前";
        return (days / 7L) + " 周前";
    }

    static List<MobileEditorialChrome.TopActionSpec> buildLibraryTopActions(
            final MainActivity a, final MobileRootShell shell) {
        List<MobileEditorialChrome.TopActionSpec> specs = new ArrayList<>(1);
        specs.add(
                new MobileEditorialChrome.TopActionSpec(
                        "library-offline-downloads",
                        null,
                        "下载管理",
                        MobileIcons.IC_DOWNLOAD,
                        "",
                        false,
                        () -> MobileDownloads.showSheet(a)));
        return specs;
    }

    static void render(final MobileRootShell shell, final FrameLayout container) {
        final MainActivity a = shell.a;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final MobilePostureLayout.AdaptiveShellSpec adaptive = shell.currentAdaptiveSpec();
        if (selectedWeekday <= 0) selectedWeekday = TrackingRatingService.todayWeekday();

        int stageW = shell.getContentStageWidthPx();
        int padH = a.dp(adaptive.horizontalPaddingDp);
        if (adaptive.contentMaxWidthDp > 0) {
            int extraSide = Math.max(0, (stageW - a.dp(adaptive.contentMaxWidthDp)) / 2);
            padH = Math.max(padH, extraSide);
        }
        final int effectiveContentW = Math.max(a.dp(240), stageW - padH * 2);

        final boolean classicStyle = shell.isClassicChromeStyle();
        LinearLayout page = a.vertical();
        page.setClipChildren(false);
        page.setClipToPadding(false);
        page.setPadding(
                0,
                classicStyle
                        ? (shell.getTopDockClearancePx() + a.dp(10))
                        : (shell.getPersistentTopBarHeightPx() + a.dp(8)),
                0,
                0);
        container.addView(page, new FrameLayout.LayoutParams(-1, -1));

        final ScrollView sv = new ScrollView(a);
        sv.setVerticalScrollBarEnabled(false);
        sv.setFillViewport(true);
        sv.setClipChildren(false);
        sv.setClipToPadding(false);
        final LinearLayout scrollContent = a.vertical();
        scrollContent.setClipChildren(false);
        scrollContent.setClipToPadding(false);
        scrollContent.setPadding(
                padH,
                a.dp(4),
                padH,
                classicStyle
                        ? (shell.getBottomDockClearancePx() + a.dp(24))
                        : (a.navigationBarHeight() + a.dp(116)));
        sv.addView(scrollContent, new ScrollView.LayoutParams(-1, -2));

        MobileProfile.addHeader(a, scrollContent, adaptive.libraryWideHeader);

        final LinearLayout overviewHost = a.vertical();
        overviewHost.setClipChildren(false);
        overviewHost.setClipToPadding(false);
        scrollContent.addView(overviewHost, new LinearLayout.LayoutParams(-1, -2));

        final LinearLayout listBody = a.vertical();
        listBody.setTag("library-follow-calendar-body");
        final Runnable[] refreshAllRef = {null};
        refreshAllRef[0] =
                () -> {
                    overviewHost.removeAllViews();
                    renderOverviewHubCards(a, p, adaptive, overviewHost, refreshAllRef[0]);
                    listBody.removeAllViews();
                    renderFollowCalendar(a, listBody);
                };

        // Mount icon-only Cache Manager action in persistent Top Bar, OR classic inline row
        if (classicStyle) {
            LinearLayout topRow = a.row();
            topRow.setTag("library-classic-header");
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            topRow.setPadding(padH, 0, padH, 0);
            TextView title = a.text("我的", 22f, p.textPrimary);
            title.setTypeface(null, Typeface.BOLD);
            topRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

            FrameLayout downloadBtn = new FrameLayout(a);
            downloadBtn.setTag("library-offline-downloads");
            downloadBtn.setContentDescription("下载管理");
            downloadBtn.setBackground(
                    new MobileTheme.SculptedActionDrawable(
                            p.isDark, false, p.accent, MobileTheme.hairlinePx(a), a.dp(18f)));
            UiCompat.setElevation(downloadBtn, a.dp(p.isDark ? 1.5f : 3f));
            MobileIcons.IconView dlIcon =
                    MobileIcons.create(a, MobileIcons.IC_DOWNLOAD, 16.5f, p.textPrimary);
            dlIcon.setStrokeWidthUnits(1.9f);
            downloadBtn.addView(
                    dlIcon, new FrameLayout.LayoutParams(a.dp(16.5f), a.dp(16.5f), Gravity.CENTER));
            MobileMotion.bindTactilePress(downloadBtn, 0.92f);
            downloadBtn.setOnClickListener(v -> MobileDownloads.showSheet(a));
            topRow.addView(downloadBtn, new LinearLayout.LayoutParams(a.dp(36), a.dp(36)));

            page.addView(topRow, new LinearLayout.LayoutParams(-1, -2));
            a.gap(page, 10);
        } else {
            shell.setTopBarActions(buildLibraryTopActions(a, shell));
        }

        // Bottom section keeps ONLY 追剧日历
        LinearLayout calHeader = a.row();
        calHeader.setTag("library-follow-calendar-section");
        calHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView calTitle = a.text("追剧日历", 16.5f, p.textPrimary);
        calTitle.setTypeface(null, Typeface.BOLD);
        calHeader.addView(calTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout.LayoutParams calHdrLp = new LinearLayout.LayoutParams(-1, -2);
        calHdrLp.topMargin = a.dp(18);
        calHdrLp.bottomMargin = a.dp(10);
        scrollContent.addView(calHeader, calHdrLp);
        scrollContent.addView(listBody, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout scrollArea = new FrameLayout(a);
        scrollArea.setClipChildren(false);
        scrollArea.setClipToPadding(false);
        scrollArea.addView(sv, new FrameLayout.LayoutParams(-1, -1));
        shell.bindReturnToTop(
                scrollArea, sv, () -> shell.updateTopBarScrolled(sv.getScrollY() > a.dp(6)));
        page.addView(scrollArea, new LinearLayout.LayoutParams(-1, 0, 1f));

        CONTENT_REFRESHERS.put(
                container,
                () -> {
                    if (!UiCompat.isAttached(scrollContent)) return;
                    refreshAllRef[0].run();
                });

        refreshAllRef[0].run();
    }

    /**
     * Redesigned {@code 我的} overview dashboard:
     * <ul>
     *   <li>Primary sculpted gateway card: <b>历史与收藏</b> (with live watching/favorites counts,
     *       latest title cue, 1-tap jump pills for 3D CoverFlow History Gallery vs Collectible
     *       Favorites Postcards, and a 3-card fanned mini-poster collage).
     *   <li>Clean 2-tile quick Bento row: <b>源与资源卡包</b> | <b>多端云同步</b>.
     * </ul>
     */
    private static void renderOverviewHubCards(
            final MainActivity a,
            final MobileTheme.Palette p,
            final MobilePostureLayout.AdaptiveShellSpec adaptive,
            final LinearLayout parent,
            final Runnable reload) {
        final boolean mergeAcrossSources = CrossSourceHistoryMerger.isEnabled(a);
        final List<WatchHistory.Entry> hist = a.collapsedWatchHistory(mergeAcrossSources);
        final List<Favorites.Entry> favs = Favorites.read(a.prefs.getString(Prefs.FAVORITES, "[]"));
        int unfinishedCount = 0;
        for (WatchHistory.Entry e : hist) {
            if (!e.complete()) unfinishedCount++;
        }

        // 1. Primary Gateway Card: 历史与收藏 (opaque porcelain/obsidian card surface, zero box-clipped shadow)
        LinearLayout heroCard = a.row();
        heroCard.setTag("library-history-favorites-entry");
        heroCard.setGravity(Gravity.CENTER_VERTICAL);
        heroCard.setPadding(a.dp(16), a.dp(15), a.dp(14), a.dp(15));
        heroCard.setBackground(MobileTheme.groupedCardBg(a, 22f));
        applySoftHubCardElevation(a, p, heroCard);

        LinearLayout leftCol = a.vertical();
        LinearLayout titleRow = a.row();
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView headTv = a.text("历史与收藏", 18f, p.textPrimary);
        headTv.setTypeface(null, Typeface.BOLD);
        titleRow.addView(headTv);

        MobileIcons.IconView chev =
                MobileIcons.create(a, MobileIcons.IC_CHEVRON_RIGHT, 14f, p.textTertiary);
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(a.dp(14), a.dp(14));
        chLp.leftMargin = a.dp(4);
        titleRow.addView(chev, chLp);
        leftCol.addView(titleRow);

        String summaryText;
        if (hist.isEmpty() && favs.isEmpty()) {
            summaryText = "3D 观影历史画廊 · 专属收藏明信片";
        } else {
            int watchingShow = unfinishedCount > 0 ? unfinishedCount : hist.size();
            summaryText =
                    (hist.isEmpty() ? "暂无历史" : (watchingShow + " 部在看"))
                            + "  ·  "
                            + (favs.isEmpty() ? "暂无收藏" : (favs.size() + " 张收藏明信片"));
        }
        TextView subTv = a.text(summaryText, 12.5f, p.textSecondary);
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        subTv.setPadding(0, a.dp(6), 0, 0);
        leftCol.addView(subTv);

        if (!hist.isEmpty()) {
            WatchHistory.Entry latest = hist.get(0);
            String latestTitle = resolveHistoryDisplayTitle(latest);
            TextView recentTv = a.text("最近观看：《" + latestTitle + "》", 11.5f, p.accent);
            recentTv.setSingleLine(true);
            recentTv.setEllipsize(TextUtils.TruncateAt.END);
            recentTv.setPadding(0, a.dp(3), 0, 0);
            leftCol.addView(recentTv);
        }

        // Quick-jump chips: 播放历史画廊 | 收藏明信片
        LinearLayout pillRow = a.row();
        pillRow.setGravity(Gravity.CENTER_VERTICAL);
        pillRow.setPadding(0, a.dp(11), 0, 0);

        LinearLayout histJump = a.row();
        histJump.setTag("library-open-history-gallery");
        histJump.setGravity(Gravity.CENTER_VERTICAL);
        histJump.setPadding(a.dp(11), a.dp(6), a.dp(12), a.dp(6));
        histJump.setBackground(MobileTheme.accentPillBg(a, 999));
        MobileIcons.IconView playIc =
                MobileIcons.create(a, MobileIcons.IC_PLAY, 11.5f, p.accentOnFill);
        playIc.setFilled(true);
        LinearLayout.LayoutParams piLp = new LinearLayout.LayoutParams(a.dp(11.5f), a.dp(11.5f));
        piLp.rightMargin = a.dp(4);
        histJump.addView(playIc, piLp);
        TextView hjTv = a.text("播放历史", 11.8f, p.accentOnFill);
        hjTv.setTypeface(null, Typeface.BOLD);
        histJump.addView(hjTv);
        MobileMotion.bindPress(histJump, 0.96f);
        histJump.setOnClickListener(v -> openHistoryAndFavoritesPage(a, false));
        LinearLayout.LayoutParams hjLp = new LinearLayout.LayoutParams(-2, -2);
        hjLp.rightMargin = a.dp(8);
        pillRow.addView(histJump, hjLp);

        LinearLayout favJump = a.row();
        favJump.setTag("library-open-favorites-postcards");
        favJump.setGravity(Gravity.CENTER_VERTICAL);
        favJump.setPadding(a.dp(11), a.dp(6), a.dp(12), a.dp(6));
        favJump.setBackground(MobileTheme.subtleBg(a, 999));
        MobileIcons.IconView heartIc =
                MobileIcons.create(a, MobileIcons.IC_HEART_FILLED, 11.5f, p.danger);
        LinearLayout.LayoutParams hiLp = new LinearLayout.LayoutParams(a.dp(11.5f), a.dp(11.5f));
        hiLp.rightMargin = a.dp(4);
        favJump.addView(heartIc, hiLp);
        TextView fjTv = a.text("收藏明信片", 11.8f, p.textPrimary);
        fjTv.setTypeface(null, Typeface.BOLD);
        favJump.addView(fjTv);
        MobileMotion.bindPress(favJump, 0.96f);
        favJump.setOnClickListener(v -> openHistoryAndFavoritesPage(a, true));
        pillRow.addView(favJump, new LinearLayout.LayoutParams(-2, -2));

        leftCol.addView(pillRow);
        heroCard.addView(leftCol, new LinearLayout.LayoutParams(0, -2, 1f));

        // Right: fanned 3-poster mini collage (concentric 10dp inner radius inside 12dp inset ->
        // 22dp outer)
        List<String> previewPosters = new ArrayList<>(3);
        for (WatchHistory.Entry e : hist) {
            if (e.poster != null && !e.poster.trim().isEmpty()) {
                previewPosters.add(e.poster.trim());
                if (previewPosters.size() >= 2) break;
            }
        }
        for (Favorites.Entry f : favs) {
            if (previewPosters.size() >= 3) break;
            if (f.poster != null
                    && !f.poster.trim().isEmpty()
                    && !previewPosters.contains(f.poster.trim())) {
                previewPosters.add(f.poster.trim());
            }
        }
        for (WatchHistory.Entry e : hist) {
            if (previewPosters.size() >= 3) break;
            if (e.poster != null
                    && !e.poster.trim().isEmpty()
                    && !previewPosters.contains(e.poster.trim())) {
                previewPosters.add(e.poster.trim());
            }
        }

        FrameLayout fanStage = new FrameLayout(a);
        fanStage.setClipChildren(false);
        fanStage.setClipToPadding(false);
        int miniW = a.dp(54);
        int miniH = a.dp(74);
        int outlineColor = p.isDark ? 0x1AFFFFFF : 0x1A000000;
        if (previewPosters.isEmpty()) {
            FrameLayout placeholder = new FrameLayout(a);
            GradientDrawable phBg = a.bg(p.bgSubtle, 12);
            phBg.setStroke(1, outlineColor);
            placeholder.setBackground(phBg);
            MobileIcons.IconView phIc =
                    MobileIcons.create(
                            a,
                            MobileIcons.IC_HEART_FILLED,
                            22f,
                            MobileTheme.withAlpha(p.accent, 0xCC));
            placeholder.addView(
                    phIc, new FrameLayout.LayoutParams(a.dp(22), a.dp(22), Gravity.CENTER));
            fanStage.addView(
                    placeholder, new FrameLayout.LayoutParams(miniW, miniH, Gravity.CENTER));
        } else {
            int n = Math.min(3, previewPosters.size());
            float[] rots =
                    n == 1
                            ? new float[] {0f}
                            : (n == 2 ? new float[] {-6f, 5f} : new float[] {-9f, 7f, 0f});
            int[] dxs =
                    n == 1
                            ? new int[] {0}
                            : (n == 2
                                    ? new int[] {-a.dp(8), a.dp(7)}
                                    : new int[] {-a.dp(13), a.dp(13), 0});
            int[] dys =
                    n == 1
                            ? new int[] {0}
                            : (n == 2
                                    ? new int[] {a.dp(3), -a.dp(2)}
                                    : new int[] {a.dp(5), a.dp(4), -a.dp(2)});
            int[] order =
                    n == 3 ? new int[] {2, 1, 0} : (n == 2 ? new int[] {1, 0} : new int[] {0});
            for (int k = 0; k < n; k++) {
                int pIdx = order[k];
                FrameLayout cardFrame = new FrameLayout(a);
                cardFrame.setBackground(a.bg(p.bgSubtle, 10));
                if (Build.VERSION.SDK_INT >= 21) {
                    cardFrame.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
                    UiCompat.setClipToOutline(cardFrame, true);
                    UiCompat.setElevation(cardFrame, a.dp(k == n - 1 ? 5f : 2f));
                }
                ImageView iv = new ImageView(a);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                a.poster(previewPosters.get(pIdx), iv);
                cardFrame.addView(iv, new FrameLayout.LayoutParams(-1, -1));
                View rim = new View(a);
                GradientDrawable rimBg = new GradientDrawable();
                rimBg.setColor(Color.TRANSPARENT);
                rimBg.setCornerRadius(a.dp(10f));
                rimBg.setStroke(1, outlineColor);
                rim.setBackground(rimBg);
                cardFrame.addView(rim, new FrameLayout.LayoutParams(-1, -1));
                cardFrame.setRotation(rots[k]);
                cardFrame.setTranslationX(dxs[k]);
                cardFrame.setTranslationY(dys[k]);
                fanStage.addView(
                        cardFrame, new FrameLayout.LayoutParams(miniW, miniH, Gravity.CENTER));
            }
        }
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(a.dp(88), a.dp(88));
        fsLp.leftMargin = a.dp(10);
        heroCard.addView(fanStage, fsLp);

        MobileMotion.bindTactilePress(heroCard, 0.97f);
        heroCard.setOnClickListener(
                v -> openHistoryAndFavoritesPage(a, hist.isEmpty() && !favs.isEmpty()));
        parent.addView(heroCard, new LinearLayout.LayoutParams(-1, -2));

        // 2. Quick 2-Tile Bento Row: 源与资源卡包 | 多端云同步
        a.gap(parent, 10);
        LinearLayout bentoRow = a.row();
        bentoRow.setClipChildren(false);
        bentoRow.setClipToPadding(false);
        int siteCount = (a.config != null && a.config.sites != null) ? a.config.sites.size() : 0;
        String walletSub =
                siteCount > 0 ? (siteCount + " 个片源 · 直播 · 网盘与媒体库") : "片源 · 直播 · 网盘 · 媒体库";
        LinearLayout walletTile =
                buildCompactHubTile(
                        a,
                        p,
                        "library-wallet-bento",
                        MobileIcons.IC_FOLDER,
                        p.accent,
                        "源与资源卡包",
                        walletSub,
                        () -> MobileWalletCardDeck.show(a, MobileWalletCardDeck.TAB_SUBSCRIPTIONS));
        LinearLayout.LayoutParams wtLp = new LinearLayout.LayoutParams(0, -2, 1f);
        wtLp.rightMargin = a.dp(10);
        bentoRow.addView(walletTile, wtLp);

        LinearLayout syncTile =
                buildCompactHubTile(
                        a,
                        p,
                        "library-sync-bento",
                        MobileIcons.IC_CLOUD_SYNC,
                        0xFF10B981,
                        "多端云同步",
                        "WebDAV · 局域网互传",
                        () -> CloudSyncDialog.show(a, reload));
        bentoRow.addView(syncTile, new LinearLayout.LayoutParams(0, -2, 1f));
        parent.addView(bentoRow, new LinearLayout.LayoutParams(-1, -2));
    }

    private static LinearLayout buildCompactHubTile(
            MainActivity a,
            MobileTheme.Palette p,
            String tag,
            int iconId,
            int tint,
            String title,
            String subtitle,
            Runnable onTap) {
        LinearLayout tile = a.row();
        tile.setTag(tag);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setPadding(a.dp(13), a.dp(12), a.dp(12), a.dp(12));
        tile.setBackground(MobileTheme.groupedCardBg(a, 18f));
        applySoftHubCardElevation(a, p, tile);

        FrameLayout badge = MobileIcons.badge(a, iconId, tint, 34, 17);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(a.dp(34), a.dp(34));
        bLp.rightMargin = a.dp(10);
        tile.addView(badge, bLp);

        LinearLayout col = a.vertical();
        TextView t = a.text(title, 13.8f, p.textPrimary);
        t.setTypeface(null, Typeface.BOLD);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(t);

        TextView s = a.text(subtitle, 11.2f, p.textSecondary);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);
        s.setPadding(0, a.dp(2), 0, 0);
        col.addView(s);
        tile.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));

        MobileMotion.bindPress(tile, 0.96f);
        tile.setOnClickListener(v -> onTap.run());
        return tile;
    }

    private static void applySoftHubCardElevation(
            MainActivity a, MobileTheme.Palette p, View card) {
        if (card == null) return;
        if (Build.VERSION.SDK_INT >= 21) {
            card.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        }
        if (p.isDark) {
            UiCompat.setElevation(card, 0f);
            return;
        }
        UiCompat.setElevation(card, a.dp(1.5f));
        if (Build.VERSION.SDK_INT >= 28) {
            card.setOutlineAmbientShadowColor(0x160F172A);
            card.setOutlineSpotShadowColor(0x1C0F172A);
        }
    }

    private static LinearLayout createGroupedListCard(MainActivity a, MobileTheme.Palette p) {
        LinearLayout card = a.vertical();
        card.setBackground(MobileTheme.cardBg(a, 16));
        if (Build.VERSION.SDK_INT >= 21) {
            card.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
            UiCompat.setClipToOutline(card, true);
        }
        if (!p.isDark) UiCompat.setElevation(card, a.dp(1.5f));
        return card;
    }

    private static void addInsetDivider(
            MainActivity a, LinearLayout card, MobileTheme.Palette p, int leftInsetDp) {
        View divider = new View(a);
        divider.setBackgroundColor(p.hairline);
        LinearLayout.LayoutParams dlp =
                new LinearLayout.LayoutParams(-1, MobileTheme.hairlinePx(a));
        dlp.leftMargin = a.dp(leftInsetDp);
        card.addView(divider, dlp);
    }

    private static void renderEmptyState(
            MainActivity a,
            LinearLayout parent,
            int iconId,
            int badgeTint,
            String headline,
            String subtitle,
            String ctaLabel,
            Runnable onCta) {
        MobileTheme.Palette p = MobileTheme.of(a);
        LinearLayout box = a.vertical();
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(a.dp(24), a.dp(52), a.dp(24), a.dp(48));

        FrameLayout badge = MobileIcons.badge(a, iconId, badgeTint, 50, 24);
        box.addView(badge, new LinearLayout.LayoutParams(a.dp(50), a.dp(50)));
        a.gap(box, 14);

        TextView head = a.text(headline, 15.5f, p.textPrimary);
        head.setTypeface(null, Typeface.BOLD);
        head.setGravity(Gravity.CENTER);
        box.addView(head);

        if (subtitle != null && !subtitle.isEmpty()) {
            a.gap(box, 6);
            TextView sub = a.text(subtitle, 13f, p.textSecondary);
            sub.setGravity(Gravity.CENTER);
            sub.setLineSpacing(0, 1.35f);
            box.addView(sub);
        }
        if (ctaLabel != null && !ctaLabel.isEmpty() && onCta != null) {
            a.gap(box, 18);
            TextView cta = a.text(ctaLabel, 13.5f, p.accentOnFill);
            cta.setTypeface(null, Typeface.BOLD);
            cta.setGravity(Gravity.CENTER);
            cta.setPadding(a.dp(22), a.dp(10), a.dp(22), a.dp(10));
            cta.setBackground(MobileTheme.accentPillBg(a, 999));
            MobileMotion.bindPress(cta, 0.94f);
            cta.setOnClickListener(v -> onCta.run());
            box.addView(cta, new LinearLayout.LayoutParams(-2, -2));
        }
        parent.addView(box, new LinearLayout.LayoutParams(-1, -2));
    }

    private static String resolveHistoryDisplayTitle(WatchHistory.Entry e) {
        if (e == null) return "未命名影片";
        if (e.title != null && !e.title.trim().isEmpty()) return e.title.trim();
        if (e.episode != null && !e.episode.trim().isEmpty()) return e.episode.trim();
        if (e.id != null && !e.id.trim().isEmpty()) return e.id.trim();
        return "未命名影片";
    }

    static String resolveFavoriteSiteName(MainActivity a, String siteKey) {
        if (a != null && a.config != null && siteKey != null) {
            for (Cms.Site s : a.config.sites) {
                if (siteKey.equals(s.key) && s.name != null && !s.name.trim().isEmpty()) {
                    return MobileDetailRoutePicker.cleanSiteDisplayName(s.name);
                }
            }
        }
        return (siteKey == null || siteKey.trim().isEmpty()) ? "我的收藏" : siteKey.trim();
    }

    static void openFavoriteDetail(MainActivity a, Favorites.Entry f, View sourceView) {
        if (PersonalNetdiskBrowser.tryOpenPersonalCloudEntry(a, f.site, f.id)) {
            return;
        }
        Cms.Site targetSite = null;
        if (a.config != null) {
            for (Cms.Site s : a.config.sites) {
                if (s.key.equals(f.site)) {
                    targetSite = s;
                    break;
                }
            }
        }
        if (targetSite == null) {
            MobileRootShell.openSearch(a, f.title);
            return;
        }
        MobilePosterTransition.openDetailFromCard(a, targetSite, f.video(), sourceView, 14f, false);
    }

    static void renderFavoritesByMode(
            final MainActivity a,
            final List<Favorites.Entry> favs,
            final int rawMode,
            final int effectiveContentW,
            final boolean forceDarkStage,
            final LinearLayout parent,
            final Runnable reload) {
        if (favs == null || favs.isEmpty()) return;
        int mode = clampFavoritesLayout(rawMode);
        MobileTheme.Palette p = MobileTheme.of(a);
        MobilePostureLayout.AdaptiveShellSpec adaptive =
                a.mobileShell != null ? a.mobileShell.currentAdaptiveSpec() : null;
        switch (mode) {
            case FAVORITES_LAYOUT_STACK:
                renderFavoritesPostcardStack(
                        a, p, favs, effectiveContentW, forceDarkStage, parent, reload);
                break;
            case FAVORITES_LAYOUT_GRID:
                renderFavoritesPosterWall(
                        a, p, adaptive, favs, effectiveContentW, forceDarkStage, parent, reload);
                break;
            case FAVORITES_LAYOUT_ROWS:
                renderFavoritesDetailRows(a, p, favs, forceDarkStage, parent, reload);
                break;
            case FAVORITES_LAYOUT_LIST:
            default:
                renderFavoritesPostcardGrid(a, adaptive, favs, effectiveContentW, parent, reload);
                break;
        }
    }

    private static void renderFavoritesPosterWall(
            final MainActivity a,
            final MobileTheme.Palette p,
            final MobilePostureLayout.AdaptiveShellSpec adaptive,
            final List<Favorites.Entry> favs,
            final int effectiveContentW,
            final boolean forceDarkStage,
            final LinearLayout parent,
            final Runnable reload) {
        int cols =
                adaptive != null
                        ? Math.max(3, adaptive.historyColumnsForMode(HISTORY_LAYOUT_GRID))
                        : (effectiveContentW >= a.dp(600) ? 4 : 3);
        int gapPx = a.dp(10);
        int cellW = Math.max(a.dp(88), (effectiveContentW - gapPx * (cols - 1)) / cols);
        int posterH = Math.round(cellW * 1.44f);
        int titleColor = forceDarkStage ? 0xFFF8FAFC : p.textPrimary;
        int subColor = forceDarkStage ? 0x99CBD5E1 : p.textSecondary;
        int cardFill = forceDarkStage ? 0xFF171A24 : p.bgSubtle;
        int outlineColor = (forceDarkStage || p.isDark) ? 0x1AFFFFFF : 0x1A000000;

        LinearLayout wall = a.vertical();
        wall.setTag("favorites-poster-wall");
        for (int i = 0; i < favs.size(); i += cols) {
            LinearLayout row = a.row();
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
                if (c > 0) lp.leftMargin = gapPx;
                if (idx < favs.size()) {
                    final Favorites.Entry f = favs.get(idx);
                    final String siteDisplay = resolveFavoriteSiteName(a, f.site);
                    final Runnable confirmRemove =
                            () ->
                                    MobileBottomSheet.showConfirm(
                                            a,
                                            "取消收藏影片？",
                                            "将把《" + f.title + "》移出收藏列表。",
                                            "取消收藏",
                                            true,
                                            () ->
                                                    CloudSyncDialog.removeFavoriteWithTombstone(
                                                            a, f.site, f.id, reload));
                    LinearLayout itemCol = a.vertical();
                    final FrameLayout posterBox = new FrameLayout(a);
                    posterBox.setBackground(a.bg(cardFill, 14));
                    if (Build.VERSION.SDK_INT >= 21) {
                        posterBox.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
                        UiCompat.setClipToOutline(posterBox, true);
                    }
                    ImageView iv = new ImageView(a);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    if (f.poster != null && !f.poster.isEmpty()) a.poster(f.poster, iv);
                    posterBox.addView(iv, new FrameLayout.LayoutParams(-1, -1));

                    View rim = new View(a);
                    GradientDrawable rimBg = new GradientDrawable();
                    rimBg.setColor(Color.TRANSPARENT);
                    rimBg.setCornerRadius(a.dp(14f));
                    rimBg.setStroke(1, outlineColor);
                    rim.setBackground(rimBg);
                    posterBox.addView(rim, new FrameLayout.LayoutParams(-1, -1));

                    FrameLayout heartBtn = new FrameLayout(a);
                    GradientDrawable hBg = a.bg(0x800B0D14, 999);
                    hBg.setStroke(1, 0x26FFFFFF);
                    heartBtn.setBackground(hBg);
                    MobileIcons.IconView hIc =
                            MobileIcons.create(a, MobileIcons.IC_HEART_FILLED, 12.5f, 0xFFFF4D6D);
                    heartBtn.addView(
                            hIc,
                            new FrameLayout.LayoutParams(a.dp(12.5f), a.dp(12.5f), Gravity.CENTER));
                    heartBtn.setOnClickListener(v -> confirmRemove.run());
                    FrameLayout.LayoutParams hbLp =
                            new FrameLayout.LayoutParams(
                                    a.dp(26), a.dp(26), Gravity.TOP | Gravity.RIGHT);
                    hbLp.setMargins(0, a.dp(6), a.dp(6), 0);
                    posterBox.addView(heartBtn, hbLp);

                    itemCol.addView(posterBox, new LinearLayout.LayoutParams(-1, posterH));

                    TextView tTv = a.text(f.title, 13f, titleColor);
                    tTv.setTypeface(null, Typeface.BOLD);
                    tTv.setSingleLine(true);
                    tTv.setEllipsize(TextUtils.TruncateAt.END);
                    tTv.setPadding(a.dp(1), a.dp(6), a.dp(1), 0);
                    itemCol.addView(tTv);

                    TextView sTv = a.text(siteDisplay, 11f, subColor);
                    sTv.setSingleLine(true);
                    sTv.setEllipsize(TextUtils.TruncateAt.END);
                    sTv.setPadding(a.dp(1), a.dp(2), a.dp(1), 0);
                    itemCol.addView(sTv);

                    MobileMotion.bindPress(itemCol, 0.96f);
                    itemCol.setOnClickListener(v -> openFavoriteDetail(a, f, posterBox));
                    itemCol.setOnLongClickListener(
                            v -> {
                                confirmRemove.run();
                                return true;
                            });
                    row.addView(itemCol, lp);
                } else {
                    row.addView(new View(a), lp);
                }
            }
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
            rLp.bottomMargin = a.dp(14);
            wall.addView(row, rLp);
        }
        parent.addView(wall, new LinearLayout.LayoutParams(-1, -2));
    }

    private static void renderFavoritesDetailRows(
            final MainActivity a,
            final MobileTheme.Palette p,
            final List<Favorites.Entry> favs,
            final boolean forceDarkStage,
            final LinearLayout parent,
            final Runnable reload) {
        LinearLayout listCard = a.vertical();
        listCard.setTag("favorites-detail-rows");
        if (forceDarkStage) {
            GradientDrawable cBg = a.bg(0xFF141720, 18);
            cBg.setStroke(MobileTheme.hairlinePx(a), 0x22FFFFFF);
            listCard.setBackground(cBg);
        } else {
            listCard = createGroupedListCard(a, p);
            listCard.setTag("favorites-detail-rows");
        }
        int titleColor = forceDarkStage ? 0xFFF8FAFC : p.textPrimary;
        int subColor = forceDarkStage ? 0x99CBD5E1 : p.textSecondary;
        int divColor = forceDarkStage ? 0x1EFFFFFF : p.hairline;
        int outlineColor = (forceDarkStage || p.isDark) ? 0x1AFFFFFF : 0x1A000000;

        for (int i = 0; i < favs.size(); i++) {
            if (i > 0) {
                View div = new View(a);
                div.setBackgroundColor(divColor);
                LinearLayout.LayoutParams dlp =
                        new LinearLayout.LayoutParams(-1, MobileTheme.hairlinePx(a));
                dlp.leftMargin = a.dp(78);
                listCard.addView(div, dlp);
            }
            final Favorites.Entry f = favs.get(i);
            final String siteDisplay = resolveFavoriteSiteName(a, f.site);
            final int style = MobileFavoritePostcard.styleForFavoriteKey(f.site, f.id, f.title);
            final Runnable confirmRemove =
                    () ->
                            MobileBottomSheet.showConfirm(
                                    a,
                                    "取消收藏影片？",
                                    "将把《" + f.title + "》移出收藏列表。",
                                    "取消收藏",
                                    true,
                                    () ->
                                            CloudSyncDialog.removeFavoriteWithTombstone(
                                                    a, f.site, f.id, reload));

            LinearLayout row = a.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));

            final FrameLayout picBox = new FrameLayout(a);
            picBox.setBackground(a.bg(forceDarkStage ? 0xFF202432 : p.bgSubtle, 10));
            if (Build.VERSION.SDK_INT >= 21) {
                picBox.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
                UiCompat.setClipToOutline(picBox, true);
            }
            ImageView pic = new ImageView(a);
            pic.setScaleType(ImageView.ScaleType.CENTER_CROP);
            if (f.poster != null && !f.poster.isEmpty()) a.poster(f.poster, pic);
            picBox.addView(pic, new FrameLayout.LayoutParams(-1, -1));
            View rim = new View(a);
            GradientDrawable rimBg = new GradientDrawable();
            rimBg.setColor(Color.TRANSPARENT);
            rimBg.setCornerRadius(a.dp(10f));
            rimBg.setStroke(1, outlineColor);
            rim.setBackground(rimBg);
            picBox.addView(rim, new FrameLayout.LayoutParams(-1, -1));

            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(a.dp(54), a.dp(74));
            pLp.rightMargin = a.dp(12);
            row.addView(picBox, pLp);

            LinearLayout info = a.vertical();
            TextView tTv = a.text(f.title, 14.8f, titleColor);
            tTv.setTypeface(null, Typeface.BOLD);
            tTv.setSingleLine(true);
            tTv.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(tTv);

            TextView sTv =
                    a.text(
                            siteDisplay + " · " + MobileFavoritePostcard.styleName(style),
                            12f,
                            subColor);
            sTv.setSingleLine(true);
            sTv.setEllipsize(TextUtils.TruncateAt.END);
            sTv.setPadding(0, a.dp(4), 0, 0);
            info.addView(sTv);
            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));

            FrameLayout delBtn = new FrameLayout(a);
            delBtn.setContentDescription("取消收藏");
            android.graphics.drawable.Drawable dBg =
                    forceDarkStage ? a.bg(0x1FFFFFFF, 999) : MobileTheme.pillBg(a, false, 999);
            delBtn.setBackground(dBg);
            MobileIcons.IconView hIc =
                    MobileIcons.create(a, MobileIcons.IC_HEART_FILLED, 13.5f, 0xFFFF4D6D);
            delBtn.addView(
                    hIc, new FrameLayout.LayoutParams(a.dp(13.5f), a.dp(13.5f), Gravity.CENTER));
            MobileMotion.bindPress(delBtn, 0.90f);
            delBtn.setOnClickListener(v -> confirmRemove.run());
            LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(a.dp(32), a.dp(32));
            dbLp.leftMargin = a.dp(8);
            row.addView(delBtn, dbLp);

            MobileMotion.bindPress(row, 0.98f);
            row.setOnClickListener(v -> openFavoriteDetail(a, f, picBox));
            row.setOnLongClickListener(
                    v -> {
                        confirmRemove.run();
                        return true;
                    });
            listCard.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        parent.addView(listCard, new LinearLayout.LayoutParams(-1, -2));
    }

    private static void renderFavoritesPostcardGrid(
            final MainActivity a,
            MobilePostureLayout.AdaptiveShellSpec adaptive,
            final List<Favorites.Entry> favs,
            int effectiveContentW,
            LinearLayout parent,
            final Runnable reload) {
        int cols =
                adaptive != null && adaptive.historyColumnsForMode(HISTORY_LAYOUT_CARDS) >= 2
                        ? Math.min(2, adaptive.historyColumnsForMode(HISTORY_LAYOUT_CARDS))
                        : 1;
        int shadowPadPx = a.dp(10);
        int colGapPx = a.dp(4);
        int rawCellW =
                cols == 1
                        ? effectiveContentW
                        : Math.max(a.dp(200), (effectiveContentW - colGapPx * (cols - 1)) / cols);
        int cardW = Math.max(a.dp(180), rawCellW - shadowPadPx * 2);
        int cardH = Math.round(cardW / 1.58f);

        LinearLayout gridRoot = a.vertical();
        gridRoot.setTag("favorites-postcard-grid");
        gridRoot.setClipChildren(false);
        gridRoot.setClipToPadding(false);

        for (int i = 0; i < favs.size(); i += cols) {
            LinearLayout row = a.row();
            row.setClipChildren(false);
            row.setClipToPadding(false);
            row.setGravity(Gravity.CENTER_VERTICAL);
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, -2, 1f);
                if (c > 0) cellLp.leftMargin = colGapPx;
                if (idx < favs.size()) {
                    final Favorites.Entry f = favs.get(idx);
                    final int style =
                            MobileFavoritePostcard.styleForFavoriteKey(f.site, f.id, f.title);
                    final String siteDisplay = resolveFavoriteSiteName(a, f.site);
                    final Runnable confirmRemove =
                            () ->
                                    MobileBottomSheet.showConfirm(
                                            a,
                                            "取消收藏影片？",
                                            "将把《" + f.title + "》移出收藏明信片。",
                                            "取消收藏",
                                            true,
                                            () ->
                                                    CloudSyncDialog.removeFavoriteWithTombstone(
                                                            a, f.site, f.id, reload));
                    final FrameLayout[] cardRef = {null};
                    FrameLayout postcard =
                            MobileFavoritePostcard.createCollectibleCard(
                                    a,
                                    style,
                                    f.title,
                                    siteDisplay,
                                    f.poster,
                                    cardW,
                                    cardH,
                                    shadowPadPx,
                                    v -> openFavoriteDetail(a, f, cardRef[0]),
                                    v -> {
                                        confirmRemove.run();
                                        return true;
                                    },
                                    confirmRemove);
                    cardRef[0] = postcard;
                    MobileMotion.bindTactilePress(postcard, 0.97f);
                    row.addView(postcard, cellLp);
                } else {
                    row.addView(new View(a), cellLp);
                }
            }
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
            rLp.bottomMargin = a.dp(2);
            gridRoot.addView(row, rLp);
        }
        parent.addView(gridRoot, new LinearLayout.LayoutParams(-1, -2));
    }

    private static void renderFavoritesPostcardStack(
            final MainActivity a,
            final MobileTheme.Palette p,
            final List<Favorites.Entry> favs,
            int effectiveContentW,
            final boolean forceDarkStage,
            LinearLayout parent,
            final Runnable reload) {
        final int count = favs.size();
        final int shadowPadPx = a.dp(12);
        final int maxCardW = Math.min(effectiveContentW - shadowPadPx * 2, a.dp(360));
        final int cardW = Math.max(a.dp(220), maxCardW);
        final int cardH = Math.round(cardW / 1.56f);

        final int[] activeIdx = {Math.max(0, count - 1)};
        final Runnable[] applyPoseRef = {null};
        final int touchSlop = android.view.ViewConfiguration.get(a).getScaledTouchSlop();
        final float stepPx = Math.max(a.dp(34), cardH * 0.22f);

        final FrameLayout deckStage =
                new FrameLayout(a) {
                    private float downX;
                    private float downY;
                    private int dragAnchorIndex;
                    private boolean riffleDragging;

                    @Override
                    public boolean onInterceptTouchEvent(android.view.MotionEvent ev) {
                        if (count <= 1) return false;
                        int act = ev.getActionMasked();
                        if (act == android.view.MotionEvent.ACTION_DOWN) {
                            downX = ev.getRawX();
                            downY = ev.getRawY();
                            dragAnchorIndex = activeIdx[0];
                            riffleDragging = false;
                            return false;
                        } else if (act == android.view.MotionEvent.ACTION_MOVE) {
                            float dx = ev.getRawX() - downX;
                            float dy = ev.getRawY() - downY;
                            if (Math.abs(dy) > touchSlop * 1.15f && Math.abs(dy) > Math.abs(dx)) {
                                int deltaStep = Math.round(-dy / stepPx);
                                int candidate =
                                        Math.max(
                                                0,
                                                Math.min(count - 1, dragAnchorIndex + deltaStep));
                                if (candidate != dragAnchorIndex) {
                                    riffleDragging = true;
                                    if (getParent() != null) {
                                        getParent().requestDisallowInterceptTouchEvent(true);
                                    }
                                    return true;
                                }
                            }
                        }
                        return false;
                    }

                    @Override
                    public boolean onTouchEvent(android.view.MotionEvent ev) {
                        if (count <= 1) return super.onTouchEvent(ev);
                        int act = ev.getActionMasked();
                        if (act == android.view.MotionEvent.ACTION_MOVE) {
                            float dy = ev.getRawY() - downY;
                            int next =
                                    Math.max(
                                            0,
                                            Math.min(
                                                    count - 1,
                                                    dragAnchorIndex + Math.round(-dy / stepPx)));
                            if (next != activeIdx[0]) {
                                activeIdx[0] = next;
                                performHapticFeedback(
                                        android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                                if (applyPoseRef[0] != null) applyPoseRef[0].run();
                            }
                            return true;
                        } else if (act == android.view.MotionEvent.ACTION_UP
                                || act == android.view.MotionEvent.ACTION_CANCEL) {
                            if (riffleDragging && getParent() != null) {
                                getParent().requestDisallowInterceptTouchEvent(false);
                            }
                            riffleDragging = false;
                            return true;
                        }
                        return super.onTouchEvent(ev);
                    }
                };
        deckStage.setTag("favorites-postcard-stack");
        deckStage.setClipChildren(false);
        deckStage.setClipToPadding(false);

        final List<FrameLayout> cardViews = new ArrayList<>(count);
        final TextView activeTitleTv =
                a.text("", 14.5f, forceDarkStage ? 0xFFF8FAFC : p.textPrimary);
        activeTitleTv.setTypeface(null, Typeface.BOLD);
        activeTitleTv.setSingleLine(true);
        activeTitleTv.setEllipsize(TextUtils.TruncateAt.END);
        final TextView activeSubTv =
                a.text("", 11.8f, forceDarkStage ? 0x99CBD5E1 : p.textSecondary);
        activeSubTv.setSingleLine(true);
        activeSubTv.setEllipsize(TextUtils.TruncateAt.END);
        applyPoseRef[0] =
                () -> {
                    int focus = activeIdx[0];
                    float maxBottom = cardH + shadowPadPx * 2;
                    boolean reduced = MobileMotion.isReduced(a);
                    for (int i = 0; i < count; i++) {
                        FrameLayout cv = cardViews.get(i);
                        float[] pose = computeStackedPostcardPose(i, count, focus, cardH);
                        float targetY = pose[0];
                        float targetScale = pose[1];
                        float targetRot = pose[2];
                        float targetAlpha = pose[3];
                        float targetZ = (i == focus) ? a.dp(14f) : a.dp(2f + i * 0.35f);
                        if (Build.VERSION.SDK_INT >= 21) {
                            cv.setTranslationZ(targetZ);
                        }
                        if (reduced || cv.getTag(R.id.postcard_pose_initialized) == null) {
                            cv.setTranslationY(targetY);
                            cv.setScaleX(targetScale);
                            cv.setScaleY(targetScale);
                            cv.setRotation(targetRot);
                            cv.setAlpha(targetAlpha);
                            cv.setTag(R.id.postcard_pose_initialized, Boolean.TRUE);
                        } else {
                            cv.animate().cancel();
                            cv.animate()
                                    .translationY(targetY)
                                    .scaleX(targetScale)
                                    .scaleY(targetScale)
                                    .rotation(targetRot)
                                    .alpha(targetAlpha)
                                    .setDuration(260L)
                                    .setInterpolator(MotionTokens.createDecelerateInterpolator())
                                    .start();
                        }
                        float bot = targetY + cardH + shadowPadPx * 2;
                        if (bot > maxBottom) maxBottom = bot;
                    }
                    ViewGroup.LayoutParams stLp = deckStage.getLayoutParams();
                    int stageH = Math.round(maxBottom) + a.dp(10);
                    if (stLp != null && stLp.height != stageH) {
                        stLp.height = stageH;
                        deckStage.setLayoutParams(stLp);
                    }
                    Favorites.Entry cur = favs.get(focus);
                    activeTitleTv.setText(cur.title);
                    int st =
                            MobileFavoritePostcard.styleForFavoriteKey(cur.site, cur.id, cur.title);
                    activeSubTv.setText(
                            resolveFavoriteSiteName(a, cur.site)
                                    + " · "
                                    + MobileFavoritePostcard.styleName(st)
                                    + " · "
                                    + (focus + 1)
                                    + "/"
                                    + count);
                };

        for (int i = 0; i < count; i++) {
            final int idx = i;
            final Favorites.Entry f = favs.get(i);
            final int style = MobileFavoritePostcard.styleForFavoriteKey(f.site, f.id, f.title);
            final String siteDisplay = resolveFavoriteSiteName(a, f.site);
            final Runnable confirmRemove =
                    () ->
                            MobileBottomSheet.showConfirm(
                                    a,
                                    "取消收藏影片？",
                                    "将把《" + f.title + "》移出收藏明信片。",
                                    "取消收藏",
                                    true,
                                    () ->
                                            CloudSyncDialog.removeFavoriteWithTombstone(
                                                    a, f.site, f.id, reload));
            final FrameLayout[] cardRef = {null};
            FrameLayout card =
                    MobileFavoritePostcard.createCollectibleCard(
                            a,
                            style,
                            f.title,
                            siteDisplay,
                            f.poster,
                            cardW,
                            cardH,
                            shadowPadPx,
                            v -> {
                                if (activeIdx[0] != idx) {
                                    activeIdx[0] = idx;
                                    v.performHapticFeedback(
                                            android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                                    if (applyPoseRef[0] != null) applyPoseRef[0].run();
                                } else {
                                    openFavoriteDetail(a, f, cardRef[0]);
                                }
                            },
                            v -> {
                                confirmRemove.run();
                                return true;
                            },
                            null);
            cardRef[0] = card;
            card.setPivotX((cardW + shadowPadPx * 2) * 0.5f);
            card.setPivotY((cardH + shadowPadPx * 2) * 0.5f);
            cardViews.add(card);
            deckStage.addView(
                    card,
                    new FrameLayout.LayoutParams(
                            cardW + shadowPadPx * 2,
                            cardH + shadowPadPx * 2,
                            Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        }

        // Compact floating action bar pinned above the deck for the focused postcard
        LinearLayout focusBar = a.row();
        focusBar.setTag("favorites-stack-focus-bar");
        focusBar.setGravity(Gravity.CENTER_VERTICAL);
        focusBar.setPadding(a.dp(14), a.dp(10), a.dp(12), a.dp(10));
        if (forceDarkStage) {
            GradientDrawable fbBg = a.bg(0xFF151822, 16);
            fbBg.setStroke(MobileTheme.hairlinePx(a), 0x24FFFFFF);
            focusBar.setBackground(fbBg);
        } else {
            focusBar.setBackground(MobileTheme.cardBg(a, 16));
            if (!p.isDark) UiCompat.setElevation(focusBar, a.dp(1.5f));
        }

        LinearLayout textCol = a.vertical();
        textCol.addView(activeTitleTv);
        activeSubTv.setPadding(0, a.dp(2), 0, 0);
        textCol.addView(activeSubTv);
        focusBar.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView openBtn = a.text("打开详情", 12.2f, p.accentOnFill);
        openBtn.setTypeface(null, Typeface.BOLD);
        openBtn.setPadding(a.dp(12), a.dp(7), a.dp(12), a.dp(7));
        openBtn.setBackground(MobileTheme.accentPillBg(a, 999));
        MobileMotion.bindPress(openBtn, 0.94f);
        openBtn.setOnClickListener(
                v -> {
                    int fIdx = activeIdx[0];
                    if (fIdx >= 0 && fIdx < favs.size()) {
                        openFavoriteDetail(a, favs.get(fIdx), cardViews.get(fIdx));
                    }
                });
        LinearLayout.LayoutParams obLp = new LinearLayout.LayoutParams(-2, -2);
        obLp.leftMargin = a.dp(8);
        focusBar.addView(openBtn, obLp);

        FrameLayout delBtn = new FrameLayout(a);
        delBtn.setContentDescription("取消收藏");
        delBtn.setBackground(
                forceDarkStage ? a.bg(0x22FFFFFF, 999) : MobileTheme.pillBg(a, false, 999));
        MobileIcons.IconView heartIc =
                MobileIcons.create(a, MobileIcons.IC_HEART_FILLED, 14f, p.danger);
        delBtn.addView(heartIc, new FrameLayout.LayoutParams(a.dp(14), a.dp(14), Gravity.CENTER));
        MobileMotion.bindPress(delBtn, 0.90f);
        delBtn.setOnClickListener(
                v -> {
                    int fIdx = activeIdx[0];
                    if (fIdx >= 0 && fIdx < favs.size()) {
                        Favorites.Entry target = favs.get(fIdx);
                        MobileBottomSheet.showConfirm(
                                a,
                                "取消收藏影片？",
                                "将把《" + target.title + "》移出收藏明信片。",
                                "取消收藏",
                                true,
                                () ->
                                        CloudSyncDialog.removeFavoriteWithTombstone(
                                                a, target.site, target.id, reload));
                    }
                });
        LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(a.dp(32), a.dp(32));
        dbLp.leftMargin = a.dp(8);
        focusBar.addView(delBtn, dbLp);

        LinearLayout.LayoutParams fbLp = new LinearLayout.LayoutParams(-1, -2);
        fbLp.bottomMargin = a.dp(8);
        parent.addView(focusBar, fbLp);
        parent.addView(
                deckStage, new LinearLayout.LayoutParams(-1, cardH + shadowPadPx * 2 + a.dp(40)));
        applyPoseRef[0].run();
    }

    private static void renderFollowCalendar(final MainActivity a, final LinearLayout parent) {
        final MobileTheme.Palette p = MobileTheme.of(a);
        final String[] dayLabels = {"周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        HorizontalScrollView dayHsv = new HorizontalScrollView(a);
        dayHsv.setHorizontalScrollBarEnabled(false);
        final LinearLayout dayRow = a.row();
        dayHsv.addView(dayRow);
        parent.addView(dayHsv, new LinearLayout.LayoutParams(-1, -2));
        a.gap(parent, 12);

        final LinearLayout itemsBox = a.vertical();
        parent.addView(itemsBox, new LinearLayout.LayoutParams(-1, -2));
        final java.util.List<TrackingRatingService.CalendarEntry> entries =
                new java.util.ArrayList<>();
        final TextView status = a.text("正在获取本周放送排期…", 12, p.textSecondary);
        final TextView add = a.text("＋ 添加我的追剧排期", 14, p.accent);
        add.setGravity(Gravity.CENTER);
        parent.addView(add, 0, new LinearLayout.LayoutParams(-1, a.dp(42)));
        parent.addView(status, new LinearLayout.LayoutParams(-1, -2));
        final Runnable renderDay =
                new Runnable() {
                    @Override
                    public void run() {
                        dayRow.removeAllViews();
                        for (int d = 1; d <= 7; d++) {
                            final int dayNum = d;
                            boolean sel = (d == selectedWeekday);
                            TextView pill =
                                    a.text(
                                            dayLabels[d - 1],
                                            12.5f,
                                            sel ? p.accent : p.textSecondary);
                            pill.setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
                            pill.setPadding(a.dp(13), a.dp(6), a.dp(13), a.dp(6));
                            pill.setBackground(MobileTheme.pillBg(a, sel, 999));
                            MobileMotion.bindPress(pill, 0.94f);
                            pill.setOnClickListener(
                                    v -> {
                                        selectedWeekday = dayNum;
                                        run();
                                    });
                            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                            lp.rightMargin = a.dp(7);
                            dayRow.addView(pill, lp);
                        }

                        itemsBox.removeAllViews();
                        LinearLayout groupCard = createGroupedListCard(a, p);
                        int shown = 0;
                        List<TrackingRatingService.CalendarEntry> all = new java.util.ArrayList<>();
                        org.json.JSONObject saved = savedSchedule(a);
                        for (java.util.Iterator<String> it = saved.keys(); it.hasNext(); ) {
                            String title = it.next();
                            all.add(
                                    new TrackingRatingService.CalendarEntry(
                                            saved.optInt(title), title, "长按编辑排期", "", 0, "我的追剧"));
                        }
                        all.addAll(entries);
                        for (final TrackingRatingService.CalendarEntry ce : all) {
                            if (ce.weekday != selectedWeekday) continue;
                            if (shown > 0) addInsetDivider(a, groupCard, p, 74);
                            shown++;

                            LinearLayout row = a.row();
                            row.setGravity(Gravity.CENTER_VERTICAL);
                            row.setPadding(a.dp(12), a.dp(11), a.dp(12), a.dp(11));
                            MobileSectionGroup.bindPressHighlight(row, p.bgPressed);
                            row.setOnClickListener(v -> MobileRootShell.openSearch(a, ce.title));

                            if ("我的追剧".equals(ce.sourceBadge)) {
                                row.setOnLongClickListener(
                                        v -> {
                                            editSchedule(a, ce.title, ce.weekday, dayLabels, this);
                                            return true;
                                        });
                            }
                            FrameLayout posterBox = new FrameLayout(a);
                            posterBox.setBackground(MobileTheme.subtleBg(a, 10));
                            if (Build.VERSION.SDK_INT >= 21) {
                                posterBox.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
                                posterBox.setClipToOutline(true);
                            }
                            MobileIcons.IconView phIcon =
                                    MobileIcons.create(
                                            a,
                                            MobileIcons.IC_LIVE,
                                            16f,
                                            MobileTheme.withAlpha(p.accent, 0x80));
                            posterBox.addView(
                                    phIcon,
                                    new FrameLayout.LayoutParams(
                                            a.dp(18), a.dp(18), Gravity.CENTER));
                            ImageView pic = new ImageView(a);
                            pic.setScaleType(ImageView.ScaleType.CENTER_CROP);
                            posterBox.addView(pic, new FrameLayout.LayoutParams(-1, -1));
                            if (ce.posterUrl != null && !ce.posterUrl.trim().isEmpty()) {
                                phIcon.setVisibility(View.GONE);
                                a.poster(ce.posterUrl.trim(), pic);
                            } else {
                                resolveCalendarEntryPosterAsync(a, ce.title, pic, phIcon);
                            }
                            LinearLayout.LayoutParams pLp =
                                    new LinearLayout.LayoutParams(a.dp(50), a.dp(70));
                            pLp.rightMargin = a.dp(12);
                            row.addView(posterBox, pLp);

                            LinearLayout info = a.vertical();
                            TextView t = a.text(ce.title, 14.5f, p.textPrimary);
                            t.setTypeface(null, Typeface.BOLD);
                            t.setSingleLine(true);
                            t.setEllipsize(TextUtils.TruncateAt.END);
                            info.addView(t);

                            String meta =
                                    ce.sourceBadge
                                            + (ce.subtitle.isEmpty() ? "" : (" · " + ce.subtitle))
                                            + (ce.rating > 0
                                                    ? String.format(
                                                            Locale.US, " · %.1f 分", ce.rating)
                                                    : "");
                            TextView sub = a.text(meta, 12f, p.accent);
                            sub.setSingleLine(true);
                            sub.setEllipsize(TextUtils.TruncateAt.END);
                            sub.setPadding(0, a.dp(4), 0, 0);
                            info.addView(sub);
                            row.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));

                            TextView searchTag = a.text("搜源", 12f, p.textSecondary);
                            LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-2, -2);
                            stLp.leftMargin = a.dp(8);
                            stLp.rightMargin = a.dp(4);
                            row.addView(searchTag, stLp);

                            MobileIcons.IconView chev =
                                    MobileIcons.create(
                                            a, MobileIcons.IC_CHEVRON_RIGHT, 13f, p.textTertiary);
                            row.addView(chev, new LinearLayout.LayoutParams(a.dp(13), a.dp(13)));

                            groupCard.addView(row, new LinearLayout.LayoutParams(-1, -2));
                        }
                        if (shown == 0) {
                            renderEmptyState(
                                    a,
                                    itemsBox,
                                    MobileIcons.IC_STAR,
                                    p.accent,
                                    "当天暂无追剧排期",
                                    "可以添加自己追的剧，或切换星期查看放送安排",
                                    null,
                                    null);
                        } else {
                            itemsBox.addView(groupCard, new LinearLayout.LayoutParams(-1, -2));
                        }
                    }
                };
        add.setOnClickListener(v -> editSchedule(a, "", selectedWeekday, dayLabels, renderDay));
        renderDay.run();
        Runnable fetch =
                () -> {
                    status.setText("正在获取本周放送排期…");
                    status.setEnabled(false);
                    TrackingRatingService.fetchFollowCalendarAsync(
                            a,
                            result -> {
                                if (!UiCompat.isAttached(itemsBox)) return;
                                entries.clear();
                                entries.addAll(result);
                                status.setText(
                                        result.isEmpty() ? "未取得在线排期 · 点击重试" : "本周在线排期 · 点击刷新");
                                status.setEnabled(true);
                                renderDay.run();
                            });
                };
        status.setOnClickListener(v -> fetch.run());
        fetch.run();
    }

    private static final String PREF_CALENDAR_POSTERS = "follow_calendar_posters_v1";
    private static final java.util.Map<String, String> CALENDAR_POSTER_MEM =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<String, String>(64, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                java.util.Map.Entry<String, String> eldest) {
                            return size() > 160;
                        }
                    });
    private static final java.util.Set<String> CALENDAR_POSTER_IN_FLIGHT =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private static String normalizeCalendarWorkKey(String title) {
        if (title == null) return "";
        return title.trim()
                .replaceAll("[《》【】\\[\\]()（）\\s·:：-]+", "")
                .toLowerCase(Locale.ROOT);
    }

    private static String findLocalPosterForTitle(MainActivity a, String rawTitle) {
        String key = normalizeCalendarWorkKey(rawTitle);
        if (key.isEmpty() || a == null || a.prefs == null) return "";
        String bestPartial = "";
        List<WatchHistory.Entry> hist =
                WatchHistory.read(a.prefs.getString(Prefs.WATCH_HISTORY, "[]"));
        for (int i = 0; i < hist.size(); i++) {
            WatchHistory.Entry e = hist.get(i);
            if (e == null || e.poster == null || e.poster.trim().isEmpty()) continue;
            String hk = normalizeCalendarWorkKey(e.title);
            if (hk.equals(key)) return e.poster.trim();
            if (bestPartial.isEmpty() && !hk.isEmpty() && (hk.contains(key) || key.contains(hk))) {
                bestPartial = e.poster.trim();
            }
        }
        List<Favorites.Entry> favs = Favorites.read(a.prefs.getString(Prefs.FAVORITES, "[]"));
        for (int i = 0; i < favs.size(); i++) {
            Favorites.Entry f = favs.get(i);
            if (f == null || f.poster == null || f.poster.trim().isEmpty()) continue;
            String fk = normalizeCalendarWorkKey(f.title);
            if (fk.equals(key)) return f.poster.trim();
            if (bestPartial.isEmpty() && !fk.isEmpty() && (fk.contains(key) || key.contains(fk))) {
                bestPartial = f.poster.trim();
            }
        }
        return bestPartial;
    }

    private static String readPersistedCalendarPoster(MainActivity a, String key) {
        if (a == null || a.privateMode || key.isEmpty()) return "";
        synchronized (CALENDAR_POSTER_MEM) {
            String mem = CALENDAR_POSTER_MEM.get(key);
            if (mem != null && !mem.isEmpty()) return mem;
            try {
                org.json.JSONObject obj =
                        new org.json.JSONObject(
                                a.mobilePrefs().getString(PREF_CALENDAR_POSTERS, "{}"));
                String url = obj.optString(key, "").trim();
                if (!url.isEmpty()) {
                    CALENDAR_POSTER_MEM.put(key, url);
                    return url;
                }
            } catch (Throwable ignored) {
            }
            return "";
        }
    }

    private static void persistCalendarPoster(MainActivity a, String key, String url) {
        if (a == null || a.privateMode || key.isEmpty() || url == null || url.trim().isEmpty()) {
            return;
        }
        String clean = url.trim();
        synchronized (CALENDAR_POSTER_MEM) {
            CALENDAR_POSTER_MEM.put(key, clean);
            try {
                org.json.JSONObject obj =
                        new org.json.JSONObject(
                                a.mobilePrefs().getString(PREF_CALENDAR_POSTERS, "{}"));
                obj.put(key, clean);
                a.mobilePrefs().edit().putString(PREF_CALENDAR_POSTERS, obj.toString()).apply();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String fetchRemoteCalendarPosterBlocking(MainActivity a, String rawTitle) {
        if (a == null || a.privateMode) return "";
        String q = rawTitle == null ? "" : rawTitle.trim();
        if (q.isEmpty()) return "";
        // 1. TMDB search (if allowed for artwork)
        if (a != null && !a.privateMode && TmdbService.isAllowedForArtwork(a)) {
            try {
                String enc = java.net.URLEncoder.encode(q, "UTF-8");
                org.json.JSONObject res =
                        TmdbService.studioJson(
                                a,
                                "/search/multi?language=zh-CN&include_adult=false&query=" + enc);
                org.json.JSONArray results = res == null ? null : res.optJSONArray("results");
                if (results != null) {
                    for (int i = 0; i < results.length(); i++) {
                        org.json.JSONObject r = results.optJSONObject(i);
                        if (r == null || "person".equalsIgnoreCase(r.optString("media_type", ""))) {
                            continue;
                        }
                        String pPath = r.optString("poster_path", "").trim();
                        if (!pPath.isEmpty()) {
                            return TmdbService.imageUrl(a, pPath, "w500");
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        // 2. Douban subject_suggest JSON endpoint (fast, covers Chinese drama & donghua)
        java.net.HttpURLConnection conn = null;
        try {
            String url =
                    "https://movie.douban.com/j/subject_suggest?q="
                            + java.net.URLEncoder.encode(q, "UTF-8");
            conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(4500);
            conn.setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/122.0 Mobile Safari/537.36");
            conn.setRequestProperty("Referer", "https://movie.douban.com/");
            if (conn.getResponseCode() == 200) {
                java.io.InputStream in = conn.getInputStream();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
                in.close();
                org.json.JSONArray arr = new org.json.JSONArray(bos.toString("UTF-8"));
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    String img = item.optString("img", "").trim();
                    if (!img.isEmpty()) {
                        return MobileCastAvatarService.upgradeToHdPhotoUrl(img, false);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
        // 3. Bangumi subject search fallback (great for Chinese 3D donghua like 大主宰/沧元图/斗罗大陆)
        java.net.HttpURLConnection bgmConn = null;
        try {
            String bgmUrl =
                    "https://api.bgm.tv/search/subject/"
                            + java.net.URLEncoder.encode(q, "UTF-8")
                            + "?type=2&responseGroup=small&max_results=3";
            bgmConn = (java.net.HttpURLConnection) new java.net.URL(bgmUrl).openConnection();
            bgmConn.setConnectTimeout(4500);
            bgmConn.setReadTimeout(4500);
            bgmConn.setRequestProperty("User-Agent", "MarcoMovie/AndroidMobile");
            bgmConn.setRequestProperty("Accept", "application/json");
            if (bgmConn.getResponseCode() == 200) {
                java.io.InputStream in = bgmConn.getInputStream();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
                in.close();
                org.json.JSONObject root = new org.json.JSONObject(bos.toString("UTF-8"));
                org.json.JSONArray list = root.optJSONArray("list");
                if (list != null) {
                    for (int i = 0; i < list.length(); i++) {
                        org.json.JSONObject item = list.optJSONObject(i);
                        org.json.JSONObject images =
                                item != null ? item.optJSONObject("images") : null;
                        if (images == null) continue;
                        String img =
                                images.optString(
                                                "large",
                                                images.optString(
                                                        "common", images.optString("medium", "")))
                                        .trim();
                        if (!img.isEmpty()) return img;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (bgmConn != null) {
                try {
                    bgmConn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
        return "";
    }

    private static void resolveCalendarEntryPosterAsync(
            final MainActivity a,
            final String rawTitle,
            final ImageView pic,
            final View placeholder) {
        final String key = normalizeCalendarWorkKey(rawTitle);
        if (a == null || pic == null || key.isEmpty()) return;
        pic.setTag(key);
        String cached = readPersistedCalendarPoster(a, key);
        if (cached.isEmpty()) {
            cached = findLocalPosterForTitle(a, rawTitle);
            if (!cached.isEmpty()) {
                persistCalendarPoster(a, key, cached);
            }
        }
        if (!cached.isEmpty()) {
            if (placeholder != null) placeholder.setVisibility(View.GONE);
            a.poster(cached, pic);
            return;
        }
        if (a.privateMode) return;
        if (!CALENDAR_POSTER_IN_FLIGHT.add(key)) return;
        a.artwork.execute(
                () -> {
                    try {
                        final String fetched = fetchRemoteCalendarPosterBlocking(a, rawTitle);
                        if (!fetched.isEmpty()) {
                            persistCalendarPoster(a, key, fetched);
                            a.ui.post(
                                    () -> {
                                        if (a.isFinishing() || !key.equals(pic.getTag())) return;
                                        if (placeholder != null) {
                                            placeholder.setVisibility(View.GONE);
                                        }
                                        a.poster(fetched, pic);
                                    });
                        }
                    } finally {
                        CALENDAR_POSTER_IN_FLIGHT.remove(key);
                    }
                });
    }

    private static org.json.JSONObject savedSchedule(MainActivity a) {
        try {
            return new org.json.JSONObject(a.mobilePrefs().getString("follow_weekly", "{}"));
        } catch (org.json.JSONException ignored) {
            return new org.json.JSONObject();
        }
    }

    private static void editSchedule(
            MainActivity a, String original, int day, String[] labels, Runnable refresh) {
        LinearLayout fields = a.vertical();
        fields.setPadding(a.dp(20), 0, a.dp(20), 0);
        android.widget.AutoCompleteTextView title = new android.widget.AutoCompleteTextView(a);
        title.setSingleLine(true);
        title.setHint("输入剧名或选择收藏");
        java.util.List<String> favorites = new java.util.ArrayList<>();
        for (Favorites.Entry entry : Favorites.read(a.prefs.getString(Prefs.FAVORITES, "[]")))
            favorites.add(entry.title);
        title.setAdapter(
                new android.widget.ArrayAdapter<>(
                        a, android.R.layout.simple_dropdown_item_1line, favorites));
        title.setOnClickListener(v -> title.showDropDown());
        title.setText(original, false);
        fields.addView(title);
        android.widget.Spinner days = new android.widget.Spinner(a);
        days.setAdapter(
                new android.widget.ArrayAdapter<>(
                        a, android.R.layout.simple_spinner_dropdown_item, labels));
        days.setSelection(day - 1);
        fields.addView(days);
        android.app.AlertDialog.Builder editor =
                new android.app.AlertDialog.Builder(a)
                        .setTitle(original.isEmpty() ? "添加每周追剧" : "编辑每周追剧")
                        .setView(fields)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("保存", null);
        if (!original.isEmpty())
            editor.setNeutralButton(
                    "移除",
                    (d, w) -> {
                        org.json.JSONObject saved = savedSchedule(a);
                        saved.remove(original);
                        a.mobilePrefs().edit().putString("follow_weekly", saved.toString()).apply();
                        refresh.run();
                    });
        android.app.AlertDialog dialog = editor.create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().getDecorView().setTag("app-dialog");
        }
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().getDecorView().setTag("app-dialog");
        }
        dialog.getButton(-1)
                .setOnClickListener(
                        v -> {
                            String value = title.getText().toString().trim();
                            if (value.isEmpty()) {
                                title.setError("请输入剧名");
                                return;
                            }
                            int next = days.getSelectedItemPosition() + 1;
                            org.json.JSONObject saved = savedSchedule(a);
                            if (!original.isEmpty()) saved.remove(original);
                            try {
                                saved.put(value, next);
                            } catch (org.json.JSONException e) {
                                return;
                            }
                            a.mobilePrefs()
                                    .edit()
                                    .putString("follow_weekly", saved.toString())
                                    .apply();
                            selectedWeekday = next;
                            dialog.dismiss();
                            refresh.run();
                        });
    }
}
