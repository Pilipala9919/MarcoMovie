package com.pilipala.marcomovie;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Redesigned Mobile Discovery Home (Day/Night {@link MobileTheme} + {@link MobileIcons} + {@link
 * MobileMotion}): - Mode 0 ({@code 片源界面}): Top borderless source/depot capsules + vector funnel
 * filter button (opening {@link MobileFilterSheet}), sticky borderless category pills, optional
 * hero banner, Continue Watching strip, 0-hit filter recovery CTA, and 3/5-column {@code 2:3}
 * poster wall. - Mode 1 ({@code 全球热门趋势}): Trending / Popular TV / Popular Movies / Top Rated
 * shelves with pure vector shelf badges; tapping any title immediately cross-searches active CMS
 * sources.
 */
final class MobileHomePage {
    private static String selectedCategoryId = "";
    private static String lastSiteKey = "";
    private static final Map<String, String> selectedFilters = new LinkedHashMap<>();

    static int sActiveHeroIndex = 0;
    static String sActiveHeroVideoId = "";
    private static int sPendingHeroIndex = -1;
    private static String sPendingHeroVideoId = "";
    private static java.lang.ref.WeakReference<ActiveHeroSession> sActiveHeroSession =
            new java.lang.ref.WeakReference<>(null);
    private static Cms.Site sQaFixtureSite = null;
    private static List<Cms.Video> sQaFixtureVideos = null;

    private interface InPlaceSiteSwitcher {
        boolean switchSite(Cms.Site nextSite);
    }

    private static final java.util.WeakHashMap<ViewGroup, Runnable> HISTORY_REFRESHERS =
            new java.util.WeakHashMap<>();
    private static final java.util.WeakHashMap<ViewGroup, InPlaceSiteSwitcher> SITE_SWITCHERS =
            new java.util.WeakHashMap<>();
    private static Runnable sActiveHomeGridReflower = null;

    private static int resolveHomeHorizontalPadPx(MainActivity a, MobileRootShell shell) {
        if (a == null) return 32;
        float density =
                a.getResources() != null && a.getResources().getDisplayMetrics() != null
                        ? Math.max(1f, a.getResources().getDisplayMetrics().density)
                        : 1f;
        int stageW =
                shell != null && shell.getContentStageWidthPx() > 0
                        ? shell.getContentStageWidthPx()
                        : a.windowWidth();
        float stageDp = Math.max(300f, stageW / density);
        return a.dp(MobileLargeScreenPolicy.curatedHorizontalPaddingDp(stageDp));
    }

    /**
     * Incrementally refreshes ONLY the Continue Watching strip inside a warm Home tab container
     * without tearing down or rebuilding the Hero billboard, curated shelves, or poster wall.
     */
    static boolean refreshHistoryStripIfAttached(ViewGroup container) {
        if (container == null || !UiCompat.isAttached(container)) return false;
        Runnable refresher = HISTORY_REFRESHERS.get(container);
        if (refresher == null) return false;
        refresher.run();
        return true;
    }

    /**
     * Switches the active VOD catalog site IN PLACE inside a mounted Home tab container so the
     * user's current scroll position stays anchored right where they are (never bouncing back to
     * the top of the page), while immediately updating the "片源片单" site badge and category bar.
     */
    static boolean switchSiteInPlaceIfAttached(ViewGroup container, Cms.Site nextSite) {
        if (container == null || nextSite == null || !UiCompat.isAttached(container)) {
            return false;
        }
        InPlaceSiteSwitcher switcher = SITE_SWITCHERS.get(container);
        return switcher != null && switcher.switchSite(nextSite);
    }

    static void setQaFixture(Cms.Site site, List<Cms.Video> videos) {
        sQaFixtureSite = site;
        sQaFixtureVideos = videos == null ? null : new ArrayList<>(videos);
    }

    static void clearQaFixture() {
        sQaFixtureSite = null;
        sQaFixtureVideos = null;
    }

    private static final class ActiveHeroSession {
        final MobileRootShell shell;
        final Cms.Site site;
        final List<Cms.Video> featuredList;
        final FrameLayout heroHolder;
        final HeroAtmosphereView heroAtmosphereView;
        final View historyWrap;
        final View curatedWrap;
        final Runnable onHeroHeightUpdated;
        MobilePostureLayout.Spec spec;
        MobilePostureLayout.HeroLayoutMode lastHomeMode;
        int lastHeroW;
        int lastHeroH;
        HeroPagerView pager;
        MobileArtisticTitleView[] slideTitles;
        MobileImmersiveBackdropView[] slideBackdrops;
        View[] slidePlayViews;
        Runnable scrollAtmoUpdater;
        float scrollTransitionProgress;
        int currentIndex;

        ActiveHeroSession(
                MobileRootShell shell,
                Cms.Site site,
                List<Cms.Video> featuredList,
                FrameLayout heroHolder,
                HeroAtmosphereView heroAtmosphereView,
                View historyWrap,
                View curatedWrap,
                Runnable onHeroHeightUpdated) {
            this.shell = shell;
            this.site = site;
            this.featuredList = new ArrayList<>(featuredList);
            this.heroHolder = heroHolder;
            this.heroAtmosphereView = heroAtmosphereView;
            this.historyWrap = historyWrap;
            this.curatedWrap = curatedWrap;
            this.onHeroHeightUpdated = onHeroHeightUpdated;
        }
    }

    static int getActiveHeroIndex() {
        ActiveHeroSession sess = sActiveHeroSession.get();
        if (sess != null && sess.pager != null) {
            return sess.pager.currentPage();
        }
        return sActiveHeroIndex;
    }

    static String getActiveHeroVideoId() {
        ActiveHeroSession sess = sActiveHeroSession.get();
        if (sess != null && !sess.featuredList.isEmpty()) {
            int idx = sess.pager != null ? sess.pager.currentPage() : sess.currentIndex;
            if (idx >= 0 && idx < sess.featuredList.size()) {
                Cms.Video v = sess.featuredList.get(idx);
                if (v != null && v.id != null) return v.id;
            }
        }
        return sActiveHeroVideoId == null ? "" : sActiveHeroVideoId;
    }

    static MobilePostureLayout.Spec getActiveHomeSpec() {
        ActiveHeroSession sess = sActiveHeroSession.get();
        return sess != null ? sess.spec : null;
    }

    static MobileArtisticTitleView getActiveTitleView() {
        ActiveHeroSession sess = sActiveHeroSession.get();
        if (sess == null || sess.slideTitles == null || sess.slideTitles.length == 0) return null;
        int idx = Math.max(0, Math.min(sess.slideTitles.length - 1, getActiveHeroIndex()));
        return sess.slideTitles[idx];
    }

    static MobileImmersiveBackdropView getActiveBackdropView() {
        ActiveHeroSession sess = sActiveHeroSession.get();
        if (sess == null || sess.slideBackdrops == null || sess.slideBackdrops.length == 0) {
            return null;
        }
        int idx = Math.max(0, Math.min(sess.slideBackdrops.length - 1, getActiveHeroIndex()));
        return sess.slideBackdrops[idx];
    }

    static View getActivePrimaryPlayView() {
        ActiveHeroSession sess = sActiveHeroSession.get();
        if (sess == null || sess.slidePlayViews == null || sess.slidePlayViews.length == 0) {
            return null;
        }
        int idx = Math.max(0, Math.min(sess.slidePlayViews.length - 1, getActiveHeroIndex()));
        return sess.slidePlayViews[idx];
    }

    /**
     * Returns {@code true} when screen coordinate {@code (rawX, rawY)} falls inside the visible
     * Home immersive Hero billboard so horizontal tab swipe yields exclusively to the Hero pager.
     */
    static boolean isPointInsideHeroBillboard(float rawX, float rawY) {
        ActiveHeroSession sess = sActiveHeroSession.get();
        if (sess == null
                || sess.heroHolder == null
                || sess.heroHolder.getVisibility() != View.VISIBLE
                || !UiCompat.isAttached(sess.heroHolder)) {
            return false;
        }
        int w = sess.heroHolder.getWidth();
        int h = sess.heroHolder.getHeight();
        if (w <= 0 || h <= 0) return false;
        int[] loc = new int[2];
        sess.heroHolder.getLocationOnScreen(loc);
        return rawX >= loc[0] && rawX <= (loc[0] + w) && rawY >= loc[1] && rawY <= (loc[1] + h);
    }

    static int resolveRestoredHeroIndex(
            List<Cms.Video> featuredList, String pendingVideoId, int pendingIndex) {
        if (featuredList == null || featuredList.isEmpty()) return 0;
        if (pendingVideoId != null && !pendingVideoId.isEmpty()) {
            for (int i = 0; i < featuredList.size(); i++) {
                Cms.Video v = featuredList.get(i);
                if (v != null && pendingVideoId.equals(v.id)) {
                    return i;
                }
            }
        }
        if (pendingIndex >= 0 && pendingIndex < featuredList.size()) {
            return pendingIndex;
        }
        return 0;
    }

    static void captureHeroStateForRelayout() {
        sPendingHeroIndex = getActiveHeroIndex();
        sPendingHeroVideoId = getActiveHeroVideoId();
        sActiveHeroIndex = Math.max(0, sPendingHeroIndex);
        sActiveHeroVideoId = sPendingHeroVideoId;
    }

    static void clearHeroRelayoutState() {
        sActiveHeroIndex = 0;
        sActiveHeroVideoId = "";
        sPendingHeroIndex = -1;
        sPendingHeroVideoId = "";
        sActiveHeroSession = new java.lang.ref.WeakReference<>(null);
    }

    static MobilePostureLayout.Spec computeHomePostureSpec(MobileRootShell shell) {
        MainActivity a = shell != null ? shell.a : null;
        int railL = shell != null ? shell.getSideRailLeftPx() : 0;
        int railR = shell != null ? shell.getSideRailRightPx() : 0;
        int dockT = shell != null ? shell.getTopDockClearancePx() : 0;
        int dockB = shell != null ? shell.getBottomDockClearancePx() : 0;
        if (a != null && a.windowTracker != null) {
            return a.windowTracker.computeSpec(railL, railR, dockT, dockB);
        }
        float density = 1f;
        float fontScale = 1f;
        int w = 1080;
        int h = 2400;
        int topInset = 0;
        int botInset = 0;
        boolean reduced = false;
        if (a != null) {
            try {
                if (a.getResources() != null && a.getResources().getDisplayMetrics() != null) {
                    density = Math.max(1f, a.getResources().getDisplayMetrics().density);
                }
                if (a.getResources() != null && a.getResources().getConfiguration() != null) {
                    fontScale = Math.max(0.75f, a.getResources().getConfiguration().fontScale);
                }
            } catch (Throwable ignored) {
            }
            w = Math.max(1, a.windowWidth());
            h = Math.max(1, a.windowHeight());
            topInset = Math.max(0, a.statusBarHeight());
            botInset = Math.max(0, a.navigationBarHeight());
            reduced = MobileMotion.isReduced(a);
        }
        MobileWindowState.WindowSnapshot snap =
                new MobileWindowState.WindowSnapshot(
                        w,
                        h,
                        density,
                        fontScale,
                        new MobileWindowState.InsetsPx(0, topInset, 0, botInset),
                        MobileWindowState.InsetsPx.EMPTY,
                        null,
                        MobileWindowState.FoldFeatureInfo.NONE,
                        false,
                        reduced);
        return MobilePostureLayout.compute(snap, railL, railR, dockT, dockB);
    }

    static int resolveHeroBillboardHeightPx(MainActivity a, MobilePostureLayout.Spec spec) {
        if (spec == null) {
            return computeImmersiveHeroHeightPx(a.windowHeight(), a.dp(488), a.dp(660));
        }
        if (spec.homeMode == MobilePostureLayout.HeroLayoutMode.TABLETOP_TOP_MEDIA_BOTTOM_DECK) {
            int topArtH =
                    spec.hingeRectPx != null && spec.hingeRectPx.top > 0
                            ? spec.hingeRectPx.top
                            : Math.max(a.dp(180), spec.homeHeroHeightPx);
            int hingeH =
                    spec.hingeRectPx != null && spec.hingeRectPx.height() > 0
                            ? spec.hingeRectPx.height()
                            : a.dp(16);
            int botDeckH =
                    spec.secondaryPanePx != null && spec.secondaryPanePx.height() > 0
                            ? spec.secondaryPanePx.height()
                            : a.dp(200);
            return Math.max(a.dp(320), topArtH + hingeH + botDeckH);
        }
        return Math.max(a.dp(200), spec.homeHeroHeightPx);
    }

    static int resolveHomeStageWidthPx(MobileRootShell shell, MobilePostureLayout.Spec spec) {
        MainActivity a = shell != null ? shell.a : null;
        int minW = a != null ? a.dp(240) : 240;
        int sideRailPx =
                shell != null ? (shell.getSideRailLeftPx() + shell.getSideRailRightPx()) : 0;
        if (spec != null && spec.windowWidthPx > 0) {
            int fullStageW = Math.max(minW, spec.windowWidthPx - sideRailPx);
            if (isSplitTwoColumnHeroMode(spec)
                    || spec.homeMode
                            == MobilePostureLayout.HeroLayoutMode.TABLETOP_TOP_MEDIA_BOTTOM_DECK) {
                return fullStageW;
            }
            return spec.homeHeroWidthPx > 0 ? Math.max(minW, spec.homeHeroWidthPx) : fullStageW;
        }
        int fallbackW = a != null ? a.windowWidth() - sideRailPx : 1080;
        return Math.max(minW, fallbackW);
    }

    /**
     * Pure-JVM hysteresis check for hero-to-content status-bar/header polarity switching. Keeps a
     * deadband between {@code 38%} and {@code 46%} of hero height so small scroll jitter around the
     * threshold never flips polarity repeatedly.
     */
    static boolean computeHeroHeaderOverState(
            int scrollY, int heroHeightPx, Boolean previousOverHero) {
        int safeH = Math.max(1, heroHeightPx);
        if (previousOverHero == null) {
            return scrollY < Math.round(safeH * 0.44f);
        }
        if (previousOverHero) {
            return scrollY < Math.round(safeH * 0.46f);
        }
        return scrollY < Math.round(safeH * 0.38f);
    }

    /**
     * Pure-JVM guard preventing transient DecorView/WindowInsets callbacks from tearing down and
     * rebuilding the home Hero billboard mid-scroll when layout mode and dimensions did not change.
     */
    static boolean shouldRebuildHeroForPosture(
            MobilePostureLayout.HeroLayoutMode prevMode,
            int prevHeroW,
            int prevHeroH,
            MobilePostureLayout.HeroLayoutMode nextMode,
            int nextHeroW,
            int nextHeroH) {
        if (prevMode != nextMode) return true;
        if (prevHeroW <= 0 || prevHeroH <= 0) return true;
        return Math.abs(prevHeroW - nextHeroW) > 2 || Math.abs(prevHeroH - nextHeroH) > 2;
    }

    static void relayoutForCurrentPosture(MainActivity a) {
        if (a == null || a.isFinishing()) return;
        ActiveHeroSession sess = sActiveHeroSession.get();
        if (sess == null
                || sess.shell == null
                || sess.shell.a != a
                || sess.heroHolder == null
                || !UiCompat.isAttached(sess.heroHolder)
                || sess.featuredList.isEmpty()) {
            return;
        }
        MobilePostureLayout.Spec spec = computeHomePostureSpec(sess.shell);
        int heroH = resolveHeroBillboardHeightPx(a, spec);
        int holderW = sess.heroHolder.getWidth();
        int stageW = resolveHomeStageWidthPx(sess.shell, spec);
        int heroW =
                stageW > 0
                        ? stageW
                        : (holderW > 0 ? holderW : Math.max(a.dp(240), a.windowWidth()));
        MobilePostureLayout.HeroLayoutMode nextMode = spec != null ? spec.homeMode : null;
        boolean heroNeedsRebuild =
                shouldRebuildHeroForPosture(
                        sess.lastHomeMode, sess.lastHeroW, sess.lastHeroH, nextMode, heroW, heroH);
        if (heroNeedsRebuild) {
            captureHeroStateForRelayout();
            ImageLoader.detachImageViews(sess.heroHolder);
            sess.heroHolder.removeAllViews();
            buildImmersiveHeroBillboard(
                    sess.shell,
                    sess.site,
                    sess.featuredList,
                    sess.heroHolder,
                    sess.heroAtmosphereView,
                    sess.historyWrap,
                    sess.curatedWrap,
                    heroW,
                    heroH,
                    sess.onHeroHeightUpdated);
            if (sess.onHeroHeightUpdated != null) {
                sess.onHeroHeightUpdated.run();
            }
        } else {
            sess.spec = spec;
        }
        if (sess.curatedWrap instanceof LinearLayout
                && sess.curatedWrap.getVisibility() == View.VISIBLE) {
            List<String> enabledCurated = MobileHomeSections.visibleCuratedIds(a);
            if (!enabledCurated.isEmpty()) {
                boolean hasUserSources =
                        a.config != null && a.config.sites != null && !a.config.sites.isEmpty();
                boolean curatedOverHero =
                        sess.heroHolder.getChildCount() > 0
                                && (sess.historyWrap == null
                                        || sess.historyWrap.getVisibility() != View.VISIBLE);
                MobileCuratedSection.renderInto(
                        a,
                        (LinearLayout) sess.curatedWrap,
                        hasUserSources,
                        curatedOverHero,
                        enabledCurated,
                        sess.shell.getContentStageWidthPx());
                if (curatedOverHero) {
                    Object liveAtmoObj = sess.heroHolder.getTag();
                    if (liveAtmoObj instanceof Integer) {
                        MobileTheme.Palette hp = MobileTheme.of(a);
                        boolean lightInk = useLightInkForHeroAtmo((Integer) liveAtmoObj, hp.isDark);
                        MobileCuratedSection.applyFirstHeaderInk(
                                sess.curatedWrap, hp, true, lightInk);
                    }
                }
            }
        }
        Runnable gridReflower = sActiveHomeGridReflower;
        if (gridReflower != null) {
            gridReflower.run();
        }
    }

    interface LoadingMarkerStore {
        void writeMarker(String siteKey);
    }

    /**
     * Request-owned loading-site crash guard: ensures an older slow request finishing after a newer
     * request started can never clear the newer request's marker, and normal backgrounding clears
     * the marker cleanly so OS process reclaim is never misclassified as a crash.
     */
    static final class LoadingSiteGuard {
        private final AtomicLong seq = new AtomicLong(0L);
        private final Object lock = new Object();
        private long activeToken = 0L;
        private String activeSite = "";
        private Thread activeThread = null;

        long acquire(LoadingMarkerStore store, String siteKey) {
            String clean = siteKey == null ? "" : siteKey;
            synchronized (lock) {
                long token = seq.incrementAndGet();
                activeToken = token;
                activeSite = clean;
                activeThread = Thread.currentThread();
                MainActivity.registerActiveSourceLoadThread(activeThread, token, clean);
                if (store != null) {
                    store.writeMarker(clean);
                }
                return token;
            }
        }

        boolean releaseIfOwner(LoadingMarkerStore store, long token) {
            MainActivity.unregisterActiveSourceLoadThread(Thread.currentThread(), token);
            synchronized (lock) {
                if (token <= 0L || activeToken != token) {
                    return false;
                }
                MainActivity.unregisterActiveSourceLoadThread(activeThread, token);
                activeToken = 0L;
                activeSite = "";
                activeThread = null;
                if (store != null) {
                    store.writeMarker("");
                }
                return true;
            }
        }

        void clearOnNormalStop(LoadingMarkerStore store) {
            synchronized (lock) {
                MainActivity.unregisterActiveSourceLoadThread(activeThread, activeToken);
                activeToken = 0L;
                activeSite = "";
                activeThread = null;
                if (store != null) {
                    store.writeMarker("");
                }
            }
        }

        String activeSiteForTest() {
            synchronized (lock) {
                return activeSite;
            }
        }
    }

    private static final LoadingSiteGuard LOADING_GUARD = new LoadingSiteGuard();

    private MobileHomePage() {}

    static boolean isBenignLoadCancellation(Throwable e, boolean finishing, boolean superseded) {
        if (finishing || superseded) return true;
        boolean threadInterrupted = Thread.currentThread().isInterrupted();
        Throwable cur = e;
        for (int depth = 0; cur != null && depth < 12; depth++) {
            if (cur instanceof InterruptedException) return true;
            if (cur instanceof java.io.InterruptedIOException) {
                if (!(cur instanceof java.net.SocketTimeoutException) || threadInterrupted) {
                    return true;
                }
            }
            if (cur.getCause() == cur) break;
            cur = cur.getCause();
        }
        return false;
    }

    private static void commitLoadingSite(MainActivity a, String siteKey) {
        if (a == null || a.prefs == null) return;
        a.prefs.edit().putString(Prefs.LOADING_SITE, siteKey == null ? "" : siteKey).commit();
    }

    private static void applyClearLoadingSite(MainActivity a) {
        if (a == null || a.prefs == null) return;
        a.prefs.edit().putString(Prefs.LOADING_SITE, "").apply();
    }

    static void clearLoadingSiteOnNormalStop(MainActivity a) {
        LOADING_GUARD.clearOnNormalStop(key -> applyClearLoadingSite(a));
    }

    static boolean hasAnyPoster(List<Cms.Video> videos) {
        if (videos == null || videos.isEmpty()) return false;
        for (Cms.Video v : videos) {
            if (v != null && v.poster != null && !v.poster.trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    static final class ResolvedHomeListing {
        final Cms.Listing listing;
        final String effectiveCategoryId;
        final boolean fromFirstCategoryFallback;

        ResolvedHomeListing(
                Cms.Listing listing,
                String effectiveCategoryId,
                boolean fromFirstCategoryFallback) {
            this.listing = listing == null ? new Cms.Listing() : listing;
            this.effectiveCategoryId = effectiveCategoryId == null ? "" : effectiveCategoryId;
            this.fromFirstCategoryFallback = fromFirstCategoryFallback;
        }
    }

    /**
     * Resolves initial home listings for both XML/JSON CMS and script sources. Standard Apple CMS
     * v10 {@code ?ac=list} omits {@code vod_pic}; when the home response contains videos without
     * any poster URL, enriches via {@link SourceEngine#homeVideos()} ({@code ?ac=detail&pg=1}) or
     * the first category before falling back to the posterless list.
     */
    private static boolean isWoggFamilyCatalogSite(Cms.Site site) {
        if (site == null || PanSearchSupport.isPanSearchSite(site)) return false;
        String merged =
                ((site.name == null ? "" : site.name) + " " + (site.api == null ? "" : site.api))
                        .toLowerCase(Locale.ROOT);
        return merged.contains("wogg")
                || merged.contains("wobg")
                || merged.contains("mogg")
                || merged.contains("muou")
                || merged.contains("wanou")
                || merged.contains("玩偶")
                || merged.contains("木偶")
                || merged.contains("蜡笔")
                || merged.contains("labi")
                || merged.contains("欧歌")
                || merged.contains("ouge")
                || merged.contains("多多")
                || merged.contains("duoduo")
                || merged.contains("虎斑")
                || merged.contains("huban")
                || merged.contains("至臻")
                || merged.contains("zhizhen")
                || merged.contains("二小")
                || merged.contains("erxiao")
                || merged.contains("mihdr");
    }

    static Cms.Listing resolveHomeListing(
            SourceEngine eng, String homeRaw, List<Cms.Category> parsedCats) throws Exception {
        return resolveHomeListingWithOrigin(eng, null, homeRaw, parsedCats).listing;
    }

    static ResolvedHomeListing resolveHomeListingWithOrigin(
            SourceEngine eng, String homeRaw, List<Cms.Category> parsedCats) throws Exception {
        return resolveHomeListingWithOrigin(eng, null, homeRaw, parsedCats);
    }

    static ResolvedHomeListing resolveHomeListingWithOrigin(
            SourceEngine eng, Cms.Site site, String homeRaw, List<Cms.Category> parsedCats)
            throws Exception {
        Cms.Listing cand = HomeScreen.parseHomeListing(homeRaw);
        boolean hasPosters = hasAnyPoster(cand.videos);
        String effectiveCatId = "";
        boolean fromFirstCat = false;
        Throwable homeVideosError = null;
        boolean categoryAttempted = false;
        boolean categorySucceeded = false;
        Throwable categoryError = null;
        boolean isCfgSite = site != null && SourceController.isConfigOrNetdiskSite(site);
        if (cand.videos.isEmpty() || (!isCfgSite && !hasPosters)) {
            try {
                Cms.Listing enriched = Cms.listing(eng.homeVideos());
                if (!enriched.videos.isEmpty()
                        && (cand.videos.isEmpty() || isCfgSite || hasAnyPoster(enriched.videos))) {
                    cand = enriched;
                    hasPosters = hasAnyPoster(cand.videos);
                }
            } catch (Throwable err) {
                homeVideosError = err;
            }
        }
        if ((cand.videos.isEmpty() || (!isCfgSite && !hasPosters))
                && parsedCats != null
                && !parsedCats.isEmpty()) {
            categoryAttempted = true;
            try {
                String firstCatId = parsedCats.get(0).id;
                Cms.Listing byCat = Cms.listing(eng.category(firstCatId, 1));
                categorySucceeded = true;
                if (!byCat.videos.isEmpty()
                        && (cand.videos.isEmpty() || isCfgSite || hasAnyPoster(byCat.videos))) {
                    cand = byCat;
                    effectiveCatId = firstCatId == null ? "" : firstCatId;
                    fromFirstCat = !effectiveCatId.isEmpty();
                }
            } catch (Throwable err) {
                categoryError = err;
            }
        }
        if (cand.videos.isEmpty()
                && (parsedCats == null || parsedCats.isEmpty())
                && (site == null || !PanSearchSupport.isPanSearchSite(site))
                && (site == null || !SourceController.isConfigOrNetdiskSite(site))) {
            categoryAttempted = true;
            try {
                Cms.Listing byDefaultCat = Cms.listing(eng.category("1", 1));
                categorySucceeded = true;
                if (!byDefaultCat.videos.isEmpty()) {
                    cand = byDefaultCat;
                    effectiveCatId = "1";
                    fromFirstCat = true;
                    if (parsedCats != null && isWoggFamilyCatalogSite(site)) {
                        String[][] defaultTabs = {
                            {"1", "电影"},
                            {"2", "剧集"},
                            {"3", "动漫"},
                            {"4", "综艺"}
                        };
                        for (String[] pair : defaultTabs) {
                            Cms.Category c = new Cms.Category();
                            c.id = pair[0];
                            c.name = pair[1];
                            parsedCats.add(c);
                        }
                    }
                }
            } catch (Throwable err) {
                categoryError = err;
            }
        }
        if (cand.videos.isEmpty()) {
            boolean placeholderCatsOnly =
                    parsedCats != null
                            && !parsedCats.isEmpty()
                            && PanSearchSupport.areAllPlaceholderCategories(parsedCats);
            boolean panSearchEmpty =
                    site != null
                            && PanSearchSupport.isPanSearchSite(site)
                            && (parsedCats == null || parsedCats.isEmpty() || placeholderCatsOnly);
            Throwable primaryError =
                    categoryAttempted
                            ? (!categorySucceeded ? categoryError : null)
                            : homeVideosError;
            if (primaryError != null && !placeholderCatsOnly && !panSearchEmpty) {
                if (primaryError instanceof Exception) {
                    throw (Exception) primaryError;
                }
                throw new IOException(
                        primaryError.getMessage() != null ? primaryError.getMessage() : "列表读取失败",
                        primaryError);
            }
        }
        return new ResolvedHomeListing(cand, effectiveCatId, fromFirstCat);
    }

    /**
     * Interactive in-site search workbench rendered on Mobile when a search-only pan-search site
     * (e.g. 盘搜 / 剧搜 / 聚搜) has no static home feed.
     */
    static View buildInSitePanSearchCard(
            final MainActivity a, final Cms.Site site, final MobileRootShell shell) {
        MobileTheme.Palette p = MobileTheme.of(a);
        LinearLayout card = a.vertical();
        card.setTag("pan-search-workbench");
        card.setBackground(MobileTheme.cardBg(a, 18));
        card.setPadding(a.dp(18), a.dp(18), a.dp(18), a.dp(18));
        if (!p.isDark) UiCompat.setElevation(card, a.dp(2f));

        TextView title = a.text("网盘搜索源 · " + (site != null ? site.name : ""), 16f, p.textPrimary);
        title.setTypeface(null, Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(title);

        TextView sub = a.text("该片源不展示固定首页片单，直接输入片名即可在此源内检索网盘资源并播放。", 12.5f, p.textSecondary);
        sub.setPadding(0, a.dp(6), 0, a.dp(14));
        card.addView(sub);

        LinearLayout inputRow = a.row();
        inputRow.setGravity(Gravity.CENTER_VERTICAL);

        final EditText input = new EditText(a);
        input.setTag("pan-search-input");
        input.setHint("输入片名或首字母（如 qyn、lldq）…");
        input.setHintTextColor(p.textTertiary);
        input.setTextColor(p.textPrimary);
        input.setTextSize(14f);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setBackground(MobileTheme.subtleBg(a, 12));
        input.setPadding(a.dp(14), a.dp(11), a.dp(14), a.dp(11));
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(0, -2, 1f);
        inLp.rightMargin = a.dp(8);
        inputRow.addView(input, inLp);

        final HorizontalScrollView panSuggestScroll = new HorizontalScrollView(a);
        panSuggestScroll.setTag("pan-search-suggest-strip");
        panSuggestScroll.setHorizontalScrollBarEnabled(false);
        panSuggestScroll.setVisibility(View.GONE);
        final LinearLayout panSuggestRow = a.row();
        panSuggestRow.setGravity(Gravity.CENTER_VERTICAL);
        panSuggestScroll.addView(panSuggestRow);

        final java.util.concurrent.atomic.AtomicInteger panSugSeq =
                new java.util.concurrent.atomic.AtomicInteger(0);
        final Runnable[] panPendingOnline = {null};
        final boolean[] suppressPanWatcher = {false};

        final PanStringAction launchWithTitle =
                resolvedKw -> {
                    String kw = resolvedKw == null ? "" : resolvedKw.trim();
                    if (kw.isEmpty()) {
                        a.toast("请输入要搜索的片名");
                        input.requestFocus();
                        return;
                    }
                    panSugSeq.incrementAndGet();
                    if (panPendingOnline[0] != null) {
                        a.ui.removeCallbacks(panPendingOnline[0]);
                        panPendingOnline[0] = null;
                    }
                    panSuggestScroll.setVisibility(View.GONE);
                    a.open(
                            new MainActivity.Screen(
                                    () ->
                                            CatalogScreen.videos(
                                                    a,
                                                    site,
                                                    "",
                                                    (site != null ? site.name : "站内搜索")
                                                            + " · "
                                                            + kw,
                                                    1,
                                                    kw)),
                            true);
                };

        final Runnable launchSearch =
                () -> {
                    String rawKw = input.getText() == null ? "" : input.getText().toString().trim();
                    if (rawKw.isEmpty()) {
                        a.toast("请输入要搜索的片名");
                        input.requestFocus();
                        return;
                    }
                    String resolved =
                            MobileSearchPage.resolveExplicitSubmitSync(
                                    rawKw,
                                    false,
                                    a.privateMode,
                                    a.phonetic,
                                    java.util.Collections.<String>emptyList());
                    launchWithTitle.accept(resolved.isEmpty() ? rawKw : resolved);
                };

        final PanTitleListAction renderPanSuggestions =
                list -> {
                    panSuggestRow.removeAllViews();
                    if (list == null || list.isEmpty()) {
                        panSuggestScroll.setVisibility(View.GONE);
                        return;
                    }
                    int cap = Math.min(8, list.size());
                    for (int i = 0; i < cap; i++) {
                        final String sugTitle = list.get(i);
                        TextView sugChip = a.text(sugTitle, 12.5f, p.accent);
                        sugChip.setTag("pan-search-suggest-item:" + sugTitle);
                        sugChip.setTypeface(null, Typeface.BOLD);
                        sugChip.setSingleLine(true);
                        sugChip.setPadding(a.dp(11), a.dp(6), a.dp(11), a.dp(6));
                        sugChip.setBackground(
                                a.bg(MobileTheme.withAlpha(p.accent, p.isDark ? 0x26 : 0x16), 999));
                        MobileMotion.bindPress(sugChip, 0.94f);
                        sugChip.setOnClickListener(
                                v -> {
                                    suppressPanWatcher[0] = true;
                                    try {
                                        input.clearComposingText();
                                        input.setText(sugTitle);
                                        input.setSelection(sugTitle.length());
                                    } finally {
                                        suppressPanWatcher[0] = false;
                                    }
                                    launchWithTitle.accept(sugTitle);
                                });
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
                        slp.rightMargin = a.dp(8);
                        panSuggestRow.addView(sugChip, slp);
                    }
                    panSuggestScroll.setVisibility(View.VISIBLE);
                    panSuggestScroll.scrollTo(0, 0);
                };

        input.addTextChangedListener(
                new android.text.TextWatcher() {
                    @Override
                    public void beforeTextChanged(
                            CharSequence s, int start, int count, int after) {}

                    @Override
                    public void onTextChanged(CharSequence s, int start, int before, int count) {}

                    @Override
                    public void afterTextChanged(android.text.Editable s) {
                        if (suppressPanWatcher[0]) return;
                        final String clean =
                                MobileSearchPage.sanitizeSuggestInput(
                                        s == null ? "" : s.toString());
                        final int ticket = panSugSeq.incrementAndGet();
                        if (panPendingOnline[0] != null) {
                            a.ui.removeCallbacks(panPendingOnline[0]);
                            panPendingOnline[0] = null;
                        }
                        if (clean.isEmpty() || clean.length() > 36) {
                            panSuggestScroll.setVisibility(View.GONE);
                            return;
                        }
                        final boolean isPrivate = a.privateMode;
                        final boolean pinyinMode = MobileOnlineSuggest.isPinyinLikeQuery(clean);
                        try {
                            a.phoneticWork.execute(
                                    () -> {
                                        PhoneticSearchIndex idx = a.phonetic;
                                        List<String> local =
                                                idx == null
                                                        ? java.util.Collections.<String>emptyList()
                                                        : idx.suggestTitles(clean, 8, pinyinMode);
                                        MobileOnlineSuggest.Result cached =
                                                isPrivate
                                                        ? MobileOnlineSuggest.Result.EMPTY
                                                        : MobileOnlineSuggest.peekCachedDetailed(
                                                                clean, false);
                                        final List<String> initial =
                                                cached.isEmpty()
                                                        ? local
                                                        : MobileOnlineSuggest
                                                                .mergeDetailedSuggestions(
                                                                        cached, local, clean, idx,
                                                                        8);
                                        a.ui.post(
                                                () -> {
                                                    if (a.isFinishing()
                                                            || ticket != panSugSeq.get()) return;
                                                    renderPanSuggestions.accept(initial);
                                                    if (cached.isEmpty() && !a.privateMode) {
                                                        Runnable onlineTask =
                                                                () -> {
                                                                    panPendingOnline[0] = null;
                                                                    if (a.privateMode
                                                                            || a.isFinishing()
                                                                            || ticket
                                                                                    != panSugSeq
                                                                                            .get()) {
                                                                        return;
                                                                    }
                                                                    try {
                                                                        MobileOnlineSuggest.submit(
                                                                                () -> {
                                                                                    MobileOnlineSuggest
                                                                                                    .Result
                                                                                            online =
                                                                                                    MobileOnlineSuggest
                                                                                                            .fetchDetailed(
                                                                                                                    clean,
                                                                                                                    false,
                                                                                                                    idx,
                                                                                                                    8);
                                                                                    if (online
                                                                                            .isEmpty()) {
                                                                                        return;
                                                                                    }
                                                                                    final List<
                                                                                                    String>
                                                                                            merged =
                                                                                                    MobileOnlineSuggest
                                                                                                            .mergeDetailedSuggestions(
                                                                                                                    online,
                                                                                                                    local,
                                                                                                                    clean,
                                                                                                                    idx,
                                                                                                                    8);
                                                                                    a.ui.post(
                                                                                            () -> {
                                                                                                if (a.privateMode
                                                                                                        || a
                                                                                                                .isFinishing()
                                                                                                        || ticket
                                                                                                                != panSugSeq
                                                                                                                        .get()) {
                                                                                                    return;
                                                                                                }
                                                                                                renderPanSuggestions
                                                                                                        .accept(
                                                                                                                merged);
                                                                                            });
                                                                                });
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                };
                                                        panPendingOnline[0] = onlineTask;
                                                        a.ui.postDelayed(onlineTask, 150L);
                                                    }
                                                });
                                    });
                        } catch (Exception ignored) {
                        }
                    }
                });

        input.setOnEditorActionListener(
                (v, actionId, event) -> {
                    if (actionId == EditorInfo.IME_ACTION_SEARCH
                            || actionId == EditorInfo.IME_ACTION_DONE
                            || (event != null
                                    && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                        launchSearch.run();
                        return true;
                    }
                    return false;
                });

        TextView goBtn = a.text("站内搜索", 13.5f, p.accentOnFill);
        goBtn.setTag("pan-search-submit");
        goBtn.setTypeface(null, Typeface.BOLD);
        goBtn.setGravity(Gravity.CENTER);
        goBtn.setBackground(MobileTheme.accentPillBg(a, 12));
        goBtn.setPadding(a.dp(16), a.dp(11), a.dp(16), a.dp(11));
        MobileMotion.bindPress(goBtn, 0.94f);
        goBtn.setOnClickListener(v -> launchSearch.run());
        inputRow.addView(goBtn, new LinearLayout.LayoutParams(-2, -2));
        card.addView(inputRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams psLp = new LinearLayout.LayoutParams(-1, -2);
        psLp.topMargin = a.dp(10);
        card.addView(panSuggestScroll, psLp);

        TextView chipHint = a.text("快速搜片", 12f, p.textTertiary);
        chipHint.setPadding(0, a.dp(14), 0, a.dp(8));
        card.addView(chipHint);

        List<String> suggestions = new ArrayList<>();
        try {
            if (!a.privateMode && a.prefs != null) {
                org.json.JSONArray arr =
                        new org.json.JSONArray(
                                a.prefs.getString(Prefs.GLOBAL_SEARCH_HISTORY, "[]"));
                for (int i = 0; i < arr.length() && suggestions.size() < 4; i++) {
                    String r = arr.optString(i, "").trim();
                    if (!r.isEmpty() && !suggestions.contains(r)) {
                        suggestions.add(r);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        for (String s : PanSearchSupport.defaultSearchSuggestions()) {
            if (!suggestions.contains(s)) suggestions.add(s);
            if (suggestions.size() >= 6) break;
        }

        LinearLayout chipRow = null;
        for (int i = 0; i < suggestions.size(); i++) {
            if (i % 3 == 0) {
                chipRow = a.row();
                LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(-1, -2);
                crLp.bottomMargin = a.dp(8);
                card.addView(chipRow, crLp);
            }
            final String term = suggestions.get(i);
            TextView chip = a.text(term, 12.5f, p.textPrimary);
            chip.setSingleLine(true);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setGravity(Gravity.CENTER);
            chip.setBackground(MobileTheme.pillBg(a, false, 999));
            chip.setPadding(a.dp(10), a.dp(7), a.dp(10), a.dp(7));
            MobileMotion.bindPress(chip, 0.95f);
            chip.setOnClickListener(
                    v -> {
                        input.setText(term);
                        launchSearch.run();
                    });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i % 3 < 2) clp.rightMargin = a.dp(8);
            chipRow.addView(chip, clp);
        }
        if (chipRow != null && suggestions.size() % 3 != 0) {
            for (int k = suggestions.size() % 3; k < 3; k++) {
                LinearLayout.LayoutParams blank = new LinearLayout.LayoutParams(0, 1, 1f);
                if (k < 2) blank.rightMargin = a.dp(8);
                chipRow.addView(new View(a), blank);
            }
        }

        LinearLayout actionRow = a.row();
        actionRow.setPadding(0, a.dp(8), 0, 0);

        TextView globalBtn = a.text("去全局聚合搜索", 13f, p.accent);
        globalBtn.setTypeface(null, Typeface.BOLD);
        globalBtn.setGravity(Gravity.CENTER);
        globalBtn.setBackground(MobileTheme.pillBg(a, false, 999));
        globalBtn.setPadding(a.dp(12), a.dp(9), a.dp(12), a.dp(9));
        MobileMotion.bindPress(globalBtn, 0.95f);
        globalBtn.setOnClickListener(
                v -> {
                    if (shell != null) {
                        shell.switchTab(MobileRootShell.TAB_SEARCH);
                    } else {
                        a.globalSearchDialog();
                    }
                });
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(0, -2, 1f);
        if (shell != null) gLp.rightMargin = a.dp(8);
        actionRow.addView(globalBtn, gLp);

        if (shell != null) {
            TextView switchBtn = a.text("切换其他片源", 13f, p.textSecondary);
            switchBtn.setTypeface(null, Typeface.BOLD);
            switchBtn.setGravity(Gravity.CENTER);
            switchBtn.setBackground(MobileTheme.pillBg(a, false, 999));
            switchBtn.setPadding(a.dp(12), a.dp(9), a.dp(12), a.dp(9));
            MobileMotion.bindPress(switchBtn, 0.95f);
            switchBtn.setOnClickListener(v -> shell.showQuickSourceAndModeSheet());
            actionRow.addView(switchBtn, new LinearLayout.LayoutParams(0, -2, 1f));
        }
        card.addView(actionRow, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    static String videoDedupeKey(Cms.Video v) {
        if (v == null) return "";
        if (v.id != null && !v.id.trim().isEmpty()) return "id:" + v.id.trim();
        String title = v.title == null ? "" : v.title.trim();
        String poster = v.poster == null ? "" : v.poster.trim();
        return title.isEmpty() && poster.isEmpty() ? "" : ("tp:" + title + "|" + poster);
    }

    static List<Cms.Video> filterUnseenVideos(List<Cms.Video> incoming, Set<String> seenKeys) {
        List<Cms.Video> fresh = new ArrayList<>();
        if (incoming == null || incoming.isEmpty()) return fresh;
        for (Cms.Video v : incoming) {
            if (v == null) continue;
            String key = videoDedupeKey(v);
            if (key.isEmpty() || seenKeys == null || seenKeys.add(key)) {
                fresh.add(v);
            }
        }
        return fresh;
    }

    /**
     * Pure-JVM infinite-scroll pagination gate: triggers next-page fetch automatically while
     * scrolling near the bottom without showing any manual "Load More" button. Supports both
     * explicit {@code pagecount}/{@code total+limit} sources and category spiders that omit {@code
     * pagecount}, stopping immediately once a page returns zero unseen videos.
     */
    static boolean canAutoLoadNextPage(
            boolean isConfigSite,
            boolean pageLoaded,
            boolean loadingMore,
            boolean exhausted,
            boolean failedLastPage,
            int loadedPage,
            int totalPages,
            boolean hasExplicitPageCount,
            boolean allowImplicitProbe,
            int lastPageAddedCount) {
        if (isConfigSite || !pageLoaded || loadingMore || exhausted || failedLastPage) {
            return false;
        }
        if (loadedPage < 1) return false;
        if (loadedPage < totalPages) return true;
        return !hasExplicitPageCount && allowImplicitProbe && lastPageAddedCount > 0;
    }

    static boolean isNearScrollBottom(
            int scrollY, int viewportHeight, int contentHeight, int thresholdPx) {
        if (viewportHeight <= 0 || contentHeight <= 0) return false;
        int remaining = contentHeight - (viewportHeight + Math.max(0, scrollY));
        return remaining <= Math.max(0, thresholdPx);
    }

    static void render(final MobileRootShell shell, final FrameLayout container) {
        final MainActivity a = shell.a;
        if (sQaFixtureSite != null && sQaFixtureVideos != null && !sQaFixtureVideos.isEmpty()) {
            renderFixtureHome(shell, container, sQaFixtureSite, sQaFixtureVideos);
            return;
        }
        int contentMode =
                Prefs.clampAppContentMode(
                        a.mobilePrefs()
                                .getInt(Prefs.APP_CONTENT_MODE, Prefs.CONTENT_MODE_SUBSCRIPTION));
        if (contentMode == Prefs.CONTENT_MODE_LIBRARY) {
            List<Cms.Site> libSites = MobileRootShell.collectMediaLibrarySites(a);
            if (libSites.isEmpty()) {
                renderMediaLibraryEmptyHub(shell, container);
                return;
            }
            Cms.Site chosenLib =
                    MobileRootShell.isMediaLibrarySite(shell.activeSite)
                            ? shell.activeSite
                            : libSites.get(0);
            shell.activeSite = chosenLib;
            renderSourceHome(shell, container, chosenLib);
            return;
        }
        if (shell.activeSite != null
                && MobileRootShell.isMediaLibrarySite(shell.activeSite)
                && a.config != null
                && a.config.sites != null) {
            for (Cms.Site cand : a.config.sites) {
                if (cand != null
                        && !MobileRootShell.isMediaLibrarySite(cand)
                        && a.available(cand)) {
                    shell.activeSite = cand;
                    break;
                }
            }
        }
        if (a.config == null || shell.activeSite == null) {
            String skipped =
                    a.prefs != null ? a.prefs.getString(Prefs.RECOVERED_SKIP_SITE, "") : "";
            if (a.config != null && skipped != null && !skipped.trim().isEmpty()) {
                renderCrashRecoveryEmpty(shell, container, skipped.trim());
                return;
            }
            renderCuratedDiscoveryHome(shell, container);
            return;
        }
        renderSourceHome(shell, container, shell.activeSite);
    }

    private static String detectClipboardCandidate(MainActivity a) {
        try {
            ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return null;
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() <= 0 || clip.getItemAt(0).getText() == null) {
                return null;
            }
            String text = clip.getItemAt(0).getText().toString().trim();
            if (text.isEmpty()) return null;
            return UiWidgets.classifyImportCandidate(text) != null ? text : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void renderCrashRecoveryEmpty(
            final MobileRootShell shell, final FrameLayout container, final String skippedSiteKey) {
        final MainActivity a = shell.a;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final boolean classicStyle = shell.isClassicChromeStyle();
        shell.updateTopBarOverHero(MobileRootShell.TAB_HOME, false);
        if (classicStyle) {
            if (shell.isHomeTabActive()) {
                shell.setStatusBarVeilAlpha(1f);
                a.updateMobileStatusBarIconPolarity(false);
            }
        } else {
            shell.setTopBarBrandHub(
                    shell::showUnifiedSourceHubSheet, () -> PrivacySpace.openOrExit(a));
            shell.updateTopBarScrolled(MobileRootShell.TAB_HOME, false);
        }
        ScrollView sv = new ScrollView(a);
        sv.setVerticalScrollBarEnabled(false);
        sv.setFillViewport(true);
        LinearLayout box = a.vertical();
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(
                a.dp(24),
                classicStyle
                        ? (shell.getTopDockClearancePx() + a.dp(32))
                        : (shell.getPersistentTopBarHeightPx() + a.dp(32)),
                a.dp(24),
                classicStyle
                        ? (shell.getBottomDockClearancePx() + a.dp(24))
                        : (a.navigationBarHeight() + a.dp(116)));

        ImageView recoveryBrand = buildBrandWordmark(a, p.isDark, null);
        box.addView(recoveryBrand, new LinearLayout.LayoutParams(a.dp(152), a.dp(38)));
        a.gap(box, 16);

        FrameLayout iconBadge =
                MobileIcons.badge(a, MobileIcons.IC_SWITCH_SOURCE, p.warning, 52, 26);
        box.addView(iconBadge, new LinearLayout.LayoutParams(a.dp(52), a.dp(52)));
        a.gap(box, 14);

        TextView badge = a.text("崩溃保护已生效", 12, p.warning);
        badge.setTypeface(null, Typeface.BOLD);
        box.addView(badge);
        a.gap(box, 8);

        String skippedName = skippedSiteKey;
        if (a.config != null) {
            for (Cms.Site s : a.config.sites) {
                if (s != null
                        && skippedSiteKey.equals(s.key)
                        && s.name != null
                        && !s.name.isEmpty()) {
                    skippedName = s.name;
                    break;
                }
            }
        }
        TextView headline = a.text("已暂停自动加载异常片源", 21, p.textPrimary);
        headline.setTypeface(null, Typeface.BOLD);
        headline.setGravity(Gravity.CENTER);
        box.addView(headline);
        a.gap(box, 10);

        TextView desc =
                a.text(
                        "上次加载「" + skippedName + "」时发生异常退出，当前配置内暂无其他可用站。请切换或导入其他片源，也可手动重试。",
                        13.5f,
                        p.textSecondary);
        desc.setGravity(Gravity.CENTER);
        desc.setLineSpacing(0, 1.38f);
        box.addView(desc);
        a.gap(box, 24);

        addPillAction(
                a,
                box,
                MobileIcons.IC_SWITCH_SOURCE,
                "切换片源 / 管理线路",
                p.accent,
                p.accentOnFill,
                () -> shell.showQuickSourceAndModeSheet());
        a.gap(box, 10);
        addPillAction(
                a,
                box,
                MobileIcons.IC_REFRESH,
                "手动重试该片源",
                p.bgCard,
                p.textPrimary,
                () -> {
                    a.prefs
                            .edit()
                            .putString(Prefs.RECOVERED_SKIP_SITE, "")
                            .putString(Prefs.SELECTED_SITE, skippedSiteKey)
                            .apply();
                    shell.switchTab(MobileRootShell.TAB_HOME);
                });
        a.gap(box, 10);
        addPillAction(
                a,
                box,
                MobileIcons.IC_FOLDER,
                "导入其他配置网址 / 本地包",
                p.bgSubtle,
                p.accent,
                () -> UiWidgets.showMobileImportDialog(a));

        sv.addView(box, new ScrollView.LayoutParams(-1, -2));
        container.addView(sv, new FrameLayout.LayoutParams(-1, -1));
        shell.bindScrollBehavior(sv);
    }

    private static void addPillAction(
            MainActivity a,
            LinearLayout parent,
            int iconId,
            String text,
            int bgColor,
            int textColor,
            Runnable action) {
        MobileTheme.Palette p = MobileTheme.of(a);
        LinearLayout btn = a.row();
        btn.setGravity(Gravity.CENTER);
        btn.setMinimumHeight(a.dp(48));
        btn.setPadding(a.dp(18), a.dp(13), a.dp(18), a.dp(13));
        if (bgColor == p.accent) {
            btn.setBackground(MobileTheme.accentPillBg(a, 999f));
        } else if (bgColor == p.bgSubtle && textColor == p.accent) {
            btn.setBackground(MobileTheme.softAccentPillBg(a, 999f));
        } else {
            btn.setBackground(MobileTheme.tonalPillBg(a, false, 999f));
        }

        if (iconId != 0) {
            MobileIcons.IconView iv = MobileIcons.create(a, iconId, 16f, textColor);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(a.dp(16), a.dp(16));
            ilp.rightMargin = a.dp(8);
            btn.addView(iv, ilp);
        }

        TextView lbl = a.text(text, 14, textColor);
        lbl.setTypeface(null, Typeface.BOLD);
        lbl.setSingleLine(true);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        btn.addView(lbl);

        MobileMotion.bindTactilePress(btn, 0.96f);
        btn.setOnClickListener(v -> action.run());
        parent.addView(btn, new LinearLayout.LayoutParams(-1, -2));
    }

    /**
     * Pure-JVM height formula for the full-bleed iOS-style immersive Home cinema Hero billboard
     * (~68% of viewport height, clamped between {@code minPx} and {@code maxPx}) so the artistic
     * wordmark / ClearLogo sits cleanly below posters with baked-in titles.
     */
    static int computeImmersiveHeroHeightPx(int screenHeightPx, int minPx, int maxPx) {
        if (screenHeightPx <= 0) return minPx;
        int raw = Math.round(screenHeightPx * 0.68f);
        return Math.max(minPx, Math.min(maxPx, raw));
    }

    /**
     * Pure-JVM vertical translation for the floating top brand header. Scrolls the header off the
     * top edge at 1:1 with {@code scrollY} both when the immersive Hero is visible and when it is
     * turned off, preventing scrolled poster cards from colliding underneath the brand/source
     * pills.
     */
    static float computeFloatingHeaderTranslationY(
            int scrollY, boolean hasHero, int heroHeightPx, int headerHeightPx) {
        int clampedScroll = Math.max(0, scrollY);
        int travel = hasHero ? Math.max(1, heroHeightPx) : Math.max(1, headerHeightPx);
        return -Math.min(clampedScroll, travel);
    }

    /**
     * Pure-JVM Rex-style poster atmospheric harmonizer matching iOS {@code
     * _resolveRexHeroAtmosphere}:
     *
     * <ul>
     *   <li>Dark Mode: deep cinema tone ({@code L ∈ [0.11, 0.20]}) dissolving effortlessly into
     *       Obsidian.
     *   <li>Light Mode: preserves natural poster warmth/richness ({@code L ∈ [0.24, 0.62]}) so the
     *       Hero flows continuously behind the first shelf into Alabaster with zero black-to-white
     *       cliff.
     * </ul>
     */
    static int resolveRexHeroAtmosphere(int seedColor, boolean isDark) {
        float r = ((seedColor >> 16) & 0xFF) / 255f;
        float g = ((seedColor >> 8) & 0xFF) / 255f;
        float b = (seedColor & 0xFF) / 255f;
        float max = Math.max(r, Math.max(g, b));
        float min = Math.min(r, Math.min(g, b));
        float l = (max + min) * 0.5f;
        float s;
        float h;
        float d = max - min;
        if (d < 1e-5f) {
            h = 0f;
            s = 0f;
        } else {
            s = l > 0.5f ? d / (2f - max - min) : d / (max + min);
            if (max == r) {
                h = ((g - b) / d) + (g < b ? 6f : 0f);
            } else if (max == g) {
                h = ((b - r) / d) + 2f;
            } else {
                h = ((r - g) / d) + 4f;
            }
            h /= 6f;
        }
        boolean hasChroma = s >= 0.06f;
        float targetS;
        float targetL;
        if (isDark) {
            targetS = hasChroma ? Math.max(0.10f, Math.min(0.28f, s * 0.65f)) : 0.04f;
            targetL = Math.max(0.08f, Math.min(0.13f, l * 0.42f));
        } else {
            // Daylight Alabaster (#F3F5F9): harmonize to an airy, high-key tinted wash instead of
            // a dark opaque color slab so posters never leave a muddy brown/dark block on Home.
            targetS = hasChroma ? Math.max(0.06f, Math.min(0.18f, s * 0.34f)) : 0.03f;
            targetL = Math.max(0.90f, Math.min(0.95f, 0.90f + l * 0.05f));
        }
        return hslToOpaqueArgb(h, targetS, targetL);
    }

    /**
     * Rich iOS {@code AmbientGlowView.clampForCinemaBackdrop}-parity poster color extractor:
     * preserves deep cinema hue &amp; chroma ({@code saturation ∈ [0.32, 0.76], brightness ∈ [0.16,
     * 0.29]}) in BOTH Light and Dark modes so the Hero poster's color extends seamlessly downward
     * across the viewport (never fading to white!) and smoothly reveals {@code bgCanvas} only as
     * the user scrolls down.
     */
    static int resolveHeroEdgeDiffusionColor(int seedColor, boolean isDark) {
        float r = ((seedColor >> 16) & 0xFF) / 255f;
        float g = ((seedColor >> 8) & 0xFF) / 255f;
        float b = (seedColor & 0xFF) / 255f;
        float max = Math.max(r, Math.max(g, b));
        float min = Math.min(r, Math.min(g, b));
        float d = max - min;
        float h;
        if (d < 1e-5f) {
            h = 0f;
        } else if (max == r) {
            h = ((g - b) / d) + (g < b ? 6f : 0f);
        } else if (max == g) {
            h = ((b - r) / d) + 2f;
        } else {
            h = ((r - g) / d) + 4f;
        }
        h /= 6f;
        float s = max <= 1e-5f ? 0f : (d / max);
        float v = max;

        // Monochrome artwork gets a subtle midnight-slate hue instead of flat gray.
        float effectiveHue = (s < 0.08f) ? 0.60f : h;
        float boostedSat =
                (s < 0.08f) ? 0.34f : Math.max(0.32f, Math.min(0.76f, s * 0.92f + 0.08f));
        float deepVal =
                isDark
                        ? Math.max(0.15f, Math.min(0.26f, 0.14f + v * 0.14f))
                        : Math.max(0.16f, Math.min(0.29f, 0.16f + v * 0.15f));
        return hsvToOpaqueArgb(effectiveHue, boostedSat, deepVal);
    }

    private static int hsvToOpaqueArgb(float h, float s, float v) {
        float c = v * s;
        float h6 = (h - (float) Math.floor(h)) * 6f;
        float x = c * (1f - Math.abs((h6 % 2f) - 1f));
        float m = v - c;
        float rf, gf, bf;
        if (h6 < 1f) {
            rf = c;
            gf = x;
            bf = 0f;
        } else if (h6 < 2f) {
            rf = x;
            gf = c;
            bf = 0f;
        } else if (h6 < 3f) {
            rf = 0f;
            gf = c;
            bf = x;
        } else if (h6 < 4f) {
            rf = 0f;
            gf = x;
            bf = c;
        } else if (h6 < 5f) {
            rf = x;
            gf = 0f;
            bf = c;
        } else {
            rf = c;
            gf = 0f;
            bf = x;
        }
        int ri = Math.max(0, Math.min(255, Math.round((rf + m) * 255f)));
        int gi = Math.max(0, Math.min(255, Math.round((gf + m) * 255f)));
        int bi = Math.max(0, Math.min(255, Math.round((bf + m) * 255f)));
        return 0xFF000000 | (ri << 16) | (gi << 8) | bi;
    }

    /**
     * Pure-JVM smoothstep progress {@code [0, 1]} matching iOS {@code
     * AmbientGlowView.computeFadeProgress}: stays at {@code 0} while anchored near the top so the
     * full-viewport poster cinema color stays rich and uninterrupted, then transitions smoothly to
     * {@code bgCanvas} as the Hero scrolls out of view.
     */
    static float computeScrollBackgroundTransition(int scrollY, int heroHeightPx) {
        int deadzone = Math.max(16, Math.round(heroHeightPx * 0.04f));
        if (scrollY <= deadzone) return 0f;
        float span = Math.max(240f, heroHeightPx * 0.68f);
        float t = Math.max(0f, Math.min(1f, (scrollY - deadzone) / span));
        return t * t * (3f - 2f * t);
    }

    private static int hslToOpaqueArgb(float h, float s, float l) {
        float c = (1f - Math.abs(2f * l - 1f)) * s;
        float x = c * (1f - Math.abs((h * 6f) % 2f - 1f));
        float m = l - c * 0.5f;
        float rf, gf, bf;
        float h6 = h * 6f;
        if (h6 < 1f) {
            rf = c;
            gf = x;
            bf = 0f;
        } else if (h6 < 2f) {
            rf = x;
            gf = c;
            bf = 0f;
        } else if (h6 < 3f) {
            rf = 0f;
            gf = c;
            bf = x;
        } else if (h6 < 4f) {
            rf = 0f;
            gf = x;
            bf = c;
        } else if (h6 < 5f) {
            rf = x;
            gf = 0f;
            bf = c;
        } else {
            rf = c;
            gf = 0f;
            bf = x;
        }
        int ri = Math.max(0, Math.min(255, Math.round((rf + m) * 255f)));
        int gi = Math.max(0, Math.min(255, Math.round((gf + m) * 255f)));
        int bi = Math.max(0, Math.min(255, Math.round((bf + m) * 255f)));
        return 0xFF000000 | (ri << 16) | (gi << 8) | bi;
    }

    /** Pure-JVM adaptive ink decision matching iOS {@code _useLightInkForHeroAtmo}. */
    static boolean useLightInkForHeroAtmo(int atmoColor, boolean isDark) {
        if (isDark) return true;
        double r = linearizeChannel(((atmoColor >> 16) & 0xFF) / 255.0);
        double g = linearizeChannel(((atmoColor >> 8) & 0xFF) / 255.0);
        double b = linearizeChannel((atmoColor & 0xFF) / 255.0);
        double lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        return lum < 0.27;
    }

    private static double linearizeChannel(double c) {
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /**
     * Pure-JVM swipe release target page decision for {@link HeroPagerView}: commits adjacent slide
     * on crisp fling ({@code |velocityX| >= 480 px/s}) or drag distance ({@code >= 22%} page
     * width).
     */
    static int resolveHeroSwipeTargetPage(
            int currentIdx, int pageCount, float dragDeltaX, float velocityX, int pageWidthPx) {
        if (pageCount <= 1) return 0;
        int cur = Math.max(0, Math.min(pageCount - 1, currentIdx));
        float distThresh = Math.max(1f, pageWidthPx * 0.22f);
        int target = cur;
        if (velocityX <= -480f || dragDeltaX <= -distThresh) {
            target = cur + 1;
        } else if (velocityX >= 480f || dragDeltaX >= distThresh) {
            target = cur - 1;
        }
        return Math.max(0, Math.min(pageCount - 1, target));
    }

    private static int brandArtwork(boolean darkBackground) {
        return darkBackground
                ? R.drawable.brand_horizontal_for_dark
                : R.drawable.brand_horizontal_for_light;
    }

    private static ImageView buildBrandWordmark(
            MainActivity a, boolean darkBackground, Runnable onTap) {
        ImageView brand = new ImageView(a);
        brand.setTag("home-brand");
        brand.setContentDescription("Marco Movie");
        brand.setScaleType(ImageView.ScaleType.FIT_CENTER);
        brand.setImageResource(brandArtwork(darkBackground));
        if (onTap != null) {
            MobileMotion.bindPress(brand, 0.94f);
            brand.setOnClickListener(
                    v -> {
                        MobileMotion.popBounce(brand);
                        onTap.run();
                    });
        }
        return brand;
    }

    private static final class BrandHeaderViews {
        final ImageView logo;

        BrandHeaderViews(ImageView logo) {
            this.logo = logo;
        }

        void applyLightInk(boolean lightInk) {
            logo.setImageResource(brandArtwork(lightInk));
        }
    }

    private static final class HeaderActionPill {
        final LinearLayout root;
        final MobileIcons.IconView icon;
        final TextView label;
        final int normalIconColor;
        final int heroIconColor;

        HeaderActionPill(
                LinearLayout root,
                MobileIcons.IconView icon,
                TextView label,
                int normalIconColor,
                int heroIconColor) {
            this.root = root;
            this.icon = icon;
            this.label = label;
            this.normalIconColor = normalIconColor;
            this.heroIconColor = heroIconColor;
        }

        void applyPolarity(MainActivity a, boolean glassMode, MobileTheme.Palette p) {
            styleHeaderButtonBg(a, root, glassMode, p);
            UiCompat.setElevation(root, 0f);
            icon.setTint(glassMode ? heroIconColor : normalIconColor);
            label.setTextColor(glassMode ? 0xF5FFFFFF : p.textPrimary);
        }
    }

    /**
     * Builds the pure-display official horizontal brand lockup ({@code brand_horizontal_for_dark} /
     * {@code brand_horizontal_for_light}). Intentionally has zero button chrome, zero background,
     * zero press animation, zero click sound, and zero haptic feedback—5 rapid taps act purely as a
     * silent hidden trigger for Privacy Space.
     */
    private static BrandHeaderViews buildIosBrandHeader(final MainActivity a, boolean lightInk) {
        ImageView logo = new ImageView(a);
        logo.setTag("home-brand");
        logo.setContentDescription("Marco Movie");
        logo.setScaleType(ImageView.ScaleType.FIT_START);
        logo.setImageResource(brandArtwork(lightInk));
        logo.setBackground(null);
        logo.setSoundEffectsEnabled(false);
        logo.setHapticFeedbackEnabled(false);
        UiCompat.setElevation(logo, 0f);
        logo.setOnClickListener(v -> PrivacySpace.logoTap(a));
        return new BrandHeaderViews(logo);
    }

    private static HeaderActionPill buildHeaderActionPill(
            MainActivity a,
            String rootTag,
            String labelTag,
            String contentDesc,
            int iconId,
            String title,
            int normalIconColor,
            int heroIconColor,
            boolean glassMode,
            MobileTheme.Palette p,
            Runnable onClick) {
        LinearLayout pill = a.row();
        if (rootTag != null) pill.setTag(rootTag);
        pill.setContentDescription(contentDesc);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(a.dp(8.5f), 0, a.dp(8.5f), 0);
        styleHeaderButtonBg(a, pill, glassMode, p);

        MobileIcons.IconView ic =
                MobileIcons.create(a, iconId, 12f, glassMode ? heroIconColor : normalIconColor);
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(a.dp(12), a.dp(12));
        icLp.rightMargin = a.dp(3.5f);
        pill.addView(ic, icLp);

        TextView lbl = a.text(title, 11.5f, glassMode ? 0xF5FFFFFF : p.textPrimary);
        if (labelTag != null) lbl.setTag(labelTag);
        lbl.setTypeface(null, Typeface.BOLD);
        lbl.setSingleLine(true);
        lbl.setIncludeFontPadding(false);
        pill.addView(lbl, new LinearLayout.LayoutParams(-2, -2));

        MobileMotion.bindPress(pill, 0.94f);
        pill.setOnClickListener(v -> onClick.run());
        return new HeaderActionPill(pill, ic, lbl, normalIconColor, heroIconColor);
    }

    private static void styleHeaderButtonBg(
            MainActivity a, View view, boolean glassMode, MobileTheme.Palette p) {
        GradientDrawable bg = a.bg(glassMode ? 0x450E121C : p.bgSubtle, 999);
        bg.setStroke(
                MobileTheme.hairlinePx(a),
                glassMode ? 0x33FFFFFF : (p.isDark ? 0x1EFFFFFF : 0x12000000));
        view.setBackground(bg);
    }

    /**
     * Classic 4+1 floating Home top bar: left horizontal Marco Movie wordmark (5-tap Privacy Space
     * trigger) + right consolidated {@code 配置} pill that opens the exact same unified source hub
     * sheet ({@link MobileRootShell#showUnifiedSourceHubSheet()}) as tapping the top-right logo in
     * Dynamic Pill mode.
     */
    private static final class ClassicHomeTopBar {
        final LinearLayout root;
        final BrandHeaderViews brandHeader;
        final HeaderActionPill configPill;

        ClassicHomeTopBar(
                LinearLayout root, BrandHeaderViews brandHeader, HeaderActionPill configPill) {
            this.root = root;
            this.brandHeader = brandHeader;
            this.configPill = configPill;
        }

        void applyPolarity(MainActivity a, boolean overHero, MobileTheme.Palette p) {
            brandHeader.applyLightInk(overHero || p.isDark);
            configPill.applyPolarity(a, overHero, p);
        }

        void updateScrollState(
                MobileRootShell shell,
                MainActivity a,
                MobileTheme.Palette p,
                View page,
                ViewGroup container,
                View ownerShellRoot,
                int scrollY,
                boolean hasHero,
                int curHeroH,
                int fallbackTravelPx,
                Boolean[] lastOverHeroState) {
            if (page.getParent() != container
                    || shell.shellRoot != ownerShellRoot
                    || a.mobileShell != shell) {
                return;
            }
            boolean topDock = shell.activeDockPosition == MobileRootShell.DOCK_POS_TOP;
            int headerTravel = root.getHeight() > 0 ? root.getHeight() : fallbackTravelPx;
            float headerTy =
                    computeFloatingHeaderTranslationY(scrollY, hasHero, curHeroH, headerTravel);
            root.setTranslationY(headerTy);
            root.setBackground(null);
            boolean homeLive = shell.isHomeTabActive();
            if (!hasHero) {
                if (topDock) {
                    float alpha =
                            Math.max(
                                    0f, Math.min(1f, 1f - Math.max(0, scrollY) / (float) a.dp(36)));
                    root.setAlpha(alpha);
                    root.setVisibility(alpha <= 0.01f ? View.INVISIBLE : View.VISIBLE);
                } else {
                    root.setAlpha(1f);
                    root.setVisibility(
                            Math.abs(headerTy) >= headerTravel ? View.INVISIBLE : View.VISIBLE);
                }
                if (homeLive) {
                    shell.setStatusBarVeilAlpha(1f);
                }
                if (lastOverHeroState[0] == null || lastOverHeroState[0]) {
                    lastOverHeroState[0] = false;
                    applyPolarity(a, false, p);
                    shell.updateTopBarOverHero(MobileRootShell.TAB_HOME, false);
                    if (homeLive) {
                        a.updateMobileStatusBarIconPolarity(false);
                    }
                }
                return;
            }
            if (topDock) {
                float alpha =
                        Math.max(0f, Math.min(1f, 1f - Math.max(0, scrollY) / (float) a.dp(36)));
                root.setAlpha(alpha);
                root.setVisibility(alpha <= 0.01f ? View.INVISIBLE : View.VISIBLE);
            } else {
                root.setAlpha(1f);
                root.setVisibility(View.VISIBLE);
            }
            float veilAlpha =
                    Math.max(
                            0f,
                            Math.min(
                                    1f,
                                    (scrollY - curHeroH * 0.25f) / Math.max(1f, curHeroH * 0.24f)));
            if (homeLive) {
                shell.setStatusBarVeilAlpha(veilAlpha);
            }
            boolean overHero = computeHeroHeaderOverState(scrollY, curHeroH, lastOverHeroState[0]);
            if (lastOverHeroState[0] != null && lastOverHeroState[0] == overHero) {
                return;
            }
            lastOverHeroState[0] = overHero;
            applyPolarity(a, overHero, p);
            shell.updateTopBarOverHero(MobileRootShell.TAB_HOME, overHero);
            if (homeLive) {
                a.updateMobileStatusBarIconPolarity(overHero);
            }
        }
    }

    private static ClassicHomeTopBar mountClassicFloatingTopBar(
            final MobileRootShell shell,
            final FrameLayout page,
            final MobileTheme.Palette p,
            final boolean hasConfig) {
        final MainActivity a = shell.a;
        LinearLayout floatingTopBar = a.vertical();
        floatingTopBar.setTag("home-classic-floating-topbar");
        floatingTopBar.setPadding(
                a.dp(16), shell.getTopDockClearancePx() + a.dp(6), a.dp(16), a.dp(10));
        page.addView(floatingTopBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        LinearLayout topRow = a.row();
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        BrandHeaderViews brandHeader = buildIosBrandHeader(a, p.isDark);
        int stageW = shell.getContentStageWidthPx();
        int logoH = a.dp(stageW >= a.dp(600) ? 42 : 38);
        FrameLayout brandSlot = new FrameLayout(a);
        brandHeader.logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        brandHeader.logo.setAdjustViewBounds(true);
        brandHeader.logo.setMaxHeight(logoH);
        brandHeader.logo.setMaxWidth(a.dp(stageW >= a.dp(600) ? 193 : 168));
        brandSlot.addView(
                brandHeader.logo,
                new FrameLayout.LayoutParams(-2, -2, Gravity.LEFT | Gravity.CENTER_VERTICAL));
        LinearLayout.LayoutParams brandLp = new LinearLayout.LayoutParams(0, logoH, 1f);
        brandLp.rightMargin = a.dp(6);
        topRow.addView(brandSlot, brandLp);

        if (a.privateMode) {
            TextView exitPriv = a.text("退出隐私", 11f, 0xFFFF8A80);
            exitPriv.setTypeface(null, Typeface.BOLD);
            exitPriv.setSingleLine(true);
            exitPriv.setPadding(a.dp(7), a.dp(4), a.dp(7), a.dp(4));
            exitPriv.setBackground(a.bg(0x33FF3B30, 999));
            MobileMotion.bindPress(exitPriv, 0.94f);
            exitPriv.setOnClickListener(v -> PrivacySpace.openOrExit(a));
            LinearLayout.LayoutParams epLp = new LinearLayout.LayoutParams(-2, -2);
            epLp.rightMargin = a.dp(5);
            topRow.addView(exitPriv, epLp);
        }

        final int heroAccent = 0xFF5AC8FA;
        boolean hasSubCfgSites = !SourceController.findSubscriptionConfigSites(a).isEmpty();
        HeaderActionPill configPill =
                buildHeaderActionPill(
                        a,
                        "home-config-center-btn",
                        null,
                        "片源与配置中心",
                        MobileIcons.IC_SLIDERS,
                        "配置",
                        a.privateMode ? 0xFFFF8A80 : (hasSubCfgSites ? p.success : p.accent),
                        a.privateMode ? 0xFFFF8A80 : (hasSubCfgSites ? 0xFF34D399 : heroAccent),
                        false,
                        p,
                        shell::showUnifiedSourceHubSheet);
        topRow.addView(configPill.root, new LinearLayout.LayoutParams(-2, a.dp(34)));

        floatingTopBar.addView(topRow, new LinearLayout.LayoutParams(-1, -2));
        return new ClassicHomeTopBar(floatingTopBar, brandHeader, configPill);
    }

    private static void renderSourceHome(
            final MobileRootShell shell, final FrameLayout container, final Cms.Site initialSite) {
        final MainActivity a = shell.a;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final Cms.Site[] siteRef = {initialSite};
        if (!initialSite.key.equals(lastSiteKey)) {
            lastSiteKey = initialSite.key;
            selectedCategoryId = "";
            selectedFilters.clear();
        }
        shell.setAmbientColor(SeasonParser.defaultAmbientForTitle(initialSite.name));

        final int defaultHeroHeightPx =
                computeImmersiveHeroHeightPx(a.windowHeight(), a.dp(448), a.dp(616));
        final MobilePostureLayout.Spec initHomeSpec = computeHomePostureSpec(shell);
        final int[] heroHeightRef = {
            initHomeSpec != null
                    ? resolveHeroBillboardHeightPx(a, initHomeSpec)
                    : defaultHeroHeightPx
        };

        final View ownerShellRoot = shell.shellRoot;
        // Full-bleed edge-to-edge stage: Hero billboard starts at physical screen y = 0 right
        // underneath the transparent status bar & floating iOS-style brand header.
        FrameLayout page = new FrameLayout(a);
        container.addView(page, new FrameLayout.LayoutParams(-1, -1));

        // 0. Viewport-pinned iOS AmbientGlowView cinema color backdrop: extends the Hero poster's
        // rich color smoothly across the entire screen at scrollY = 0 (never fading to white!) and
        // fades smoothly via GPU alpha (1 -> 0) into theme bgCanvas as the user scrolls down.
        final CinemaViewportBackdropView cinemaViewportBackdrop = new CinemaViewportBackdropView(a);
        cinemaViewportBackdrop.setVisibility(View.GONE);
        page.addView(cinemaViewportBackdrop, new FrameLayout.LayoutParams(-1, -1));

        // 1. Scrollable full-bleed content area (above viewport cinema backdrop)
        // Wrap HeroAtmosphereView BEHIND body inside scrollContentHost so the continuous Rex aura
        // flows behind the Hero and first shelf without EVER stretching gaps between body children
        // (fixing extra blank space below category/filter bar when Continue Watching is hidden!).
        final ScrollView sv = new ScrollView(a);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);
        FrameLayout scrollContentHost = new FrameLayout(a);
        final HeroAtmosphereView heroAtmosphereView =
                new HeroAtmosphereView(a, heroHeightRef[0], 0, a.dp(120));
        heroAtmosphereView.viewportBackdrop = cinemaViewportBackdrop;
        heroAtmosphereView.setVisibility(View.GONE);
        scrollContentHost.addView(
                heroAtmosphereView,
                new FrameLayout.LayoutParams(-1, heroHeightRef[0] + a.dp(120), Gravity.TOP));

        final boolean classicStyle = shell.isClassicChromeStyle();
        final LinearLayout body = a.vertical();
        body.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        final int standardTopPad =
                classicStyle
                        ? (shell.getTopDockClearancePx() + a.dp(56))
                        : (shell.getPersistentTopBarHeightPx() + a.dp(6));
        final int bottomPad =
                classicStyle
                        ? (shell.getBottomDockClearancePx() + a.dp(24))
                        : (a.navigationBarHeight() + a.dp(116));
        body.setPadding(0, standardTopPad, 0, bottomPad);
        scrollContentHost.addView(body, new FrameLayout.LayoutParams(-1, -2));
        sv.addView(scrollContentHost, new ScrollView.LayoutParams(-1, -2));
        page.addView(sv, new FrameLayout.LayoutParams(-1, -1));

        // Full-bleed Immersive Cinema Hero slot (placed first at y = 0 when on "推荐")
        final FrameLayout heroHolder = new FrameLayout(a);
        heroHolder.setClipChildren(true);
        heroHolder.setClipToPadding(true);
        heroHolder.setVisibility(View.GONE);
        body.addView(heroHolder, new LinearLayout.LayoutParams(-1, -2));

        // Continue watching horizontal strip (shown on "推荐" tab when history exists)
        final LinearLayout historyWrap = a.vertical();
        body.addView(historyWrap, new LinearLayout.LayoutParams(-1, -2));
        renderContinueWatchingStrip(a, shell, historyWrap);
        HISTORY_REFRESHERS.put(
                container,
                () -> {
                    if (!UiCompat.isAttached(historyWrap)) return;
                    boolean allow =
                            MobileHomeSections.isVisible(a, MobileHomeSections.ID_WATCH_HISTORY);
                    if (!allow) {
                        historyWrap.setVisibility(View.GONE);
                        return;
                    }
                    renderContinueWatchingStrip(a, shell, historyWrap);
                    Object liveAtmoObj = heroHolder.getTag();
                    if (heroHolder.getChildCount() > 0 && liveAtmoObj instanceof Integer) {
                        boolean lightInk = useLightInkForHeroAtmo((Integer) liveAtmoObj, p.isDark);
                        applyFirstShelfInk(
                                historyWrap,
                                p,
                                historyWrap.getVisibility() == View.VISIBLE,
                                lightInk);
                    }
                });

        // Fixed iOS-style 6-module Curated Editorial Discovery (光影风向标 / 月度策划 / 热播剧影榜 /
        // 灵感片单 / 影业档案室 / 口碑典藏馆) — always displayed on Home regardless of source switcher
        final LinearLayout curatedWrap = a.vertical();
        curatedWrap.setPadding(0, 0, 0, a.dp(4));
        body.addView(curatedWrap, new LinearLayout.LayoutParams(-1, -2));

        final boolean isConfigSiteOnEntry = SourceController.isConfigOrNetdiskSite(initialSite);
        if (!isConfigSiteOnEntry && initialSite.key != null && !initialSite.key.isEmpty()) {
            MobileRootShell.rememberLastNonConfigSite(initialSite.key);
        }

        final int initHomeHorizPadPx = resolveHomeHorizontalPadPx(a, shell);
        // Source Catalog section header ("片源片单" or "配置中心" + site badge on left, right action)
        final LinearLayout sourceCatalogHeader = a.row();
        sourceCatalogHeader.setTag(
                isConfigSiteOnEntry ? "source-config-center-header" : "source-catalog-header");
        sourceCatalogHeader.setGravity(Gravity.CENTER_VERTICAL);
        sourceCatalogHeader.setPadding(initHomeHorizPadPx, a.dp(18), initHomeHorizPadPx, a.dp(6));

        final LinearLayout sourceTitleGroup = a.row();
        sourceTitleGroup.setGravity(Gravity.CENTER_VERTICAL);
        TextView scTitle = a.text(isConfigSiteOnEntry ? "配置中心" : "片源片单", 18f, p.textPrimary);
        scTitle.setTypeface(null, Typeface.BOLD);
        scTitle.setSingleLine(true);
        sourceTitleGroup.addView(scTitle);

        final TextView scSiteBadge = a.text(initialSite.name, 11f, p.textSecondary);
        scSiteBadge.setTag("source-catalog-site-badge");
        scSiteBadge.setSingleLine(true);
        scSiteBadge.setEllipsize(TextUtils.TruncateAt.END);
        scSiteBadge.setMaxWidth(Math.max(a.dp(84), a.windowWidth() - a.dp(224)));
        scSiteBadge.setPadding(a.dp(8), a.dp(2.5f), a.dp(8), a.dp(2.5f));
        scSiteBadge.setBackground(MobileTheme.subtleBg(a, 999));
        LinearLayout.LayoutParams scbLp = new LinearLayout.LayoutParams(-2, -2);
        scbLp.leftMargin = a.dp(8);
        sourceTitleGroup.addView(scSiteBadge, scbLp);

        LinearLayout.LayoutParams stgLp = new LinearLayout.LayoutParams(0, -2, 1f);
        stgLp.rightMargin = a.dp(10);
        sourceCatalogHeader.addView(sourceTitleGroup, stgLp);

        if (isConfigSiteOnEntry) {
            LinearLayout returnMediaBtn = a.row();
            returnMediaBtn.setTag("config-center-return-media");
            returnMediaBtn.setGravity(Gravity.CENTER_VERTICAL);
            returnMediaBtn.setPadding(a.dp(11), a.dp(6f), a.dp(11), a.dp(6f));
            returnMediaBtn.setBackground(MobileTheme.tonalPillBg(a, false, 999f));
            MobileIcons.IconView retIc =
                    MobileIcons.create(a, MobileIcons.IC_SWITCH_SOURCE, 13.5f, p.accent);
            LinearLayout.LayoutParams riLp =
                    new LinearLayout.LayoutParams(a.dp(13.5f), a.dp(13.5f));
            riLp.rightMargin = a.dp(5);
            returnMediaBtn.addView(retIc, riLp);
            TextView retTv = a.text("返回片源", 12.2f, p.accent);
            retTv.setTypeface(null, Typeface.BOLD);
            returnMediaBtn.addView(retTv);
            MobileMotion.bindTactilePress(returnMediaBtn, 0.94f);
            returnMediaBtn.setOnClickListener(
                    v -> MobileRootShell.returnFromConfigCenter(a, shell));
            sourceCatalogHeader.addView(returnMediaBtn, new LinearLayout.LayoutParams(-2, -2));
        }

        // Right vector funnel filter button aligned horizontally with "片源片单" (1:1 HarmonyOS/iOS)
        final LinearLayout filterBtn = a.row();
        filterBtn.setTag("source-catalog-filter-btn");
        filterBtn.setGravity(Gravity.CENTER_VERTICAL);
        filterBtn.setPadding(a.dp(12), a.dp(6.5f), a.dp(12), a.dp(6.5f));
        filterBtn.setBackground(MobileTheme.cardBg(a, 999));
        if (!p.isDark) UiCompat.setElevation(filterBtn, a.dp(2f));
        filterBtn.setVisibility(View.GONE);

        final MobileIcons.IconView filterIcon =
                MobileIcons.create(a, MobileIcons.IC_FILTER, 14.5f, p.textPrimary);
        LinearLayout.LayoutParams fiLp = new LinearLayout.LayoutParams(a.dp(14.5f), a.dp(14.5f));
        fiLp.rightMargin = a.dp(5);
        filterBtn.addView(filterIcon, fiLp);

        final TextView filterText = a.text("筛选", 12.5f, p.textPrimary);
        filterText.setTypeface(null, Typeface.BOLD);
        filterText.setSingleLine(true);
        filterBtn.addView(filterText);

        final TextView filterCountBadge = a.text("", 10.5f, p.accentOnFill);
        filterCountBadge.setTypeface(null, Typeface.BOLD);
        filterCountBadge.setGravity(Gravity.CENTER);
        filterCountBadge.setMinWidth(a.dp(17));
        filterCountBadge.setPadding(a.dp(5), a.dp(1), a.dp(5), a.dp(1));
        filterCountBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams fcLp = new LinearLayout.LayoutParams(-2, a.dp(17));
        fcLp.leftMargin = a.dp(5);
        filterBtn.addView(filterCountBadge, fcLp);

        MobileMotion.bindPress(filterBtn, 0.96f);
        sourceCatalogHeader.addView(filterBtn, new LinearLayout.LayoutParams(-2, -2));
        body.addView(sourceCatalogHeader, new LinearLayout.LayoutParams(-1, -2));

        // Full-width Horizontal Category Chips Row directly below "片源片单" header
        final LinearLayout categoryBarWrap = a.row();
        categoryBarWrap.setGravity(Gravity.CENTER_VERTICAL);
        categoryBarWrap.setPadding(initHomeHorizPadPx, a.dp(2), initHomeHorizPadPx, a.dp(8));

        HorizontalScrollView catScroll = new HorizontalScrollView(a);
        catScroll.setHorizontalScrollBarEnabled(false);
        catScroll.setClipToPadding(false);
        final LinearLayout catRow = a.row();
        catScroll.addView(catRow);
        categoryBarWrap.addView(catScroll, new LinearLayout.LayoutParams(-1, -2));
        body.addView(categoryBarWrap, new LinearLayout.LayoutParams(-1, -2));

        // 2. Dual Top Header: Classic floating Brand + 3 compact pills OR Editorial
        // PersistentTopBar
        final ClassicHomeTopBar classicTopBar =
                classicStyle ? mountClassicFloatingTopBar(shell, page, p, true) : null;
        if (!classicStyle) {
            shell.setTopBarBrandHub(
                    shell::showUnifiedSourceHubSheet, () -> PrivacySpace.openOrExit(a));
        }
        final boolean[] heroVisibleFlag = {false};
        final Boolean[] lastOverHeroState = {null};
        final Runnable syncHeroHeaderPolarity =
                () -> {
                    if (page.getParent() != container
                            || shell.shellRoot != ownerShellRoot
                            || a.mobileShell != shell) {
                        return;
                    }
                    int scrollY = sv.getScrollY();
                    boolean hasHero = heroVisibleFlag[0];
                    int curHeroH = Math.max(a.dp(200), heroHeightRef[0]);
                    if (hasHero) {
                        float scrollMix = computeScrollBackgroundTransition(scrollY, curHeroH);
                        ActiveHeroSession liveSess = sActiveHeroSession.get();
                        if (liveSess != null
                                && liveSess.heroHolder == heroHolder
                                && Math.abs(liveSess.scrollTransitionProgress - scrollMix)
                                        > 0.008f) {
                            liveSess.scrollTransitionProgress = scrollMix;
                            if (liveSess.scrollAtmoUpdater != null) {
                                liveSess.scrollAtmoUpdater.run();
                            }
                        }
                    }
                    if (classicTopBar != null) {
                        classicTopBar.updateScrollState(
                                shell,
                                a,
                                p,
                                page,
                                container,
                                ownerShellRoot,
                                scrollY,
                                hasHero,
                                curHeroH,
                                standardTopPad,
                                lastOverHeroState);
                        return;
                    }
                    shell.updateTopBarScrolled(MobileRootShell.TAB_HOME, scrollY > a.dp(8));
                    boolean overHero =
                            hasHero
                                    && computeHeroHeaderOverState(
                                            scrollY, curHeroH, lastOverHeroState[0]);
                    if (lastOverHeroState[0] != null && lastOverHeroState[0] == overHero) {
                        return;
                    }
                    lastOverHeroState[0] = overHero;
                    shell.updateTopBarOverHero(MobileRootShell.TAB_HOME, overHero);
                    if (shell.isHomeTabActive()) {
                        a.updateMobileStatusBarIconPolarity(overHero);
                    }
                };
        syncHeroHeaderPolarity.run();
        final Runnable[] maybeAutoLoadNextPageRef = {null};
        shell.bindReturnToTop(
                page,
                sv,
                () -> {
                    syncHeroHeaderPolarity.run();
                    if (maybeAutoLoadNextPageRef[0] != null) {
                        maybeAutoLoadNextPageRef[0].run();
                    }
                });

        final Runnable[] applyHeroLayoutMode = {
            () -> {
                boolean hasHero = heroHolder.getChildCount() > 0;
                heroVisibleFlag[0] = hasHero;
                heroHolder.setVisibility(hasHero ? View.VISIBLE : View.GONE);
                heroAtmosphereView.setVisibility(hasHero ? View.VISIBLE : View.GONE);
                cinemaViewportBackdrop.setVisibility(hasHero ? View.VISIBLE : View.GONE);
                MobilePostureLayout.Spec liveSpec = computeHomePostureSpec(shell);
                if (liveSpec != null) {
                    heroHeightRef[0] = resolveHeroBillboardHeightPx(a, liveSpec);
                }
                int curHeroH = Math.max(a.dp(200), heroHeightRef[0]);
                if (hasHero && heroHolder.getChildCount() > 0) {
                    View billboardChild = heroHolder.getChildAt(0);
                    ViewGroup.LayoutParams bLp = billboardChild.getLayoutParams();
                    if (bLp != null && bLp.height != curHeroH) {
                        bLp.height = curHeroH;
                        billboardChild.setLayoutParams(bLp);
                    }
                }
                boolean hasShelfBelowHero =
                        historyWrap.getVisibility() == View.VISIBLE
                                || curatedWrap.getVisibility() == View.VISIBLE;
                int solidPast = 0;
                int dissolveLen = hasShelfBelowHero ? a.dp(500) : a.dp(340);
                heroAtmosphereView.setDissolveRange(curHeroH + solidPast, dissolveLen);
                ViewGroup.LayoutParams atmoLp = heroAtmosphereView.getLayoutParams();
                int desiredAtmoH = curHeroH + solidPast + dissolveLen;
                if (atmoLp != null && atmoLp.height != desiredAtmoH) {
                    atmoLp.height = desiredAtmoH;
                    heroAtmosphereView.setLayoutParams(atmoLp);
                }
                curatedWrap.setPadding(0, hasHero ? 0 : a.dp(6), 0, a.dp(4));
                if (!hasHero) {
                    applyFirstShelfInk(historyWrap, p, false, false);
                    MobileCuratedSection.applyFirstHeaderInk(curatedWrap, p, false, false);
                }
                int topPad = hasHero ? 0 : standardTopPad;
                if (body.getPaddingTop() != topPad) {
                    body.setPadding(0, topPad, 0, bottomPad);
                }
                lastOverHeroState[0] = null;
                syncHeroHeaderPolarity.run();
            }
        };

        final TextView statusView = a.text("正在连接片源…", 13, p.textSecondary);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(a.dp(16), a.dp(28), a.dp(16), a.dp(12));
        body.addView(statusView, new LinearLayout.LayoutParams(-1, -2));

        // 1-tap Clear Filters CTA (only shown when active filters yield 0 matches)
        final TextView clearFilterBtn = a.text("清空筛选", 13, p.accentOnFill);
        clearFilterBtn.setTypeface(null, Typeface.BOLD);
        clearFilterBtn.setGravity(Gravity.CENTER);
        clearFilterBtn.setPadding(a.dp(20), a.dp(9), a.dp(20), a.dp(9));
        clearFilterBtn.setBackground(MobileTheme.accentPillBg(a, 999));
        clearFilterBtn.setVisibility(View.GONE);
        MobileMotion.bindPress(clearFilterBtn, 0.94f);
        LinearLayout.LayoutParams cfLp = new LinearLayout.LayoutParams(-2, -2);
        cfLp.gravity = Gravity.CENTER_HORIZONTAL;
        cfLp.bottomMargin = a.dp(14);
        body.addView(clearFilterBtn, cfLp);

        final TextView recoverSwitchBtn = a.text("切换其他片源", 13, p.textPrimary);
        recoverSwitchBtn.setTypeface(null, Typeface.BOLD);
        recoverSwitchBtn.setGravity(Gravity.CENTER);
        recoverSwitchBtn.setPadding(a.dp(18), a.dp(9), a.dp(18), a.dp(9));
        recoverSwitchBtn.setBackground(MobileTheme.cardBg(a, 999));
        if (!p.isDark) UiCompat.setElevation(recoverSwitchBtn, a.dp(2f));
        recoverSwitchBtn.setVisibility(View.GONE);
        MobileMotion.bindPress(recoverSwitchBtn, 0.94f);
        recoverSwitchBtn.setOnClickListener(v -> shell.showQuickSourceAndModeSheet());
        LinearLayout.LayoutParams recLp = new LinearLayout.LayoutParams(-2, -2);
        recLp.gravity = Gravity.CENTER_HORIZONTAL;
        recLp.bottomMargin = a.dp(14);
        body.addView(recoverSwitchBtn, recLp);

        final LinearLayout panSearchHost = a.vertical();
        panSearchHost.setPadding(initHomeHorizPadPx, a.dp(10), initHomeHorizPadPx, a.dp(16));
        panSearchHost.setVisibility(View.GONE);
        body.addView(panSearchHost, new LinearLayout.LayoutParams(-1, -2));

        shell.onSourceRejected =
                reason -> {
                    panSearchHost.setVisibility(View.GONE);
                    statusView.setVisibility(View.VISIBLE);
                    statusView.setText(reason);
                    clearFilterBtn.setVisibility(View.GONE);
                    recoverSwitchBtn.setVisibility(View.VISIBLE);
                };

        final LinearLayout gridWrap = a.vertical();
        gridWrap.setPadding(initHomeHorizPadPx, a.dp(2), initHomeHorizPadPx, 0);
        body.addView(gridWrap, new LinearLayout.LayoutParams(-1, -2));

        // Automatic infinite-scroll footer: no manual "Load More" button; stays hidden while idle,
        // displays a subtle status while auto-fetching the next page, and offers a quiet inline
        // retry only if a subsequent page request fails.
        final TextView pagingFooter = a.text("", 12f, p.textTertiary);
        pagingFooter.setTag("home-paging-footer");
        pagingFooter.setGravity(Gravity.CENTER);
        pagingFooter.setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(10));
        pagingFooter.setVisibility(View.GONE);
        body.addView(pagingFooter, new LinearLayout.LayoutParams(-1, -2));

        final boolean isConfigSiteFinal = SourceController.isConfigOrNetdiskSite(initialSite);
        final List<Cms.Category> categories = new ArrayList<>();
        final List<Cms.Video> currentVideos = new ArrayList<>();
        final Set<String> seenVideoKeys = new HashSet<>();
        final String[] filterSchemaHolder = {"{}"};
        final int[] requestedPage = {1};
        final int[] loadedPage = {0};
        final int[] totalPages = {1};
        final boolean[] hasExplicitPageCount = {false};
        final String[] homePagingCatId = {""};
        final boolean[] homeFromFirstCatFallback = {false};
        final boolean[] loadingMore = {false};
        final boolean[] pageLoaded = {false};
        final boolean[] exhausted = {false};
        final boolean[] failedNextPage = {false};
        final int[] lastRawFreshCount = {0};
        final int[] consecutiveEmptyFilterPages = {0};
        final int[] reqId = {0};
        final int[] lastFilterBadgeCount = {0};
        final Runnable[] fetchListing = new Runnable[1];

        final Runnable syncPagingFooter =
                () -> {
                    if (gridWrap.getVisibility() != View.VISIBLE || isConfigSiteFinal) {
                        pagingFooter.setVisibility(View.GONE);
                        pagingFooter.setOnClickListener(null);
                        return;
                    }
                    if (loadingMore[0]) {
                        pagingFooter.setText("正在加载更多资源…");
                        pagingFooter.setTextColor(p.textTertiary);
                        pagingFooter.setOnClickListener(null);
                        pagingFooter.setVisibility(View.VISIBLE);
                    } else if (failedNextPage[0]) {
                        pagingFooter.setText("第 " + (loadedPage[0] + 1) + " 页加载失败 · 点此重试");
                        pagingFooter.setTextColor(p.accent);
                        pagingFooter.setOnClickListener(
                                v -> {
                                    failedNextPage[0] = false;
                                    requestedPage[0] = loadedPage[0] + 1;
                                    fetchListing[0].run();
                                });
                        pagingFooter.setVisibility(View.VISIBLE);
                    } else if (!selectedFilters.isEmpty()
                            && consecutiveEmptyFilterPages[0] >= 4
                            && !exhausted[0]) {
                        pagingFooter.setText("已筛选至第 " + loadedPage[0] + " 页 · 点此继续加载");
                        pagingFooter.setTextColor(p.accent);
                        pagingFooter.setOnClickListener(
                                v -> {
                                    consecutiveEmptyFilterPages[0] = 0;
                                    requestedPage[0] = loadedPage[0] + 1;
                                    fetchListing[0].run();
                                });
                        pagingFooter.setVisibility(View.VISIBLE);
                    } else if (exhausted[0] && loadedPage[0] > 1 && !currentVideos.isEmpty()) {
                        pagingFooter.setText("— 已加载全部资源 —");
                        pagingFooter.setTextColor(p.textTertiary);
                        pagingFooter.setOnClickListener(null);
                        pagingFooter.setVisibility(View.VISIBLE);
                    } else {
                        pagingFooter.setVisibility(View.GONE);
                        pagingFooter.setOnClickListener(null);
                    }
                };

        final Runnable resetPagingState =
                () -> {
                    seenVideoKeys.clear();
                    loadedPage[0] = 0;
                    totalPages[0] = 1;
                    hasExplicitPageCount[0] = false;
                    homePagingCatId[0] = "";
                    homeFromFirstCatFallback[0] = false;
                    loadingMore[0] = false;
                    pageLoaded[0] = false;
                    exhausted[0] = false;
                    failedNextPage[0] = false;
                    lastRawFreshCount[0] = 0;
                    consecutiveEmptyFilterPages[0] = 0;
                    pagingFooter.setVisibility(View.GONE);
                    pagingFooter.setOnClickListener(null);
                };

        final Runnable maybeAutoLoadNextPage =
                () -> {
                    if (a.isFinishing()
                            || !UiCompat.isAttached(sv)
                            || sv.getChildCount() == 0
                            || gridWrap.getVisibility() != View.VISIBLE) {
                        return;
                    }
                    if (!selectedFilters.isEmpty() && consecutiveEmptyFilterPages[0] >= 4) {
                        return;
                    }
                    if (sv.getScrollY() <= 0 && loadedPage[0] >= 3) {
                        return;
                    }
                    boolean categoryMode =
                            !selectedCategoryId.isEmpty() || homeFromFirstCatFallback[0];
                    int minBatch = loadedPage[0] <= 1 ? 6 : 1;
                    boolean allowImplicit = categoryMode && lastRawFreshCount[0] >= minBatch;
                    if (!canAutoLoadNextPage(
                            isConfigSiteFinal,
                            pageLoaded[0],
                            loadingMore[0],
                            exhausted[0],
                            failedNextPage[0],
                            loadedPage[0],
                            totalPages[0],
                            hasExplicitPageCount[0],
                            allowImplicit,
                            lastRawFreshCount[0])) {
                        return;
                    }
                    View scrollChild = sv.getChildAt(0);
                    int thresholdPx = Math.max(a.dp(320), sv.getHeight() / 2);
                    if (!isNearScrollBottom(
                            sv.getScrollY(),
                            sv.getHeight(),
                            scrollChild.getBottom(),
                            thresholdPx)) {
                        return;
                    }
                    requestedPage[0] = loadedPage[0] + 1;
                    fetchListing[0].run();
                };
        maybeAutoLoadNextPageRef[0] = maybeAutoLoadNextPage;

        final Runnable rebuildChips =
                new Runnable() {
                    @Override
                    public void run() {
                        catRow.removeAllViews();
                        addCatChip(
                                a,
                                catRow,
                                "推荐",
                                "",
                                selectedCategoryId.isEmpty(),
                                () -> {
                                    selectedCategoryId = "";
                                    requestedPage[0] = 1;
                                    run();
                                    fetchListing[0].run();
                                });
                        for (final Cms.Category c : categories) {
                            addCatChip(
                                    a,
                                    catRow,
                                    c.name,
                                    c.id,
                                    c.id.equals(selectedCategoryId),
                                    () -> {
                                        selectedCategoryId = c.id;
                                        requestedPage[0] = 1;
                                        run();
                                        fetchListing[0].run();
                                    });
                        }
                        String targetCat =
                                selectedCategoryId.isEmpty() && !categories.isEmpty()
                                        ? categories.get(0).id
                                        : selectedCategoryId;
                        final List<VideoFilters.Definition> activeDefs =
                                VideoFilters.definitions(
                                        filterSchemaHolder[0], targetCat, currentVideos);
                        filterBtn.setVisibility(
                                activeDefs != null && !activeDefs.isEmpty()
                                        ? View.VISIBLE
                                        : View.GONE);
                        int activeFilterCount =
                                MobileFilterSheet.countActiveSelections(
                                        activeDefs, selectedFilters);
                        if (activeFilterCount > 0) {
                            filterBtn.setBackground(MobileTheme.pillBg(a, true, 999));
                            filterIcon.setTint(p.accent);
                            filterIcon.setFilled(true);
                            filterText.setTextColor(p.accent);
                            filterCountBadge.setText(String.valueOf(activeFilterCount));
                            filterCountBadge.setTextColor(p.accentOnFill);
                            filterCountBadge.setBackground(MobileTheme.accentPillBg(a, 999));
                            filterCountBadge.setVisibility(View.VISIBLE);
                            if (activeFilterCount != lastFilterBadgeCount[0]) {
                                MobileMotion.popBounce(filterCountBadge);
                            }
                        } else {
                            filterBtn.setBackground(MobileTheme.cardBg(a, 999));
                            filterIcon.setTint(p.textPrimary);
                            filterIcon.setFilled(false);
                            filterText.setTextColor(p.textPrimary);
                            filterCountBadge.setVisibility(View.GONE);
                        }
                        lastFilterBadgeCount[0] = activeFilterCount;
                        filterBtn.setOnClickListener(
                                v -> {
                                    if (activeDefs == null || activeDefs.isEmpty()) return;
                                    VideoFilterDialog.show(
                                            a,
                                            activeDefs,
                                            selectedFilters,
                                            () -> {
                                                if (selectedCategoryId.isEmpty()
                                                        && !categories.isEmpty()) {
                                                    selectedCategoryId = categories.get(0).id;
                                                }
                                                requestedPage[0] = 1;
                                                run();
                                                fetchListing[0].run();
                                            });
                                });
                    }
                };

        clearFilterBtn.setOnClickListener(
                v -> {
                    MobileFilterSheet.resetSelections(selectedFilters);
                    requestedPage[0] = 1;
                    rebuildChips.run();
                    fetchListing[0].run();
                });

        final Cms.Site curatedHeroSite = MobileCuratedDiscovery.curatedSiteSentinel();
        final String[] lastCuratedHeroSig = {""};
        final int[] customHeroReqSerial = {0};
        final Runnable[] mountHeroItemsRef = {null};
        mountHeroItemsRef[0] =
                () -> {
                    ++customHeroReqSerial[0];
                    final Cms.Site site = siteRef[0];
                    boolean heroAllowedNow =
                            MobileHomeSections.isVisible(a, MobileHomeSections.ID_HERO_BILLBOARD);
                    if (a.privateMode || !heroAllowedNow) {
                        return;
                    }
                    final MobileHeroRecommendConfig.Config heroCfg =
                            MobileHeroRecommendConfig.load(a);
                    final Cms.Site customHeroSite =
                            MobileHeroRecommendConfig.resolveEffectiveSite(
                                    heroCfg, a.config, site, a);
                    if (customHeroSite != null) {
                        List<Cms.Video> warmCustom =
                                MobileHeroRecommendConfig.peekCachedSiteHero(
                                        customHeroSite, heroCfg);
                        if (!warmCustom.isEmpty()) {
                            String sig =
                                    heroCfg.signatureKey(site.key)
                                            + "|"
                                            + buildHeroListSignature(warmCustom);
                            if (heroHolder.getChildCount() == 0
                                    || !sig.equals(lastCuratedHeroSig[0])) {
                                lastCuratedHeroSig[0] = sig;
                                MobilePostureLayout.Spec liveSpec = computeHomePostureSpec(shell);
                                int contentPx = resolveHomeStageWidthPx(shell, liveSpec);
                                if (liveSpec != null) {
                                    heroHeightRef[0] = resolveHeroBillboardHeightPx(a, liveSpec);
                                }
                                ImageLoader.detachImageViews(heroHolder);
                                heroHolder.removeAllViews();
                                buildImmersiveHeroBillboard(
                                        shell,
                                        customHeroSite,
                                        warmCustom,
                                        heroHolder,
                                        heroAtmosphereView,
                                        historyWrap,
                                        curatedWrap,
                                        contentPx,
                                        heroHeightRef[0],
                                        applyHeroLayoutMode[0]);
                                applyHeroLayoutMode[0].run();
                            }
                            return;
                        }
                        final int reqIdCustom = ++customHeroReqSerial[0];
                        final String cfgSigSnap = heroCfg.signatureKey(site.key);
                        MobileHeroRecommendConfig.fetchSiteHeroAsync(
                                a,
                                customHeroSite,
                                heroCfg,
                                a.generation,
                                (ownerSite, items) -> {
                                    if (a.isFinishing()
                                            || reqIdCustom != customHeroReqSerial[0]
                                            || page.getParent() != container
                                            || shell.shellRoot != ownerShellRoot
                                            || a.mobileShell != shell) {
                                        return;
                                    }
                                    boolean allowed =
                                            !a.privateMode
                                                    && MobileHomeSections.isVisible(
                                                            a,
                                                            MobileHomeSections.ID_HERO_BILLBOARD);
                                    if (!allowed) return;
                                    Cms.Site renderSite = ownerSite;
                                    List<Cms.Video> renderPool = items;
                                    if (renderPool == null || renderPool.isEmpty()) {
                                        renderSite = curatedHeroSite;
                                        renderPool =
                                                MobileCuratedDiscovery
                                                        .buildConfiguredCuratedHeroItems(
                                                                heroCfg.categories);
                                    }
                                    if (renderPool.isEmpty()) return;
                                    String sig =
                                            cfgSigSnap
                                                    + "|"
                                                    + renderSite.key
                                                    + "|"
                                                    + buildHeroListSignature(renderPool);
                                    if (heroHolder.getChildCount() > 0
                                            && sig.equals(lastCuratedHeroSig[0])) {
                                        return;
                                    }
                                    lastCuratedHeroSig[0] = sig;
                                    MobilePostureLayout.Spec liveSpec =
                                            computeHomePostureSpec(shell);
                                    int contentPx = resolveHomeStageWidthPx(shell, liveSpec);
                                    if (liveSpec != null) {
                                        heroHeightRef[0] =
                                                resolveHeroBillboardHeightPx(a, liveSpec);
                                    }
                                    ImageLoader.detachImageViews(heroHolder);
                                    heroHolder.removeAllViews();
                                    buildImmersiveHeroBillboard(
                                            shell,
                                            renderSite,
                                            renderPool,
                                            heroHolder,
                                            heroAtmosphereView,
                                            historyWrap,
                                            curatedWrap,
                                            contentPx,
                                            heroHeightRef[0],
                                            applyHeroLayoutMode[0]);
                                    applyHeroLayoutMode[0].run();
                                });
                        return;
                    }

                    List<Cms.Video> heroPool =
                            MobileCuratedDiscovery.buildConfiguredCuratedHeroItems(
                                    heroCfg.categories);
                    if (heroPool.isEmpty()) return;
                    String sig =
                            heroCfg.signatureKey(site.key) + "|" + buildHeroListSignature(heroPool);
                    if (heroHolder.getChildCount() > 0 && sig.equals(lastCuratedHeroSig[0])) {
                        return;
                    }
                    lastCuratedHeroSig[0] = sig;
                    MobilePostureLayout.Spec liveSpec = computeHomePostureSpec(shell);
                    int contentPx = resolveHomeStageWidthPx(shell, liveSpec);
                    if (liveSpec != null) {
                        heroHeightRef[0] = resolveHeroBillboardHeightPx(a, liveSpec);
                    }
                    ImageLoader.detachImageViews(heroHolder);
                    heroHolder.removeAllViews();
                    buildImmersiveHeroBillboard(
                            shell,
                            curatedHeroSite,
                            heroPool,
                            heroHolder,
                            heroAtmosphereView,
                            historyWrap,
                            curatedWrap,
                            contentPx,
                            heroHeightRef[0],
                            applyHeroLayoutMode[0]);
                    applyHeroLayoutMode[0].run();
                };
        final Runnable syncCuratedHero = mountHeroItemsRef[0];

        final Runnable[] refreshCuratedRef = {null};
        final Runnable debouncedCuratedRefresh =
                () -> {
                    if (a.isFinishing()
                            || page.getParent() != container
                            || shell.shellRoot != ownerShellRoot
                            || a.mobileShell != shell) {
                        return;
                    }
                    syncCuratedHero.run();
                    if (curatedWrap.getVisibility() == View.VISIBLE) {
                        final int savedScrollY = sv.getScrollY();
                        boolean curatedIsFirst = historyWrap.getVisibility() != View.VISIBLE;
                        boolean hasHero = heroHolder.getChildCount() > 0;
                        MobileCuratedSection.renderInto(
                                a,
                                curatedWrap,
                                true,
                                hasHero && curatedIsFirst,
                                MobileHomeSections.visibleCuratedIds(a),
                                shell.getContentStageWidthPx());
                        if (hasHero && curatedIsFirst) {
                            Object liveAtmoObj = heroHolder.getTag();
                            if (liveAtmoObj instanceof Integer) {
                                boolean lightInk =
                                        useLightInkForHeroAtmo((Integer) liveAtmoObj, p.isDark);
                                MobileCuratedSection.applyFirstHeaderInk(
                                        curatedWrap, p, true, lightInk);
                            }
                        }
                        if (savedScrollY > 0) {
                            sv.post(
                                    () -> {
                                        if (sv.getScrollY() == 0) {
                                            sv.scrollTo(0, savedScrollY);
                                        }
                                    });
                        }
                    }
                };
        refreshCuratedRef[0] =
                () -> {
                    a.ui.removeCallbacks(debouncedCuratedRefresh);
                    a.ui.postDelayed(debouncedCuratedRefresh, 160L);
                };

        final int[] lastGridColsRef = {-1};
        sActiveHomeGridReflower =
                () -> {
                    if (a.isFinishing()
                            || !UiCompat.isAttached(page)
                            || page.getParent() != container) {
                        return;
                    }
                    int livePad = resolveHomeHorizontalPadPx(a, shell);
                    sourceCatalogHeader.setPadding(livePad, a.dp(14), livePad, a.dp(6));
                    categoryBarWrap.setPadding(livePad, a.dp(2), livePad, a.dp(8));
                    panSearchHost.setPadding(livePad, a.dp(10), livePad, a.dp(16));
                    gridWrap.setPadding(livePad, a.dp(2), livePad, 0);
                    if (historyWrap.getVisibility() == View.VISIBLE) {
                        renderContinueWatchingStrip(a, shell, historyWrap);
                    }
                    if (!currentVideos.isEmpty() && gridWrap.getVisibility() == View.VISIBLE) {
                        MobilePostureLayout.Spec gSpec = computeHomePostureSpec(shell);
                        int cPx = resolveHomeStageWidthPx(shell, gSpec);
                        float cDp =
                                cPx / Math.max(1f, a.getResources().getDisplayMetrics().density);
                        int newCols =
                                resolvePosterColumns(
                                        cDp,
                                        a.isPortrait(),
                                        a.prefs.getInt(Prefs.MOBILE_POSTER_DENSITY, 1));
                        if (newCols != lastGridColsRef[0]) {
                            lastGridColsRef[0] = newCols;
                            ImageLoader.detachImageViews(gridWrap);
                            gridWrap.removeAllViews();
                            presentVideos(
                                    shell,
                                    siteRef[0],
                                    new ArrayList<>(currentVideos),
                                    heroHolder,
                                    heroAtmosphereView,
                                    historyWrap,
                                    curatedWrap,
                                    gridWrap,
                                    false,
                                    heroHeightRef[0],
                                    applyHeroLayoutMode[0]);
                        }
                    }
                };

        // Recovery card when the user turns off every single Home section
        final LinearLayout allHiddenRecovery = buildAllSectionsHiddenCard(shell);
        allHiddenRecovery.setVisibility(View.GONE);
        body.addView(allHiddenRecovery, new LinearLayout.LayoutParams(-1, -2));

        final HomeScreen.Snapshot[] coldDiskHolder = {null};
        fetchListing[0] =
                () -> {
                    final Cms.Site site = siteRef[0];
                    final int myReq = ++reqId[0];
                    final int pageToLoad = Math.max(1, requestedPage[0]);
                    final String catId = selectedCategoryId;
                    final int savedScrollBeforeCatSwitch =
                            (pageToLoad == 1 && sv.getScrollY() > 0) ? sv.getScrollY() : 0;
                    if (pageToLoad == 1 && savedScrollBeforeCatSwitch > 0) {
                        int lockMinH =
                                gridWrap.getHeight() > 0
                                        ? Math.max(a.dp(360), gridWrap.getHeight())
                                        : Math.max(a.dp(420), sv.getHeight());
                        gridWrap.setMinimumHeight(lockMinH);
                    }
                    boolean heroAllowed =
                            !isConfigSiteFinal
                                    && MobileHomeSections.isVisible(
                                            a, MobileHomeSections.ID_HERO_BILLBOARD);
                    boolean showHistory =
                            !isConfigSiteFinal
                                    && MobileHomeSections.isVisible(
                                            a, MobileHomeSections.ID_WATCH_HISTORY)
                                    && !a.watchHistory().isEmpty();
                    if (showHistory
                            && (historyWrap.getChildCount() == 0
                                    || !Long.valueOf(WatchHistory.revision())
                                            .equals(historyWrap.getTag()))) {
                        renderContinueWatchingStrip(a, shell, historyWrap);
                    }
                    historyWrap.setVisibility(showHistory ? View.VISIBLE : View.GONE);
                    List<String> enabledCurated = MobileHomeSections.visibleCuratedIds(a);
                    boolean showCurated =
                            !isConfigSiteFinal && !a.privateMode && !enabledCurated.isEmpty();
                    curatedWrap.setVisibility(showCurated ? View.VISIBLE : View.GONE);
                    boolean showSourceCatalog =
                            isConfigSiteFinal
                                    || !catId.isEmpty()
                                    || MobileHomeSections.isVisible(
                                            a, MobileHomeSections.ID_SOURCE_UPDATES);
                    int livePadH = resolveHomeHorizontalPadPx(a, shell);
                    sourceCatalogHeader.setPadding(livePadH, a.dp(14), livePadH, a.dp(6));
                    categoryBarWrap.setPadding(livePadH, a.dp(2), livePadH, a.dp(8));
                    gridWrap.setPadding(livePadH, a.dp(2), livePadH, 0);
                    sourceCatalogHeader.setVisibility(showSourceCatalog ? View.VISIBLE : View.GONE);
                    categoryBarWrap.setVisibility(showSourceCatalog ? View.VISIBLE : View.GONE);
                    gridWrap.setVisibility(showSourceCatalog ? View.VISIBLE : View.GONE);
                    boolean allOff =
                            !isConfigSiteFinal
                                    && catId.isEmpty()
                                    && MobileHomeSections.areAllHidden(a, true);
                    allHiddenRecovery.setVisibility(allOff ? View.VISIBLE : View.GONE);
                    boolean useCuratedHero = !isConfigSiteFinal && !a.privateMode && heroAllowed;
                    if (showCurated || useCuratedHero) {
                        MobileCuratedDiscovery.hydrateFromDiskIfNeeded(a);
                    }
                    if (useCuratedHero) {
                        syncCuratedHero.run();
                    } else if (!heroAllowed) {
                        lastCuratedHeroSig[0] = "";
                        if (heroHolder.getChildCount() > 0) {
                            ImageLoader.detachImageViews(heroHolder);
                            heroHolder.removeAllViews();
                            applyHeroLayoutMode[0].run();
                        }
                    }
                    if (showCurated) {
                        boolean heroMounted = heroHolder.getChildCount() > 0;
                        boolean curatedOverHero = heroMounted && !showHistory;
                        MobileCuratedSection.renderInto(
                                a,
                                curatedWrap,
                                true,
                                curatedOverHero,
                                enabledCurated,
                                shell.getContentStageWidthPx());
                        if (curatedOverHero) {
                            Object liveAtmoObj = heroHolder.getTag();
                            if (liveAtmoObj instanceof Integer) {
                                boolean lightInk =
                                        useLightInkForHeroAtmo((Integer) liveAtmoObj, p.isDark);
                                MobileCuratedSection.applyFirstHeaderInk(
                                        curatedWrap, p, true, lightInk);
                            }
                        }
                    } else {
                        ImageLoader.detachImageViews(curatedWrap);
                        curatedWrap.removeAllViews();
                    }
                    if (showCurated || useCuratedHero) {
                        MobileCuratedDiscovery.fetchAllAsync(a, a.generation, refreshCuratedRef[0]);
                    }
                    if (!showSourceCatalog) {
                        resetPagingState.run();
                        statusView.setVisibility(View.GONE);
                        clearFilterBtn.setVisibility(View.GONE);
                        recoverSwitchBtn.setVisibility(View.GONE);
                        if (!heroAllowed) {
                            ImageLoader.detachImageViews(heroHolder);
                            heroHolder.removeAllViews();
                            applyHeroLayoutMode[0].run();
                            return;
                        }
                        if (useCuratedHero) {
                            return;
                        }
                    }

                    final boolean isConfigSite = isConfigSiteFinal;
                    if (pageToLoad == 1) {
                        resetPagingState.run();
                    }

                    // Instant in-memory snapshot hit for page 1 home (skip for Config Center sites
                    // so live account / switch / mode badges are never served stale!)
                    if (!isConfigSite && catId.isEmpty() && pageToLoad == 1) {
                        HomeScreen.Snapshot cached = a.homeData.get(site.key);
                        if (cached != null
                                && !cached.videos.isEmpty()
                                && hasAnyPoster(cached.videos)) {
                            ImageLoader.detachImageViews(gridWrap);
                            gridWrap.removeAllViews();
                            if (!useCuratedHero) {
                                ImageLoader.detachImageViews(heroHolder);
                                heroHolder.removeAllViews();
                            }
                            clearFilterBtn.setVisibility(View.GONE);
                            recoverSwitchBtn.setVisibility(View.GONE);
                            panSearchHost.setVisibility(View.GONE);
                            statusView.setOnClickListener(null);
                            statusView.setVisibility(View.GONE);
                            categories.clear();
                            categories.addAll(cached.categories);
                            currentVideos.clear();
                            List<Cms.Video> dedupCached =
                                    filterUnseenVideos(cached.videos, seenVideoKeys);
                            currentVideos.addAll(dedupCached);
                            filterSchemaHolder[0] = cached.filterSchema;
                            loadedPage[0] = 1;
                            totalPages[0] = Math.max(1, cached.pages);
                            hasExplicitPageCount[0] =
                                    cached.hasExplicitPageCount || cached.pages > 1;
                            homePagingCatId[0] =
                                    cached.pagingCategoryId == null ? "" : cached.pagingCategoryId;
                            homeFromFirstCatFallback[0] = cached.fromFirstCategoryFallback;
                            lastRawFreshCount[0] = dedupCached.size();
                            pageLoaded[0] = true;
                            exhausted[0] =
                                    dedupCached.isEmpty()
                                            || (hasExplicitPageCount[0]
                                                    && loadedPage[0] >= totalPages[0]);
                            rebuildChips.run();
                            if (dedupCached.isEmpty()
                                    && PanSearchSupport.isSearchOnlyEmptyState(
                                            site, categories, dedupCached)) {
                                panSearchHost.removeAllViews();
                                panSearchHost.addView(
                                        buildInSitePanSearchCard(a, site, shell),
                                        new LinearLayout.LayoutParams(-1, -2));
                                panSearchHost.setVisibility(View.VISIBLE);
                            } else if (dedupCached.isEmpty()) {
                                statusView.setText("当前分类暂无内容");
                                statusView.setVisibility(View.VISIBLE);
                            }
                            presentVideos(
                                    shell,
                                    site,
                                    dedupCached,
                                    heroHolder,
                                    heroAtmosphereView,
                                    historyWrap,
                                    curatedWrap,
                                    gridWrap,
                                    a.privateMode,
                                    heroHeightRef[0],
                                    applyHeroLayoutMode[0]);
                            gridWrap.setMinimumHeight(0);
                            applyHeroLayoutMode[0].run();
                            syncPagingFooter.run();
                            if (savedScrollBeforeCatSwitch > 0) {
                                sv.post(() -> sv.scrollTo(0, savedScrollBeforeCatSwitch));
                            }
                            sv.post(maybeAutoLoadNextPage);
                            return;
                        }
                    }

                    // Cold-start disk snapshot: render cached Immersive Hero + catalog IMMEDIATELY
                    // on frame 1, then silently refresh from network in the background.
                    final HomeScreen.Snapshot coldDisk =
                            (catId.isEmpty() && pageToLoad == 1) ? coldDiskHolder[0] : null;
                    coldDiskHolder[0] = null;
                    final boolean displayedColdCache =
                            coldDisk != null
                                    && !coldDisk.videos.isEmpty()
                                    && hasAnyPoster(coldDisk.videos);
                    final List<Cms.Video> coldSnapshotVideos =
                            displayedColdCache
                                    ? new ArrayList<>(coldDisk.videos)
                                    : java.util.Collections.emptyList();

                    if (displayedColdCache) {
                        ImageLoader.detachImageViews(gridWrap);
                        gridWrap.removeAllViews();
                        if (!useCuratedHero) {
                            ImageLoader.detachImageViews(heroHolder);
                            heroHolder.removeAllViews();
                        }
                        clearFilterBtn.setVisibility(View.GONE);
                        recoverSwitchBtn.setVisibility(View.GONE);
                        panSearchHost.setVisibility(View.GONE);
                        statusView.setOnClickListener(null);
                        statusView.setVisibility(View.GONE);
                        categories.clear();
                        categories.addAll(coldDisk.categories);
                        currentVideos.clear();
                        List<Cms.Video> dedupCold =
                                filterUnseenVideos(coldDisk.videos, seenVideoKeys);
                        currentVideos.addAll(dedupCold);
                        filterSchemaHolder[0] = coldDisk.filterSchema;
                        loadedPage[0] = 1;
                        totalPages[0] = Math.max(1, coldDisk.pages);
                        hasExplicitPageCount[0] =
                                coldDisk.hasExplicitPageCount || coldDisk.pages > 1;
                        homePagingCatId[0] =
                                coldDisk.pagingCategoryId == null ? "" : coldDisk.pagingCategoryId;
                        homeFromFirstCatFallback[0] = coldDisk.fromFirstCategoryFallback;
                        lastRawFreshCount[0] = dedupCold.size();
                        rebuildChips.run();
                        presentVideos(
                                shell,
                                site,
                                dedupCold,
                                heroHolder,
                                heroAtmosphereView,
                                historyWrap,
                                curatedWrap,
                                gridWrap,
                                a.privateMode,
                                heroHeightRef[0],
                                applyHeroLayoutMode[0]);
                        applyHeroLayoutMode[0].run();
                    } else if (pageToLoad == 1) {
                        ImageLoader.detachImageViews(gridWrap);
                        gridWrap.removeAllViews();
                        if (!useCuratedHero) {
                            ImageLoader.detachImageViews(heroHolder);
                            heroHolder.removeAllViews();
                            applyHeroLayoutMode[0].run();
                        }
                        clearFilterBtn.setVisibility(View.GONE);
                        recoverSwitchBtn.setVisibility(View.GONE);
                        panSearchHost.setVisibility(View.GONE);
                        statusView.setOnClickListener(null);
                        statusView.setVisibility(View.VISIBLE);
                        statusView.setText("正在加载片单…");
                    } else {
                        loadingMore[0] = true;
                        failedNextPage[0] = false;
                        syncPagingFooter.run();
                    }

                    final int ticket = a.generation;
                    final String snapScope = HomeScreen.currentSnapshotScope(a);
                    final String effectiveRequestCatId =
                            catId.isEmpty() ? homePagingCatId[0] : catId;
                    final String targetCatForDefs =
                            catId.isEmpty() && !categories.isEmpty() ? categories.get(0).id : catId;
                    final List<VideoFilters.Definition> defsSnapshot =
                            VideoFilters.definitions(
                                    filterSchemaHolder[0], targetCatForDefs, currentVideos);
                    a.submitPage(
                            () -> {
                                final long loadingGuardToken =
                                        LOADING_GUARD.acquire(
                                                key -> commitLoadingSite(a, key), site.key);
                                try {
                                    SourceEngine eng = a.engine(site);
                                    final List<Cms.Category> parsedCats;
                                    final Cms.Listing listing;
                                    final String homeRaw;
                                    final String resolvedPagingCatId;
                                    final boolean resolvedFromFirstCat;
                                    if (catId.isEmpty() && pageToLoad == 1) {
                                        homeRaw = eng.home();
                                        parsedCats = Cms.categories(homeRaw);
                                        ResolvedHomeListing resolved =
                                                resolveHomeListingWithOrigin(
                                                        eng, site, homeRaw, parsedCats);
                                        listing = resolved.listing;
                                        resolvedPagingCatId = resolved.effectiveCategoryId;
                                        resolvedFromFirstCat = resolved.fromFirstCategoryFallback;
                                    } else {
                                        homeRaw = null;
                                        parsedCats = null;
                                        resolvedPagingCatId = effectiveRequestCatId;
                                        resolvedFromFirstCat = homeFromFirstCatFallback[0];
                                        listing =
                                                Cms.listing(
                                                        eng.category(
                                                                effectiveRequestCatId,
                                                                pageToLoad,
                                                                VideoFilters.remoteValues(
                                                                        defsSnapshot,
                                                                        selectedFilters)));
                                    }
                                    final List<Cms.Video> displayList =
                                            VideoFilters.apply(
                                                    listing.videos, defsSnapshot, selectedFilters);
                                    a.learnTitles(listing.videos);
                                    HomeScreen.Snapshot preparedSnap = null;
                                    if (catId.isEmpty() && pageToLoad == 1) {
                                        List<Cms.Category> snapCats =
                                                parsedCats != null
                                                        ? new ArrayList<>(parsedCats)
                                                        : new ArrayList<>();
                                        preparedSnap =
                                                new HomeScreen.Snapshot(
                                                        displayList,
                                                        snapCats,
                                                        "",
                                                        listing.pageCount);
                                        preparedSnap.filterSchema =
                                                homeRaw != null ? homeRaw : filterSchemaHolder[0];
                                        preparedSnap.pagingCategoryId = resolvedPagingCatId;
                                        preparedSnap.fromFirstCategoryFallback =
                                                resolvedFromFirstCat;
                                        preparedSnap.hasExplicitPageCount =
                                                listing.hasExplicitPageCount
                                                        || listing.pageCount > 1;
                                        if (!isConfigSite
                                                && !a.privateMode
                                                && !displayList.isEmpty()
                                                && (site.api == null
                                                        || !site.api.contains("fixture.test"))) {
                                            HomeScreen.writeDiskSnapshot(
                                                    a, site.key, preparedSnap, ticket, snapScope);
                                        }
                                    }
                                    final HomeScreen.Snapshot freshSnap = preparedSnap;
                                    a.ui.post(
                                            () -> {
                                                if (a.isFinishing()
                                                        || ticket != a.generation
                                                        || myReq != reqId[0]
                                                        || page.getParent() != container
                                                        || shell.shellRoot != ownerShellRoot
                                                        || a.mobileShell != shell) {
                                                    return;
                                                }
                                                loadingMore[0] = false;
                                                failedNextPage[0] = false;
                                                if (catId.isEmpty()
                                                        && pageToLoad == 1
                                                        && freshSnap != null
                                                        && (!displayList.isEmpty()
                                                                || PanSearchSupport.isPanSearchSite(
                                                                        site))) {
                                                    a.homeData.put(site.key, freshSnap);
                                                }
                                                if (pageToLoad == 1
                                                        && displayedColdCache
                                                        && freshSnap != null
                                                        && HomeScreen.sameSnapshotContent(
                                                                coldDisk, freshSnap)) {
                                                    if (homeRaw != null) {
                                                        filterSchemaHolder[0] = homeRaw;
                                                    }
                                                    loadedPage[0] = 1;
                                                    totalPages[0] = Math.max(1, listing.pageCount);
                                                    hasExplicitPageCount[0] =
                                                            listing.hasExplicitPageCount
                                                                    || listing.pageCount > 1;
                                                    homePagingCatId[0] = resolvedPagingCatId;
                                                    homeFromFirstCatFallback[0] =
                                                            resolvedFromFirstCat;
                                                    lastRawFreshCount[0] = listing.videos.size();
                                                    pageLoaded[0] = true;
                                                    exhausted[0] =
                                                            hasExplicitPageCount[0]
                                                                    && loadedPage[0]
                                                                            >= totalPages[0];
                                                    syncPagingFooter.run();
                                                    sv.post(maybeAutoLoadNextPage);
                                                    return;
                                                }
                                                if (pageToLoad == 1) {
                                                    seenVideoKeys.clear();
                                                    currentVideos.clear();
                                                    consecutiveEmptyFilterPages[0] = 0;
                                                    if (displayedColdCache) {
                                                        ImageLoader.detachImageViews(gridWrap);
                                                        gridWrap.removeAllViews();
                                                        if (!useCuratedHero
                                                                && !hasSameHeroLead(
                                                                        coldSnapshotVideos,
                                                                        displayList)) {
                                                            ImageLoader.detachImageViews(
                                                                    heroHolder);
                                                            heroHolder.removeAllViews();
                                                        }
                                                    }
                                                    List<Cms.Video> rawFresh =
                                                            filterUnseenVideos(
                                                                    listing.videos, seenVideoKeys);
                                                    List<Cms.Video> displayFresh =
                                                            VideoFilters.apply(
                                                                    rawFresh,
                                                                    defsSnapshot,
                                                                    selectedFilters);
                                                    currentVideos.addAll(displayFresh);
                                                    lastRawFreshCount[0] = rawFresh.size();
                                                    if (catId.isEmpty()) {
                                                        homePagingCatId[0] = resolvedPagingCatId;
                                                        homeFromFirstCatFallback[0] =
                                                                resolvedFromFirstCat;
                                                        categories.clear();
                                                        if (parsedCats != null)
                                                            categories.addAll(parsedCats);
                                                        if (homeRaw != null)
                                                            filterSchemaHolder[0] = homeRaw;
                                                        if (freshSnap == null
                                                                && (!displayFresh.isEmpty()
                                                                        || PanSearchSupport
                                                                                .isPanSearchSite(
                                                                                        site))) {
                                                            HomeScreen.Snapshot snap =
                                                                    new HomeScreen.Snapshot(
                                                                            displayFresh,
                                                                            new ArrayList<>(
                                                                                    categories),
                                                                            "",
                                                                            listing.pageCount);
                                                            snap.filterSchema =
                                                                    filterSchemaHolder[0];
                                                            snap.pagingCategoryId =
                                                                    resolvedPagingCatId;
                                                            snap.fromFirstCategoryFallback =
                                                                    resolvedFromFirstCat;
                                                            snap.hasExplicitPageCount =
                                                                    listing.hasExplicitPageCount
                                                                            || listing.pageCount
                                                                                    > 1;
                                                            a.homeData.put(site.key, snap);
                                                        }
                                                        rebuildChips.run();
                                                    }
                                                    loadedPage[0] = 1;
                                                    totalPages[0] = Math.max(1, listing.pageCount);
                                                    hasExplicitPageCount[0] =
                                                            listing.hasExplicitPageCount
                                                                    || listing.pageCount > 1;
                                                    pageLoaded[0] = true;
                                                    exhausted[0] =
                                                            rawFresh.isEmpty()
                                                                    || (hasExplicitPageCount[0]
                                                                            && loadedPage[0]
                                                                                    >= totalPages[
                                                                                            0]);
                                                    boolean emptyFirst = displayFresh.isEmpty();
                                                    boolean hasActiveFilters =
                                                            !selectedFilters.isEmpty();
                                                    boolean showPanWorkbench =
                                                            emptyFirst
                                                                    && !hasActiveFilters
                                                                    && PanSearchSupport
                                                                            .isSearchOnlyEmptyState(
                                                                                    site,
                                                                                    categories,
                                                                                    displayFresh);
                                                    if (showPanWorkbench) {
                                                        statusView.setVisibility(View.GONE);
                                                        clearFilterBtn.setVisibility(View.GONE);
                                                        recoverSwitchBtn.setVisibility(View.GONE);
                                                        panSearchHost.removeAllViews();
                                                        panSearchHost.addView(
                                                                buildInSitePanSearchCard(
                                                                        a, site, shell),
                                                                new LinearLayout.LayoutParams(
                                                                        -1, -2));
                                                        panSearchHost.setVisibility(View.VISIBLE);
                                                    } else {
                                                        panSearchHost.setVisibility(View.GONE);
                                                        statusView.setVisibility(
                                                                emptyFirst
                                                                        ? View.VISIBLE
                                                                        : View.GONE);
                                                        recoverSwitchBtn.setVisibility(
                                                                emptyFirst && !hasActiveFilters
                                                                        ? View.VISIBLE
                                                                        : View.GONE);
                                                        if (emptyFirst) {
                                                            statusView.setText(
                                                                    hasActiveFilters
                                                                            ? "当前筛选条件下暂无匹配影片"
                                                                            : "当前片源暂未返回首页片单 ·"
                                                                                    + " 点击重试");
                                                            if (!hasActiveFilters) {
                                                                statusView.setOnClickListener(
                                                                        v -> {
                                                                            a.homeData.remove(
                                                                                    site.key);
                                                                            statusView
                                                                                    .setOnClickListener(
                                                                                            null);
                                                                            statusView.setText(
                                                                                    "正在重新加载片单…");
                                                                            requestedPage[0] = 1;
                                                                            fetchListing[0].run();
                                                                        });
                                                            } else {
                                                                statusView.setOnClickListener(null);
                                                            }
                                                        } else {
                                                            statusView.setOnClickListener(null);
                                                        }
                                                        clearFilterBtn.setVisibility(
                                                                emptyFirst && hasActiveFilters
                                                                        ? View.VISIBLE
                                                                        : View.GONE);
                                                    }
                                                    presentVideos(
                                                            shell,
                                                            site,
                                                            displayFresh,
                                                            heroHolder,
                                                            heroAtmosphereView,
                                                            historyWrap,
                                                            curatedWrap,
                                                            gridWrap,
                                                            true,
                                                            heroHeightRef[0],
                                                            applyHeroLayoutMode[0]);
                                                    gridWrap.setMinimumHeight(
                                                            emptyFirst
                                                                            && savedScrollBeforeCatSwitch
                                                                                    > 0
                                                                    ? Math.max(
                                                                            a.dp(280),
                                                                            sv.getHeight() / 2)
                                                                    : 0);
                                                    applyHeroLayoutMode[0].run();
                                                    syncPagingFooter.run();
                                                    if (savedScrollBeforeCatSwitch > 0) {
                                                        sv.post(
                                                                () ->
                                                                        sv.scrollTo(
                                                                                0,
                                                                                savedScrollBeforeCatSwitch));
                                                    }
                                                    if (!exhausted[0]) {
                                                        sv.post(maybeAutoLoadNextPage);
                                                    }
                                                } else {
                                                    List<Cms.Video> rawFresh =
                                                            filterUnseenVideos(
                                                                    listing.videos, seenVideoKeys);
                                                    List<Cms.Video> displayFresh =
                                                            VideoFilters.apply(
                                                                    rawFresh,
                                                                    defsSnapshot,
                                                                    selectedFilters);
                                                    lastRawFreshCount[0] = rawFresh.size();
                                                    if (rawFresh.isEmpty()) {
                                                        exhausted[0] = true;
                                                        totalPages[0] = Math.max(1, loadedPage[0]);
                                                    } else {
                                                        loadedPage[0] = pageToLoad;
                                                        if (listing.hasExplicitPageCount
                                                                || listing.pageCount > pageToLoad) {
                                                            hasExplicitPageCount[0] = true;
                                                            totalPages[0] =
                                                                    Math.max(
                                                                            pageToLoad,
                                                                            listing.pageCount);
                                                        } else {
                                                            totalPages[0] =
                                                                    Math.max(
                                                                            totalPages[0],
                                                                            pageToLoad);
                                                        }
                                                        if (hasExplicitPageCount[0]
                                                                && loadedPage[0] >= totalPages[0]) {
                                                            exhausted[0] = true;
                                                        }
                                                        if (!displayFresh.isEmpty()) {
                                                            consecutiveEmptyFilterPages[0] = 0;
                                                            currentVideos.addAll(displayFresh);
                                                            presentVideos(
                                                                    shell,
                                                                    site,
                                                                    displayFresh,
                                                                    heroHolder,
                                                                    heroAtmosphereView,
                                                                    historyWrap,
                                                                    curatedWrap,
                                                                    gridWrap,
                                                                    false,
                                                                    heroHeightRef[0],
                                                                    applyHeroLayoutMode[0]);
                                                        } else if (!selectedFilters.isEmpty()) {
                                                            consecutiveEmptyFilterPages[0]++;
                                                        }
                                                    }
                                                    syncPagingFooter.run();
                                                    if (!exhausted[0]) {
                                                        sv.post(maybeAutoLoadNextPage);
                                                    }
                                                }
                                            });
                                } catch (Throwable e) {
                                    if (isBenignLoadCancellation(
                                            e,
                                            a.isFinishing(),
                                            ticket != a.generation
                                                    || myReq != reqId[0]
                                                    || MobileRootShell.activeTab
                                                            != MobileRootShell.TAB_HOME)) {
                                        return;
                                    }
                                    AppLog.w("MobileHomePage", "home/category load failed", e);
                                    a.ui.post(
                                            () -> {
                                                if (a.isFinishing()
                                                        || ticket != a.generation
                                                        || myReq != reqId[0]
                                                        || page.getParent() != container
                                                        || shell.shellRoot != ownerShellRoot
                                                        || a.mobileShell != shell) {
                                                    return;
                                                }
                                                loadingMore[0] = false;
                                                if (pageToLoad > 1) {
                                                    if (catId.isEmpty()
                                                            && !homeFromFirstCatFallback[0]) {
                                                        exhausted[0] = true;
                                                    } else {
                                                        failedNextPage[0] = true;
                                                    }
                                                    syncPagingFooter.run();
                                                    return;
                                                }
                                                if (displayedColdCache) {
                                                    pageLoaded[0] = true;
                                                    a.toast("已展示上次缓存片单，后台刷新失败");
                                                    syncPagingFooter.run();
                                                    sv.post(maybeAutoLoadNextPage);
                                                    return;
                                                }
                                                gridWrap.setMinimumHeight(
                                                        savedScrollBeforeCatSwitch > 0
                                                                ? Math.max(
                                                                        a.dp(280),
                                                                        sv.getHeight() / 2)
                                                                : 0);
                                                clearFilterBtn.setVisibility(View.GONE);
                                                statusView.setVisibility(View.VISIBLE);
                                                statusView.setText(
                                                        SourceController.stageMessage("列表读取失败", e)
                                                                + "（点击重试）");
                                                statusView.setOnClickListener(
                                                        v -> {
                                                            requestedPage[0] = 1;
                                                            fetchListing[0].run();
                                                        });
                                                recoverSwitchBtn.setVisibility(View.VISIBLE);
                                                if (savedScrollBeforeCatSwitch > 0) {
                                                    sv.post(
                                                            () ->
                                                                    sv.scrollTo(
                                                                            0,
                                                                            savedScrollBeforeCatSwitch));
                                                }
                                            });
                                } finally {
                                    LOADING_GUARD.releaseIfOwner(
                                            key -> applyClearLoadingSite(a), loadingGuardToken);
                                }
                            });
                };

        final Runnable hydrateInitialSnapshotForCurrentSite =
                () -> {
                    Cms.Site site = siteRef[0];
                    categories.clear();
                    filterSchemaHolder[0] = "{}";
                    coldDiskHolder[0] = null;
                    HomeScreen.Snapshot initialSnap = a.homeData.get(site.key);
                    if (SourceController.isConfigOrNetdiskSite(site)) {
                        initialSnap = null;
                    }
                    if (initialSnap == null
                            && !SourceController.isConfigOrNetdiskSite(site)
                            && !a.privateMode
                            && (site.api == null || !site.api.contains("fixture.test"))) {
                        HomeScreen.Snapshot diskSnap = HomeScreen.readDiskSnapshot(a, site.key);
                        if (diskSnap != null && !diskSnap.videos.isEmpty()) {
                            coldDiskHolder[0] = diskSnap;
                            initialSnap = diskSnap;
                        }
                    }
                    if (initialSnap != null) {
                        if (initialSnap.categories != null && !initialSnap.categories.isEmpty()) {
                            categories.addAll(initialSnap.categories);
                        }
                        if (initialSnap.filterSchema != null
                                && !initialSnap.filterSchema.isEmpty()) {
                            filterSchemaHolder[0] = initialSnap.filterSchema;
                        }
                    }
                };

        SITE_SWITCHERS.put(
                container,
                nextSite -> {
                    if (nextSite == null
                            || !UiCompat.isAttached(page)
                            || page.getParent() != container
                            || shell.shellRoot != ownerShellRoot
                            || a.mobileShell != shell) {
                        return false;
                    }
                    boolean nextIsConfig = SourceController.isConfigOrNetdiskSite(nextSite);
                    if (nextIsConfig != isConfigSiteFinal) {
                        return false;
                    }
                    siteRef[0] = nextSite;
                    lastSiteKey = nextSite.key;
                    selectedCategoryId = "";
                    selectedFilters.clear();
                    if (!nextIsConfig && nextSite.key != null && !nextSite.key.isEmpty()) {
                        MobileRootShell.rememberLastNonConfigSite(nextSite.key);
                    }
                    scSiteBadge.setText(nextSite.name);
                    shell.setAmbientColor(SeasonParser.defaultAmbientForTitle(nextSite.name));
                    catScroll.scrollTo(0, 0);
                    requestedPage[0] = 1;
                    hydrateInitialSnapshotForCurrentSite.run();
                    rebuildChips.run();
                    fetchListing[0].run();
                    return true;
                });

        shell.reloadCategory =
                () -> {
                    requestedPage[0] = 1;
                    a.homeData.remove(siteRef[0].key);
                    coldDiskHolder[0] = null;
                    fetchListing[0].run();
                };

        hydrateInitialSnapshotForCurrentSite.run();
        rebuildChips.run();
        fetchListing[0].run();
    }

    private static void addCatChip(
            MainActivity a,
            LinearLayout row,
            String label,
            String id,
            boolean active,
            Runnable onTap) {
        MobileTheme.Palette p = MobileTheme.of(a);
        TextView chip = a.text(label, 13f, active ? p.accent : p.textSecondary);
        chip.setTag("home-tab:" + (id.isEmpty() ? "0" : id));
        chip.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
        chip.setPadding(a.dp(14), a.dp(6.5f), a.dp(14), a.dp(6.5f));
        // Opaque Material 3 tonal fill prevents poster bleed-through on active chips
        int chipFill =
                active
                        ? MobileTheme.blend(p.bgCard, p.accent, p.isDark ? 0.24f : 0.14f)
                        : p.pillUnselectedFill;
        chip.setBackground(a.bg(chipFill, 999));
        MobileMotion.bindPress(chip, 0.94f);
        chip.setOnClickListener(v -> onTap.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = a.dp(8);
        row.addView(chip, lp);
    }

    private static void renderContinueWatchingStrip(
            MainActivity a, MobileRootShell shell, LinearLayout parent) {
        ImageLoader.detachImageViews(parent);
        parent.removeAllViews();
        parent.setTag(WatchHistory.revision());
        if (!a.prefs.getBoolean(Prefs.MOBILE_SHOW_HISTORY, true)) {
            parent.setVisibility(View.GONE);
            return;
        }
        List<Cms.Site> availableSites = a.config != null ? a.config.sites : null;
        boolean mergeAcrossSources = CrossSourceHistoryMerger.isEnabled(a);
        List<WatchHistory.Entry> items = a.collapsedWatchHistory(mergeAcrossSources);
        if (items.isEmpty()) {
            parent.setVisibility(View.GONE);
            return;
        }
        parent.setVisibility(View.VISIBLE);

        final int padHPx = resolveHomeHorizontalPadPx(a, shell);
        final boolean largeStage =
                (shell != null ? shell.getContentStageWidthPx() : a.windowWidth()) >= a.dp(600);
        MobileTheme.Palette p = MobileTheme.of(a);
        LinearLayout header = a.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(padHPx, a.dp(4), padHPx, a.dp(8));
        TextView title = a.text("继续观看", 15.5f, p.textPrimary);
        title.setTag("continue-watching-title");
        title.setTypeface(null, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        LinearLayout allBtn = a.row();
        allBtn.setGravity(Gravity.CENTER_VERTICAL);
        TextView allText = a.text("全部", 12.5f, p.textSecondary);
        allText.setTag("continue-watching-all");
        allBtn.addView(allText);
        MobileIcons.IconView allChev =
                MobileIcons.create(a, MobileIcons.IC_CHEVRON_RIGHT, 13f, p.textTertiary);
        allChev.setTag("continue-watching-chev");
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(a.dp(13), a.dp(13));
        acLp.leftMargin = a.dp(2);
        allBtn.addView(allChev, acLp);
        MobileMotion.bindPress(allBtn, 0.94f);
        allBtn.setOnClickListener(v -> MobileLibraryPage.openHistoryAndFavoritesPage(a, false));
        header.addView(allBtn);
        parent.addView(header);

        HorizontalScrollView hsv = new HorizontalScrollView(a);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setPadding(padHPx, 0, padHPx, a.dp(6));
        hsv.setClipToPadding(false);
        LinearLayout row = a.row();
        hsv.addView(row);

        final int storedCleanMode = a.mobilePrefs().getInt(Prefs.EPISODE_CLEAN_MODE, 1);
        final int effectiveCleanMode =
                MobileDetailScreen.effectiveEpisodeCleanMode(
                        storedCleanMode, AiBetaGate.isUnlocked(a));
        int limit = Math.min(24, items.size());
        for (int i = 0; i < limit; i++) {
            final WatchHistory.Entry e = items.get(i);
            final String displayTitle =
                    (e.title != null && !e.title.trim().isEmpty())
                            ? e.title.trim()
                            : ((e.episode != null && !e.episode.trim().isEmpty())
                                    ? e.episode.trim()
                                    : (e.id != null && !e.id.trim().isEmpty()
                                            ? e.id.trim()
                                            : "未命名影片"));
            LinearLayout card = a.row();
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(a.dp(9), a.dp(9), a.dp(12), a.dp(9));
            card.setBackground(MobileTheme.cardBg(a, 16));
            if (!p.isDark) UiCompat.setElevation(card, a.dp(2f));
            MobileMotion.bindPress(card, 0.97f);
            card.setOnClickListener(v -> a.resumeHistory(e));
            card.setOnLongClickListener(
                    v -> {
                        MobileBottomSheet.showConfirm(
                                a,
                                "移除续播记录？",
                                "将从继续观看列表中移除「" + displayTitle + "」，不会影响已收藏影片。",
                                "移除",
                                true,
                                () ->
                                        CloudSyncDialog.removeHistoriesWithTombstone(
                                                a,
                                                CrossSourceHistoryMerger.matchingKeysForRemoval(
                                                        a.watchHistory(),
                                                        e,
                                                        availableSites,
                                                        mergeAcrossSources),
                                                () -> {
                                                    if (shell == null
                                                            || !shell
                                                                    .refreshHomeHistoryInPlaceAndPill()) {
                                                        renderContinueWatchingStrip(
                                                                a, shell, parent);
                                                    }
                                                }));
                        return true;
                    });

            ImageView pic = new ImageView(a);
            pic.setScaleType(ImageView.ScaleType.CENTER_CROP);
            pic.setBackground(MobileTheme.subtleBg(a, 10));
            pic.setClipToOutline(true);
            if (e.poster != null && !e.poster.isEmpty()) a.poster(e.poster, pic);
            LinearLayout.LayoutParams pLp =
                    new LinearLayout.LayoutParams(
                            a.dp(largeStage ? 50 : 44), a.dp(largeStage ? 68 : 60));
            pLp.rightMargin = a.dp(11);
            card.addView(pic, pLp);

            LinearLayout col = a.vertical();
            TextView t = a.text(displayTitle, largeStage ? 14f : 13.5f, p.textPrimary);
            t.setTypeface(null, Typeface.BOLD);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(t);

            String rawSub = a.historyLabel(e);
            TextView sub =
                    a.text(
                            formatCleanHistoryLabel(
                                    rawSub, e.episode, e.title, e.index, effectiveCleanMode),
                            11.5f,
                            p.textSecondary);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setPadding(0, a.dp(3), 0, a.dp(6));
            col.addView(sub);

            float frac =
                    e.duration > 0
                            ? Math.max(0.05f, Math.min(1f, e.position / (float) e.duration))
                            : 0.2f;
            int barWidthPx = a.dp(largeStage ? 162 : 136);
            FrameLayout barTrack = new FrameLayout(a);
            barTrack.setBackground(MobileTheme.subtleBg(a, 999));
            View barFill = new View(a);
            barFill.setBackground(a.bg(p.accent, 999));
            barTrack.addView(
                    barFill, new FrameLayout.LayoutParams(Math.round(barWidthPx * frac), -1));
            col.addView(barTrack, new LinearLayout.LayoutParams(barWidthPx, a.dp(3.5f)));

            card.addView(col, new LinearLayout.LayoutParams(a.dp(largeStage ? 170 : 144), -2));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
            cLp.rightMargin = a.dp(10);
            row.addView(card, cLp);
        }
        parent.addView(hsv, new LinearLayout.LayoutParams(-1, -2));
    }

    /** Cleans raw netdisk/CMS filenames in watch-history subtitles while keeping time progress. */
    static String formatCleanHistorySubtitle(MainActivity a, WatchHistory.Entry e) {
        if (e == null) return "";
        String raw = a != null ? a.historyLabel(e) : "";
        int storedCleanMode = a != null ? a.mobilePrefs().getInt(Prefs.EPISODE_CLEAN_MODE, 1) : 1;
        int cleanMode =
                MobileDetailScreen.effectiveEpisodeCleanMode(
                        storedCleanMode, a != null && AiBetaGate.isUnlocked(a));
        return formatCleanHistoryLabel(raw, e.episode, e.title, e.index, cleanMode);
    }

    private static final java.util.regex.Pattern HISTORY_FILE_EXT_PATTERN =
            java.util.regex.Pattern.compile(
                    "(?i).*\\.(?:mkv|mp4|ts|flv|avi|mov|m3u8|webm|iso|rmvb)$");
    private static final java.util.regex.Pattern HISTORY_SXXEXX_PATTERN =
            java.util.regex.Pattern.compile("(?i)^S\\d{2}E\\d{2}.*");
    private static final java.util.regex.Pattern HISTORY_ASCII_TOKEN_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9._\\-\\s]+$");

    /**
     * Pure-JVM helper cleaning raw netdisk/CMS filenames (e.g. {@code [3.63GB] M- 4K.mkv}) inside
     * watch-history subtitles while preserving playback progress ({@code 00:42 / 1:30:48}).
     */
    static String formatCleanHistoryLabel(
            String rawLabel, String episode, String title, int index, int cleanMode) {
        String raw = rawLabel == null ? "" : rawLabel;
        if (cleanMode == 0 || episode == null || episode.trim().isEmpty()) {
            return raw;
        }
        String epTrim = episode.trim();
        EpisodeNameCleaner.CleanedEpisode cleaned =
                EpisodeNameCleaner.clean(epTrim, title, index + 1);
        String epLabel =
                cleaned != null && cleaned.shortLabel != null && !cleaned.shortLabel.isEmpty()
                        ? cleaned.shortLabel.trim()
                        : epTrim;
        boolean lookedLikeFile =
                epTrim.startsWith("[") || HISTORY_FILE_EXT_PATTERN.matcher(epTrim).matches();
        if (lookedLikeFile
                && !epLabel.startsWith("第 ")
                && !HISTORY_SXXEXX_PATTERN.matcher(epLabel).matches()) {
            if (epLabel.length() <= 2 || HISTORY_ASCII_TOKEN_PATTERN.matcher(epLabel).matches()) {
                epLabel = index <= 0 ? "正片" : ("第 " + (index + 1) + " 集");
            }
        }
        if (epLabel.equals(epTrim)) {
            return raw;
        }
        String timePart = "";
        int sep = raw.lastIndexOf(" · ");
        if (sep >= 0) {
            timePart = raw.substring(sep);
        }
        return epLabel + timePart;
    }

    /**
     * Pure-JVM helper computing Home poster-wall column count from {@link
     * Prefs#MOBILE_POSTER_DENSITY} ({@code 0 = 紧凑}, {@code 1 = 标准}, {@code 2 = 宽敞}) and the
     * effective content width in dp (after subtracting any tablet landscape side rail).
     */
    static int resolvePosterColumns(float contentWidthDp, boolean portrait, int densityPref) {
        boolean wide = contentWidthDp >= 560f || !portrait;
        boolean wideFoldPortrait = portrait && contentWidthDp >= 430f && contentWidthDp < 560f;
        int target;
        if (densityPref == 0) {
            target = wide ? 6 : (wideFoldPortrait ? 5 : 4);
        } else if (densityPref == 2) {
            target = wide ? 4 : (wideFoldPortrait ? 3 : 2);
        } else {
            target = wide ? 5 : (wideFoldPortrait ? 4 : 3);
        }
        int maxCols = Math.max(2, (int) ((Math.max(240f, contentWidthDp) - 32f) / 76f));
        return Math.max(
                2,
                Math.min(
                        target + MobileLargeScreenPolicy.homeExtraColumns(contentWidthDp),
                        maxCols));
    }

    private static void applyFirstShelfInk(
            View historyWrap, MobileTheme.Palette p, boolean overAtmo, boolean useLightInk) {
        if (historyWrap == null) return;
        View tView = historyWrap.findViewWithTag("continue-watching-title");
        View aView = historyWrap.findViewWithTag("continue-watching-all");
        View cView = historyWrap.findViewWithTag("continue-watching-chev");
        int titleCol = overAtmo ? (useLightInk ? Color.WHITE : 0xFF141821) : p.textPrimary;
        int allCol = overAtmo ? (useLightInk ? 0xD9FFFFFF : 0xCC141821) : p.textSecondary;
        int chevCol = overAtmo ? (useLightInk ? 0xB8FFFFFF : 0x99141821) : p.textTertiary;
        if (tView instanceof TextView) ((TextView) tView).setTextColor(titleCol);
        if (aView instanceof TextView) ((TextView) aView).setTextColor(allCol);
        if (cView instanceof MobileIcons.IconView) ((MobileIcons.IconView) cView).setTint(chevCol);
    }

    /**
     * Continuous Rex atmospheric backdrop rendered behind BOTH the Hero billboard and the first
     * shelf below it so the Hero poster's extracted lower-band tone flows seamlessly behind
     * Continue Watching cards and dissolves smoothly into the Light/Dark page canvas with zero
     * black-to-white cliff.
     */
    /**
     * Viewport-pinned full-screen cinema backdrop matching iOS {@code
     * AmbientGlowView.fullScreenCinemaBackdrop}: fills 100% of the Home viewport with a deep, rich
     * multi-stop vertical gradient + soft radial bloom derived from the active Hero poster so
     * poster color extends naturally across the screen (never fading to white!) and smoothly fades
     * via GPU {@link View#setAlpha(float)} to reveal theme {@code bgCanvas} on downward scroll.
     */
    static final class CinemaViewportBackdropView extends View {
        private final Paint verticalPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private final Paint bloomPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private int cinemaColor = 0xFF1A2233;
        private int shaderW = -1;
        private int shaderH = -1;
        private int shaderColor = 0;

        CinemaViewportBackdropView(MainActivity a) {
            super(a);
            setTag("home-cinema-viewport-backdrop");
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setCinemaColor(int color) {
            int opaque = color | 0xFF000000;
            if (this.cinemaColor != opaque) {
                this.cinemaColor = opaque;
                this.shaderColor = 0;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (shaderW != w || shaderH != h || shaderColor != cinemaColor) {
                shaderW = w;
                shaderH = h;
                shaderColor = cinemaColor;
                int topTone = MobileTheme.blend(cinemaColor, 0xFF090B10, 0.08f);
                int midTone = cinemaColor;
                int lowerTone = MobileTheme.blend(cinemaColor, 0xFF0A0C12, 0.24f);
                int floorTone = MobileTheme.blend(cinemaColor, 0xFF080A0F, 0.38f);
                verticalPaint.setShader(
                        new LinearGradient(
                                0f,
                                0f,
                                0f,
                                h,
                                new int[] {topTone, midTone, lowerTone, floorTone},
                                new float[] {0.0f, 0.42f, 0.76f, 1.0f},
                                Shader.TileMode.CLAMP));
                int bloomBright = MobileTheme.blend(cinemaColor, Color.WHITE, 0.14f);
                bloomPaint.setShader(
                        new android.graphics.RadialGradient(
                                w * 0.50f,
                                h * 0.24f,
                                Math.max(1f, Math.max(w, h) * 0.82f),
                                new int[] {
                                    MobileTheme.withAlpha(bloomBright, 0x62),
                                    MobileTheme.withAlpha(cinemaColor, 0x26),
                                    Color.TRANSPARENT
                                },
                                new float[] {0.0f, 0.52f, 1.0f},
                                Shader.TileMode.CLAMP));
            }
            canvas.drawRect(0f, 0f, w, h, verticalPaint);
            canvas.drawRect(0f, 0f, w, h, bloomPaint);
        }
    }

    static final class HeroAtmosphereView extends View {
        CinemaViewportBackdropView viewportBackdrop;
        private int solidBottomPx;
        private int dissolvePx;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint radialPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int atmoColor = 0xFF1C2331;
        private int shaderWidth = -1;
        private int shaderHeight = -1;
        private int shaderColor = 0;

        HeroAtmosphereView(MainActivity a, int heroHeightPx, int solidPastHeroPx, int dissolvePx) {
            super(a);
            this.solidBottomPx = Math.max(1, heroHeightPx + solidPastHeroPx);
            this.dissolvePx = Math.max(1, dissolvePx);
            setClickable(false);
            setFocusable(false);
        }

        void setDissolveRange(int solidBottomPx, int dissolvePx) {
            int nextSolid = Math.max(1, solidBottomPx);
            int nextDissolve = Math.max(1, dissolvePx);
            if (this.solidBottomPx != nextSolid || this.dissolvePx != nextDissolve) {
                this.solidBottomPx = nextSolid;
                this.dissolvePx = nextDissolve;
                this.shaderHeight = -1;
                invalidate();
            }
        }

        void setAtmosphereColor(int color) {
            if (this.atmoColor != color) {
                this.atmoColor = color;
                this.shaderColor = 0;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (shaderWidth != w || shaderHeight != h || shaderColor != atmoColor) {
                shaderWidth = w;
                shaderHeight = h;
                shaderColor = atmoColor;
                float total = Math.max(1f, solidBottomPx + dissolvePx);
                float solidStop = Math.max(0.20f, Math.min(0.92f, solidBottomPx / total));
                float tail = 1f - solidStop;
                int[] colors = {
                    atmoColor,
                    atmoColor,
                    MobileTheme.withAlpha(atmoColor, 0xE6),
                    MobileTheme.withAlpha(atmoColor, 0xBF),
                    MobileTheme.withAlpha(atmoColor, 0x8F),
                    MobileTheme.withAlpha(atmoColor, 0x5C),
                    MobileTheme.withAlpha(atmoColor, 0x30),
                    MobileTheme.withAlpha(atmoColor, 0x12),
                    Color.TRANSPARENT
                };
                float[] stops = {
                    0f,
                    solidStop,
                    solidStop + tail * 0.12f,
                    solidStop + tail * 0.28f,
                    solidStop + tail * 0.45f,
                    solidStop + tail * 0.62f,
                    solidStop + tail * 0.77f,
                    solidStop + tail * 0.90f,
                    1f
                };
                paint.setShader(
                        new LinearGradient(
                                0f, 0f, 0f, total, colors, stops, Shader.TileMode.CLAMP));
                float radius = Math.max(w * 0.85f, dissolvePx * 0.95f);
                radialPaint.setShader(
                        new android.graphics.RadialGradient(
                                w * 0.5f,
                                solidBottomPx,
                                Math.max(1f, radius),
                                new int[] {
                                    MobileTheme.withAlpha(atmoColor, 0x66),
                                    MobileTheme.withAlpha(atmoColor, 0x26),
                                    Color.TRANSPARENT
                                },
                                new float[] {0f, 0.55f, 1f},
                                Shader.TileMode.CLAMP));
            }
            canvas.drawRect(0f, 0f, w, h, paint);
            canvas.drawRect(
                    0f, Math.max(0f, solidBottomPx - dissolvePx * 0.25f), w, h, radialPaint);
        }
    }

    /**
     * Native 1:1 finger-tracking horizontal carousel for the Hero billboard with {@link
     * VelocityTracker} fling physics, {@link MobileMotion#rubberBand} edge resistance, and
     * interruptible {@link MotionSpring} settle — never fights child clicks or vertical scrolling.
     */
    static final class HeroPagerView extends FrameLayout {
        interface PageListener {
            void onFractionalPage(float page);

            void onPageSettled(int index);
        }

        private final MainActivity a;
        private int pageWidthPx;
        private final int touchSlop;
        private final List<View> slides = new ArrayList<>();
        private final PageListener listener;
        private int currentIndex = 0;
        private float scrollOffsetPx = 0f;
        private float downX = 0f;
        private float downY = 0f;
        private float dragStartOffset = 0f;
        private boolean dragging = false;
        private VelocityTracker velocityTracker;
        private MotionSpring snapSpring;
        private MotionLoop.Step snapStep;
        private boolean autoCarouselEnabled = true;
        private long lastManualTouchUptimeMs = 0L;
        private final Runnable autoAdvanceRunnable =
                new Runnable() {
                    @Override
                    public void run() {
                        removeCallbacks(this);
                        if (!UiCompat.isAttached(HeroPagerView.this)
                                || slides.size() <= 1
                                || !autoCarouselEnabled
                                || a == null
                                || a.isFinishing()) {
                            return;
                        }
                        boolean prefOn = a.mobilePrefs().getBoolean(Prefs.HOME_CAROUSEL, true);
                        boolean reduced =
                                MobileMotion.isReduced(a)
                                        || (a.windowTracker != null
                                                && a.windowTracker.currentSnapshot().reducedMotion);
                        boolean overlayOpen =
                                a.mobileShell != null
                                        && a.mobileShell.overlayPageHost != null
                                        && a.mobileShell.overlayPageHost.getVisibility()
                                                == View.VISIBLE;
                        int scrollY = findEnclosingScrollY(HeroPagerView.this);
                        if (shouldAutoAdvanceHero(
                                slides.size(),
                                prefOn && autoCarouselEnabled,
                                reduced,
                                UiCompat.isAttached(HeroPagerView.this),
                                hasWindowFocus(),
                                a.foreground && !a.isInPipModeSafe(),
                                MobileRootShell.activeTab,
                                a.current != null && a.current.home,
                                overlayOpen,
                                dragging,
                                snapStep != null || MobilePosterTransition.isRunning(),
                                android.os.SystemClock.uptimeMillis(),
                                lastManualTouchUptimeMs,
                                scrollY,
                                a.dp(40))) {
                            int next = (currentIndex + 1) % slides.size();
                            animateToPage(next);
                        }
                        if (UiCompat.isAttached(HeroPagerView.this)
                                && slides.size() > 1
                                && prefOn
                                && autoCarouselEnabled) {
                            postDelayed(this, HERO_AUTO_ADVANCE_INTERVAL_MS);
                        }
                    }
                };

        void setAutoCarouselEnabled(boolean enabled) {
            this.autoCarouselEnabled = enabled;
            if (enabled) {
                scheduleAutoAdvance();
            } else {
                stopAutoAdvance();
            }
        }

        void scheduleAutoAdvance() {
            removeCallbacks(autoAdvanceRunnable);
            if (!autoCarouselEnabled || slides.size() <= 1 || !UiCompat.isAttached(this)) {
                return;
            }
            if (a == null
                    || a.isFinishing()
                    || !a.mobilePrefs().getBoolean(Prefs.HOME_CAROUSEL, true)) {
                return;
            }
            postDelayed(autoAdvanceRunnable, HERO_AUTO_ADVANCE_INTERVAL_MS);
        }

        void stopAutoAdvance() {
            removeCallbacks(autoAdvanceRunnable);
        }

        HeroPagerView(MainActivity a, int pageWidthPx, PageListener listener) {
            super(a);
            this.a = a;
            this.pageWidthPx = Math.max(1, pageWidthPx);
            this.touchSlop = ViewConfiguration.get(a).getScaledTouchSlop();
            this.listener = listener;
            setClipChildren(true);
            setClipToPadding(true);
        }

        void addSlide(View slide, int heightPx) {
            int idx = slides.size();
            slides.add(slide);
            slide.setTranslationX(idx * pageWidthPx - scrollOffsetPx);
            addView(slide, new FrameLayout.LayoutParams(pageWidthPx, heightPx));
            if (slides.size() > 1 && UiCompat.isAttached(this)) {
                scheduleAutoAdvance();
            }
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            updatePageWidth(w);
        }

        /** Updates carousel width cleanly when a foldable folds/unfolds in the same orientation. */
        void updatePageWidth(int newWidthPx) {
            int nextW = Math.max(1, newWidthPx);
            if (nextW == pageWidthPx) return;
            pageWidthPx = nextW;
            stopSnapSpring();
            for (int i = 0; i < slides.size(); i++) {
                View slide = slides.get(i);
                ViewGroup.LayoutParams lp = slide.getLayoutParams();
                if (lp != null && lp.width != nextW) {
                    lp.width = nextW;
                    slide.setLayoutParams(lp);
                }
            }
            applyOffset(currentIndex * (float) pageWidthPx);
        }

        int currentPage() {
            return currentIndex;
        }

        void animateToPage(int targetIdx) {
            if (slides.isEmpty()) return;
            int clamped = Math.max(0, Math.min(slides.size() - 1, targetIdx));
            currentIndex = clamped;
            launchSnapSpring(clamped * (float) pageWidthPx, 0f);
            if (listener != null) listener.onPageSettled(clamped);
        }

        void snapToPage(int targetIdx) {
            if (slides.isEmpty()) return;
            int clamped = Math.max(0, Math.min(slides.size() - 1, targetIdx));
            stopSnapSpring();
            currentIndex = clamped;
            applyOffset(clamped * (float) pageWidthPx);
        }

        private void applyOffset(float offset) {
            scrollOffsetPx = offset;
            for (int i = 0; i < slides.size(); i++) {
                slides.get(i).setTranslationX(i * pageWidthPx - scrollOffsetPx);
            }
            if (listener != null && pageWidthPx > 0) {
                float frac =
                        Math.max(
                                0f,
                                Math.min(
                                        Math.max(0, slides.size() - 1),
                                        scrollOffsetPx / (float) pageWidthPx));
                listener.onFractionalPage(frac);
            }
        }

        private void stopSnapSpring() {
            if (snapStep != null) {
                MotionLoop.remove(snapStep);
                snapStep = null;
            }
        }

        private void launchSnapSpring(float targetOffset, float initialVelocityPxPerSec) {
            stopSnapSpring();
            if (MobileMotion.isReduced(a) || !UiCompat.isAttached(this)) {
                applyOffset(targetOffset);
                return;
            }
            snapSpring =
                    new MotionSpring(
                            scrollOffsetPx,
                            MotionTokens.SPRING_PLAYER_TRANSITION.motionSpringFrequency,
                            0.5f);
            snapSpring.velocity = Math.max(-5500f, Math.min(5500f, initialVelocityPxPerSec));
            snapSpring.target(targetOffset);
            snapStep =
                    dt -> {
                        if (!UiCompat.isAttached(this)) {
                            snapStep = null;
                            return false;
                        }
                        boolean moving = snapSpring.step(dt);
                        applyOffset(snapSpring.value);
                        if (!moving) {
                            applyOffset(targetOffset);
                            snapStep = null;
                        }
                        return moving;
                    };
            MotionLoop.add(snapStep);
        }

        private void recycleTracker() {
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (slides.size() <= 1) return false;
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                stopSnapSpring();
                downX = ev.getRawX();
                downY = ev.getRawY();
                dragStartOffset = scrollOffsetPx;
                dragging = false;
                recycleTracker();
                velocityTracker = VelocityTracker.obtain();
                velocityTracker.addMovement(ev);
                return false;
            }
            if (act == MotionEvent.ACTION_MOVE) {
                if (velocityTracker != null) velocityTracker.addMovement(ev);
                float dx = ev.getRawX() - downX;
                float dy = ev.getRawY() - downY;
                if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                    dragging = true;
                    downX = ev.getRawX();
                    dragStartOffset = scrollOffsetPx;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return true;
                }
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                dragging = false;
                recycleTracker();
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (slides.size() <= 1) return super.onTouchEvent(ev);
            int act = ev.getActionMasked();
            if (velocityTracker == null) {
                velocityTracker = VelocityTracker.obtain();
            }
            velocityTracker.addMovement(ev);
            if (act == MotionEvent.ACTION_DOWN) {
                stopSnapSpring();
                downX = ev.getRawX();
                downY = ev.getRawY();
                dragStartOffset = scrollOffsetPx;
                return true;
            } else if (act == MotionEvent.ACTION_MOVE) {
                float dx = ev.getRawX() - downX;
                if (!dragging && Math.abs(dx) > touchSlop) {
                    dragging = true;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                }
                float rawOffset = dragStartOffset - dx;
                float maxOffset = (slides.size() - 1) * (float) pageWidthPx;
                float damped;
                if (rawOffset < 0f) {
                    damped = MobileMotion.rubberBand(rawOffset, pageWidthPx * 0.28f);
                } else if (rawOffset > maxOffset) {
                    damped =
                            maxOffset
                                    + MobileMotion.rubberBand(
                                            rawOffset - maxOffset, pageWidthPx * 0.28f);
                } else {
                    damped = rawOffset;
                }
                applyOffset(damped);
                return true;
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                float dragDeltaX = ev.getRawX() - downX;
                velocityTracker.computeCurrentVelocity(1000, 7000f);
                float vx = velocityTracker.getXVelocity();
                recycleTracker();
                int target =
                        resolveHeroSwipeTargetPage(
                                currentIndex, slides.size(), dragDeltaX, vx, pageWidthPx);
                currentIndex = target;
                dragging = false;
                launchSnapSpring(target * (float) pageWidthPx, -vx);
                if (listener != null) listener.onPageSettled(target);
                return true;
            }
            return true;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            if (ev != null) {
                lastManualTouchUptimeMs = android.os.SystemClock.uptimeMillis();
                int act = ev.getActionMasked();
                if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_MOVE) {
                    stopAutoAdvance();
                } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                    scheduleAutoAdvance();
                }
            }
            return super.dispatchTouchEvent(ev);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            scheduleAutoAdvance();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            if (visibility == View.VISIBLE) {
                scheduleAutoAdvance();
            } else {
                stopAutoAdvance();
            }
        }

        @Override
        public void onWindowFocusChanged(boolean hasWindowFocus) {
            super.onWindowFocusChanged(hasWindowFocus);
            if (hasWindowFocus) {
                scheduleAutoAdvance();
            } else {
                stopAutoAdvance();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            stopAutoAdvance();
            boolean wasMoving = snapStep != null;
            stopSnapSpring();
            if (wasMoving && !slides.isEmpty() && pageWidthPx > 0) {
                applyOffset(currentIndex * (float) pageWidthPx);
            }
            recycleTracker();
            super.onDetachedFromWindow();
        }
    }

    /**
     * Exact iOS 8-stop non-linear atmospheric dissolve shader painted across the bottom 56% of each
     * Hero slide. Because every slide's dissolve is updated LIVE to {@code liveAtmo} in lockstep
     * with {@link HeroAtmosphereView}, the bottom pixel row of the Hero ({@code y = heroHeightPx -
     * 1}) and the top of the continuous backdrop ({@code y = heroHeightPx}) stay bit-for-bit
     * identical even mid-swipe — zero horizontal seam line and zero Mach banding.
     */
    static final class HeroBottomDissolveView extends View {
        private static final float[] STOPS = {0.00f, 0.24f, 0.48f, 0.70f, 0.86f, 1.00f};
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int atmoColor = 0xFF1C2331;
        private int shaderColor = 0;
        private int shaderHeight = -1;

        HeroBottomDissolveView(MainActivity a) {
            super(a);
            setClickable(false);
            setFocusable(false);
        }

        void setAtmosphereColor(int color) {
            if (this.atmoColor != color) {
                this.atmoColor = color;
                this.shaderColor = 0;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (shaderHeight != h || shaderColor != atmoColor) {
                shaderHeight = h;
                shaderColor = atmoColor;
                int[] colors = {
                    MobileTheme.withAlpha(atmoColor, 0x00),
                    MobileTheme.withAlpha(atmoColor, 0x10),
                    MobileTheme.withAlpha(atmoColor, 0x36),
                    MobileTheme.withAlpha(atmoColor, 0x7A),
                    MobileTheme.withAlpha(atmoColor, 0xCC),
                    atmoColor
                };
                paint.setShader(
                        new LinearGradient(0f, 0f, 0f, h, colors, STOPS, Shader.TileMode.CLAMP));
            }
            canvas.drawRect(0f, 0f, w, h, paint);
        }
    }

    /**
     * Live-synchronized horizontal atmospheric feather used in two-column split postures (right
     * edge of {@code artPane} melting to {@code 100% liveAtmo} at {@code x = leftW - 1} with zero
     * vertical cutoff seam) and Light-Mode left-narrative tablet postures (soft left-to-right
     * high-key wash keeping dark editorial copy legible over dark 16:9 artwork).
     */
    static final class HeroHorizontalDissolveView extends View {
        private static final float[] RIGHT_EDGE_STOPS = {
            0.00f, 0.16f, 0.34f, 0.54f, 0.72f, 0.88f, 1.00f
        };
        private static final float[] LEFT_WASH_STOPS = {0.00f, 0.34f, 0.62f, 0.84f, 1.00f};
        private final boolean dissolveToRightEdge;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int atmoColor = 0xFF1C2331;
        private int shaderColor = 0;
        private int shaderWidth = -1;

        HeroHorizontalDissolveView(MainActivity a, boolean dissolveToRightEdge) {
            super(a);
            this.dissolveToRightEdge = dissolveToRightEdge;
            setClickable(false);
            setFocusable(false);
        }

        void setAtmosphereColor(int color) {
            if (this.atmoColor != color) {
                this.atmoColor = color;
                this.shaderColor = 0;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (shaderWidth != w || shaderColor != atmoColor) {
                shaderWidth = w;
                shaderColor = atmoColor;
                if (dissolveToRightEdge) {
                    int[] colors = {
                        MobileTheme.withAlpha(atmoColor, 0x00),
                        MobileTheme.withAlpha(atmoColor, 0x18),
                        MobileTheme.withAlpha(atmoColor, 0x4D),
                        MobileTheme.withAlpha(atmoColor, 0x96),
                        MobileTheme.withAlpha(atmoColor, 0xD6),
                        MobileTheme.withAlpha(atmoColor, 0xF5),
                        atmoColor
                    };
                    paint.setShader(
                            new LinearGradient(
                                    0f,
                                    0f,
                                    w,
                                    0f,
                                    colors,
                                    RIGHT_EDGE_STOPS,
                                    Shader.TileMode.CLAMP));
                } else {
                    int[] colors = {
                        MobileTheme.withAlpha(atmoColor, 0xEB),
                        MobileTheme.withAlpha(atmoColor, 0xC8),
                        MobileTheme.withAlpha(atmoColor, 0x7A),
                        MobileTheme.withAlpha(atmoColor, 0x24),
                        MobileTheme.withAlpha(atmoColor, 0x00)
                    };
                    paint.setShader(
                            new LinearGradient(
                                    0f, 0f, w, 0f, colors, LEFT_WASH_STOPS, Shader.TileMode.CLAMP));
                }
            }
            canvas.drawRect(0f, 0f, w, h, paint);
        }
    }

    /** Extracts the natural lower-band tone (y in [60%, 94%]) matching iOS Rex Hero sampling. */
    static int extractHeroLowerBandColor(android.graphics.Bitmap bmp, int fallback) {
        if (bmp == null || bmp.isRecycled() || bmp.getWidth() < 4 || bmp.getHeight() < 4) {
            return fallback;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int yStart = Math.round(h * 0.60f);
        int yEnd = Math.min(h, Math.round(h * 0.94f));
        int stepX = Math.max(1, w / 24);
        int stepY = Math.max(1, (yEnd - yStart) / 14);
        long rSum = 0, gSum = 0, bSum = 0, wSum = 0;
        float[] hsv = new float[3];
        for (int y = yStart; y < yEnd; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                int c = bmp.getPixel(x, y);
                if (Color.alpha(c) < 128) continue;
                Color.colorToHSV(c, hsv);
                long weight = 1 + (long) (hsv[1] * 6f);
                if (hsv[2] > 0.10f && hsv[2] < 0.92f) weight += 2;
                rSum += Color.red(c) * weight;
                gSum += Color.green(c) * weight;
                bSum += Color.blue(c) * weight;
                wSum += weight;
            }
        }
        if (wSum <= 0) return fallback;
        return Color.rgb((int) (rSum / wSum), (int) (gSum / wSum), (int) (bSum / wSum));
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String inferMediaType(Cms.Video v) {
        if (v == null) return "";
        String tag = safeStr(v.tag).toLowerCase(java.util.Locale.ROOT);
        if ("movie".equals(tag) || "tv".equals(tag)) return tag;
        if (v.lines != null) {
            for (Cms.Line line : v.lines) {
                if (line != null && line.episodes != null && line.episodes.size() > 1) {
                    return "tv";
                }
            }
        }
        String rem = safeStr(v.remarks);
        if (rem.contains("集") || rem.contains("期") || rem.contains("更至")) {
            return "tv";
        }
        return "";
    }

    private static MobileClearLogoResolver.LogoRequest buildHomeLogoRequest(
            Cms.Video featured, boolean isPrivateSite, int maxW, int maxH) {
        String title = safeStr(featured != null ? featured.title : "");
        String origHint =
                featured != null
                        ? MobileCuratedDiscovery.peekOriginalTitle(title, featured.doubanId)
                        : "";
        return new MobileClearLogoResolver.LogoRequest(
                0,
                inferMediaType(featured),
                title,
                origHint,
                safeStr(featured != null ? featured.year : ""),
                "",
                safeStr(featured != null ? featured.area : ""),
                "",
                isPrivateSite,
                Math.max(48, maxW),
                Math.max(24, maxH));
    }

    private static void prewarmNeighborLogo(
            MainActivity a,
            List<Cms.Video> featuredList,
            int settledIndex,
            boolean isPrivateSite,
            int maxW,
            int maxH) {
        if (a == null || featuredList == null) return;
        int nextIdx = settledIndex + 1;
        if (nextIdx < 0 || nextIdx >= featuredList.size()) return;
        Cms.Video next = featuredList.get(nextIdx);
        if (next == null) return;
        MobileClearLogoResolver.LogoRequest req =
                buildHomeLogoRequest(next, isPrivateSite, maxW, maxH);
        if (MobileClearLogoResolver.peekMemory(req) != null) return;
        MobileClearLogoResolver.resolveAsync(a, req, null);
    }

    static final long HERO_AUTO_ADVANCE_INTERVAL_MS = 6000L;
    static final long HERO_MANUAL_COOLDOWN_MS = 4500L;

    /**
     * Pure-JVM auto-carousel eligibility policy aligned 1:1 with iOS {@code
     * HomeViewController.scheduleHeroAutoAdvanceIfNeeded} (6.0s interval, 4.5s post-touch cooldown,
     * paused when scrolled down, hidden under overlay tabs, backgrounded, or reduced-motion).
     */
    static boolean shouldAutoAdvanceHero(
            int slideCount,
            boolean autoCarouselEnabled,
            boolean reducedMotion,
            boolean attached,
            boolean hasWindowFocus,
            boolean activityForeground,
            int activeRootTab,
            boolean onHomeScreen,
            boolean overlayCoveringHome,
            boolean dragging,
            boolean springMoving,
            long nowUptimeMs,
            long lastManualTouchUptimeMs,
            int verticalScrollY,
            int maxTopScrollYPx) {
        if (slideCount <= 1 || !autoCarouselEnabled || reducedMotion) return false;
        if (!attached || !hasWindowFocus || !activityForeground) return false;
        if (activeRootTab != MobileRootShell.TAB_HOME || !onHomeScreen || overlayCoveringHome) {
            return false;
        }
        if (dragging || springMoving) return false;
        if (lastManualTouchUptimeMs > 0L
                && (nowUptimeMs < lastManualTouchUptimeMs
                        || (nowUptimeMs - lastManualTouchUptimeMs) < HERO_MANUAL_COOLDOWN_MS)) {
            return false;
        }
        return verticalScrollY <= Math.max(16, maxTopScrollYPx);
    }

    private static int findEnclosingScrollY(View v) {
        android.view.ViewParent cur = v == null ? null : v.getParent();
        while (cur instanceof View) {
            if (cur instanceof ScrollView) {
                return ((ScrollView) cur).getScrollY();
            }
            cur = cur.getParent();
        }
        return 0;
    }

    private static boolean isSplitTwoColumnHeroMode(MobilePostureLayout.Spec spec) {
        if (spec == null) return false;
        if (spec.homeMode == MobilePostureLayout.HeroLayoutMode.BOOK_LEFT_ART_RIGHT_DECK) {
            return true;
        }
        if (spec.homeMode == MobilePostureLayout.HeroLayoutMode.DUAL_CABIN_LEFT_ART_RIGHT_INFO) {
            return spec.nearSquareFitsTwoColumns;
        }
        if (spec.homeMode == MobilePostureLayout.HeroLayoutMode.LOW_LANDSCAPE_SPLIT) {
            return spec.lowLandscapeFitsTwoColumns;
        }
        return false;
    }

    private static boolean isHttpUrl(String u) {
        if (u == null) return false;
        String t = u.trim().toLowerCase(java.util.Locale.ROOT);
        return t.startsWith("http://") || t.startsWith("https://");
    }

    /**
     * Full-bleed iOS-style swipeable cinema Hero Billboard anchored to physical screen {@code y =
     * 0}: loads true 1080p/2K HD posters via {@link ImageLoader#loadHeroHdPoster} and widescreen
     * backdrops via {@link MobileHeroArtworkResolver}, renders transparent ClearLogos or
     * genre-aware artistic calligraphy via {@link MobileArtisticTitleView}, adapts across all phone
     * / foldable / tabletop / tablet postures via {@link MobilePostureLayout.Spec}, extracts real
     * lower-band Rex atmospheric colors, and dissolves with ZERO seam even mid-swipe.
     */
    private static void buildImmersiveHeroBillboard(
            final MobileRootShell shell,
            final Cms.Site site,
            final List<Cms.Video> featuredList,
            final FrameLayout heroHolder,
            final HeroAtmosphereView heroAtmosphereView,
            final View historyWrap,
            final View curatedWrap,
            final int heroWidthPx,
            final int heroHeightPx) {
        buildImmersiveHeroBillboard(
                shell,
                site,
                featuredList,
                heroHolder,
                heroAtmosphereView,
                historyWrap,
                curatedWrap,
                heroWidthPx,
                heroHeightPx,
                null);
    }

    private static void buildImmersiveHeroBillboard(
            final MobileRootShell shell,
            final Cms.Site site,
            final List<Cms.Video> featuredList,
            final FrameLayout heroHolder,
            final HeroAtmosphereView heroAtmosphereView,
            final View historyWrap,
            final View curatedWrap,
            final int heroWidthPx,
            final int heroHeightPx,
            final Runnable onHeroHeightUpdated) {
        final MainActivity a = shell.a;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final MobilePostureLayout.Spec spec = computeHomePostureSpec(shell);
        final int effectiveHeroH =
                spec != null
                        ? resolveHeroBillboardHeightPx(a, spec)
                        : Math.max(a.dp(200), heroHeightPx);
        final int stageHeroW = resolveHomeStageWidthPx(shell, spec);
        final int effectiveHeroW =
                Math.max(
                        a.dp(240),
                        isSplitTwoColumnHeroMode(spec)
                                ? stageHeroW
                                : (heroWidthPx > 0 ? heroWidthPx : stageHeroW));
        final int count = featuredList.size();
        final int initialIdx =
                resolveRestoredHeroIndex(featuredList, sPendingHeroVideoId, sPendingHeroIndex);
        sPendingHeroIndex = -1;
        sPendingHeroVideoId = "";
        sActiveHeroIndex = initialIdx;
        Cms.Video initVideo = featuredList.get(initialIdx);
        sActiveHeroVideoId = initVideo != null && initVideo.id != null ? initVideo.id : "";

        final int[] slideAtmos = new int[count];
        final HeroBottomDissolveView[] slideDissolves = new HeroBottomDissolveView[count];
        final HeroHorizontalDissolveView[] slideSideDissolves =
                new HeroHorizontalDissolveView[count];
        final Runnable[] slideInkUpdaters = new Runnable[count];
        final MobileArtisticTitleView[] slideTitles = new MobileArtisticTitleView[count];
        final MobileImmersiveBackdropView[] slideBackdrops = new MobileImmersiveBackdropView[count];
        final View[] slidePlayViews = new View[count];
        for (int i = 0; i < count; i++) {
            int seed = SeasonParser.defaultAmbientForTitle(featuredList.get(i).title);
            slideAtmos[i] = resolveHeroEdgeDiffusionColor(seed, p.isDark);
        }
        final float[] lastFracPage = {initialIdx};
        final View[] dots = count > 1 ? new View[count] : null;
        final int[] activeSlide = {initialIdx};
        final int[] liveAtmoRef = {slideAtmos[initialIdx]};

        final ActiveHeroSession session =
                new ActiveHeroSession(
                        shell,
                        site,
                        featuredList,
                        heroHolder,
                        heroAtmosphereView,
                        historyWrap,
                        curatedWrap,
                        onHeroHeightUpdated);
        session.spec = spec;
        session.lastHomeMode = spec != null ? spec.homeMode : null;
        session.lastHeroW = effectiveHeroW;
        session.lastHeroH = effectiveHeroH;
        session.slideTitles = slideTitles;
        session.slideBackdrops = slideBackdrops;
        session.slidePlayViews = slidePlayViews;
        session.currentIndex = initialIdx;
        sActiveHeroSession = new java.lang.ref.WeakReference<>(session);

        final Runnable applyLiveAtmo =
                () -> {
                    float page = Math.max(0f, Math.min(count - 1, lastFracPage[0]));
                    int left = (int) Math.floor(page);
                    int right = Math.min(count - 1, (int) Math.ceil(page));
                    float frac = page - left;
                    int rawSlideAtmo =
                            left == right
                                    ? slideAtmos[left]
                                    : MobileTheme.blend(slideAtmos[left], slideAtmos[right], frac);
                    float scrollMix = Math.max(0f, Math.min(1f, session.scrollTransitionProgress));
                    int liveAtmo =
                            scrollMix <= 0.001f
                                    ? rawSlideAtmo
                                    : MobileTheme.blend(rawSlideAtmo, p.bgCanvas, scrollMix);
                    liveAtmoRef[0] = liveAtmo;
                    heroHolder.setTag(liveAtmo);
                    boolean lightInk = useLightInkForHeroAtmo(liveAtmo, p.isDark);
                    if (heroAtmosphereView != null) {
                        heroAtmosphereView.setAtmosphereColor(liveAtmo);
                        if (heroAtmosphereView.viewportBackdrop != null) {
                            heroAtmosphereView.viewportBackdrop.setCinemaColor(rawSlideAtmo);
                            float cinemaAlpha = Math.max(0f, Math.min(1f, 1f - scrollMix));
                            heroAtmosphereView.viewportBackdrop.setAlpha(cinemaAlpha);
                            heroAtmosphereView.viewportBackdrop.setVisibility(
                                    cinemaAlpha > 0.005f ? View.VISIBLE : View.INVISIBLE);
                        }
                    }
                    // Update EVERY slide's backdrop canvas & bottom dissolve to identical liveAtmo
                    // -> zero seam mid-swipe!
                    for (int i = 0; i < count; i++) {
                        if (slideBackdrops[i] != null) {
                            slideBackdrops[i].setCanvasColor(liveAtmo);
                        }
                        if (slideDissolves[i] != null) {
                            slideDissolves[i].setAtmosphereColor(liveAtmo);
                        }
                        if (slideSideDissolves[i] != null) {
                            slideSideDissolves[i].setAtmosphereColor(liveAtmo);
                        }
                        if (slideInkUpdaters[i] != null) {
                            slideInkUpdaters[i].run();
                        }
                    }
                    shell.setAmbientColor(liveAtmo);
                    boolean historyShown =
                            historyWrap != null && historyWrap.getVisibility() == View.VISIBLE;
                    applyFirstShelfInk(historyWrap, p, historyShown, lightInk);
                    MobileCuratedSection.applyFirstHeaderInk(
                            curatedWrap, p, !historyShown, lightInk);
                    if (dots != null) {
                        int activeColor = lightInk ? Color.WHITE : 0xFF141821;
                        int inactiveColor = lightInk ? 0x73FFFFFF : 0x4D141821;
                        for (int i = 0; i < dots.length; i++) {
                            if (dots[i] == null) continue;
                            boolean sel = i == activeSlide[0];
                            dots[i].setBackground(a.bg(sel ? activeColor : inactiveColor, 999));
                        }
                    }
                };

        FrameLayout billboard = new FrameLayout(a);
        billboard.setClipChildren(true);
        billboard.setClipToPadding(true);
        billboard.setTag("home-immersive-hero");

        final boolean isPrivateSite = a.privateMode;
        final boolean reducedMotion =
                MobileMotion.isReduced(a)
                        || (a.windowTracker != null
                                && a.windowTracker.currentSnapshot().reducedMotion);
        final float fontScale = spec != null ? spec.fontScale : 1.0f;
        final int minTouchPx =
                (spec != null && spec.minTouchTargetPx > 0) ? spec.minTouchTargetPx : a.dp(48);
        final int horizMarginPx =
                spec != null && spec.horizontalMarginPx > 0 ? spec.horizontalMarginPx : a.dp(20);
        final int titleMaxH =
                spec != null && spec.homeHeroTitleMaxHeightPx > 0
                        ? spec.homeHeroTitleMaxHeightPx
                        : a.dp(72);
        final int prewarmMaxW =
                spec != null && spec.homeHeroTitleMaxWidthPx > 0
                        ? spec.homeHeroTitleMaxWidthPx
                        : Math.max(a.dp(160), effectiveHeroW - horizMarginPx * 2);

        final HeroPagerView pager =
                new HeroPagerView(
                        a,
                        effectiveHeroW,
                        new HeroPagerView.PageListener() {
                            @Override
                            public void onFractionalPage(float page) {
                                lastFracPage[0] = page;
                                applyLiveAtmo.run();
                            }

                            @Override
                            public void onPageSettled(int index) {
                                activeSlide[0] = index;
                                lastFracPage[0] = index;
                                session.currentIndex = index;
                                sActiveHeroIndex = index;
                                Cms.Video settled =
                                        (index >= 0 && index < featuredList.size())
                                                ? featuredList.get(index)
                                                : null;
                                sActiveHeroVideoId =
                                        settled != null && settled.id != null ? settled.id : "";
                                if (dots != null) {
                                    for (int i = 0; i < dots.length; i++) {
                                        View d = dots[i];
                                        if (d == null) continue;
                                        ViewGroup.LayoutParams dlp = d.getLayoutParams();
                                        int targetW = a.dp(i == index ? 18 : 5.5f);
                                        if (dlp != null && dlp.width != targetW) {
                                            dlp.width = targetW;
                                            d.setLayoutParams(dlp);
                                        }
                                    }
                                }
                                final boolean isFixtureSite =
                                        (sQaFixtureSite != null && site == sQaFixtureSite)
                                                || (site != null && "qa_fixture".equals(site.key));
                                prewarmNeighborLogo(
                                        a,
                                        featuredList,
                                        index,
                                        isPrivateSite || isFixtureSite,
                                        prewarmMaxW,
                                        titleMaxH);
                                applyLiveAtmo.run();
                            }
                        });
        session.scrollAtmoUpdater = applyLiveAtmo;
        session.pager = pager;

        final boolean isTabletopMode =
                spec != null
                        && spec.homeMode
                                == MobilePostureLayout.HeroLayoutMode
                                        .TABLETOP_TOP_MEDIA_BOTTOM_DECK;
        final boolean isSplitMode = !isTabletopMode && isSplitTwoColumnHeroMode(spec);
        final boolean preferLandscapeArt =
                spec != null && spec.homeHeroPreferLandscapeArt && !isSplitMode;
        final boolean titleCentered =
                spec == null ? true : (!isSplitMode && spec.homeHeroTitleCentered);
        final boolean showInlineActions = spec != null && spec.homeHeroShowInlineActions;
        final int topVignetteH = a.statusBarHeight() + a.dp(82);
        final int bottomDissolveH = Math.round(effectiveHeroH * 0.42f);
        final int containerPadL =
                (shell != null && shell.contentContainer != null)
                        ? shell.contentContainer.getPaddingLeft()
                        : 0;
        final int containerPadR =
                (shell != null && shell.contentContainer != null)
                        ? shell.contentContainer.getPaddingRight()
                        : 0;
        final int safeInsetL =
                spec != null
                        ? Math.max(
                                0,
                                spec.combinedSafeInsetsPx.left
                                        - Math.max(shell.getSideRailLeftPx(), containerPadL))
                        : 0;
        final int safeInsetR =
                spec != null
                        ? Math.max(
                                0,
                                spec.combinedSafeInsetsPx.right
                                        - Math.max(shell.getSideRailRightPx(), containerPadR))
                        : 0;
        final int safeInsetT =
                spec != null
                        ? Math.max(a.statusBarHeight(), spec.combinedSafeInsetsPx.top)
                        : a.statusBarHeight();

        for (int idx = 0; idx < count; idx++) {
            final int slideIdx = idx;
            final Cms.Video featured = featuredList.get(idx);
            final FrameLayout slide = new FrameLayout(a);
            slide.setBackgroundColor(Color.TRANSPARENT);

            final MobileImmersiveBackdropView backdropView = new MobileImmersiveBackdropView(a);
            backdropView.setTag("home-hero-backdrop");
            slideBackdrops[idx] = backdropView;

            // Hidden proxy ImageView strictly for portrait HTTP HD poster loading via ImageLoader
            final ImageView posterProxy = new ImageView(a);
            posterProxy.setScaleType(ImageView.ScaleType.CENTER_CROP);
            posterProxy.setVisibility(View.GONE);
            slide.addView(posterProxy, new FrameLayout.LayoutParams(1, 1));

            // Seamless iOS 8-stop non-linear atmospheric dissolve synchronized live with Layer 0
            final HeroBottomDissolveView bottomScrim = new HeroBottomDissolveView(a);
            slideDissolves[idx] = bottomScrim;

            final LinearLayout copy = a.vertical();
            copy.setGravity(titleCentered ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT);

            final LinearLayout eyebrow = a.row();
            eyebrow.setGravity(Gravity.CENTER_VERTICAL);
            eyebrow.setPadding(a.dp(10), a.dp(4), a.dp(11), a.dp(4));

            final MobileIcons.IconView sp =
                    MobileIcons.create(a, MobileIcons.IC_SPARKLE, 12f, 0xFF5AC8FA);
            sp.setFilled(true);
            LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(a.dp(12), a.dp(12));
            spLp.rightMargin = a.dp(4);
            eyebrow.addView(sp, spLp);

            String eyebrowLabel;
            if (MobileCuratedDiscovery.isCuratedSite(site)
                    || (featured.id != null && featured.id.startsWith("curated:"))) {
                eyebrowLabel = MobileCuratedDiscovery.heroEyebrowFor(featured);
            } else {
                MobileHeroRecommendConfig.Config hCfg =
                        !isPrivateSite ? MobileHeroRecommendConfig.load(a) : null;
                String catSuffix = "";
                if (hCfg != null && !MobileHeroRecommendConfig.MODE_CURATED.equals(hCfg.mode)) {
                    if (!hCfg.siteCategoryName.isEmpty()) {
                        catSuffix = " · " + hCfg.siteCategoryName;
                    } else if (!hCfg.isAllCategories()) {
                        catSuffix =
                                " · "
                                        + MobileHeroRecommendConfig.formatCategoriesShort(
                                                hCfg.categories);
                    }
                }
                eyebrowLabel = "今日首推 · " + site.name + catSuffix;
            }
            final TextView eyeText = a.text(eyebrowLabel, 11f, Color.WHITE);
            eyeText.setTypeface(null, Typeface.BOLD);
            eyeText.setSingleLine(true);
            eyeText.setEllipsize(TextUtils.TruncateAt.END);
            eyeText.setMaxWidth(Math.max(a.dp(120), effectiveHeroW - a.dp(96)));
            eyebrow.addView(eyeText);
            LinearLayout.LayoutParams eyeLp = new LinearLayout.LayoutParams(-2, -2);
            eyeLp.bottomMargin = a.dp(8);
            copy.addView(eyebrow, eyeLp);

            final MobileArtisticTitleView titleView = new MobileArtisticTitleView(a);
            titleView.setTag("home-hero-title");
            slideTitles[idx] = titleView;
            LinearLayout.LayoutParams titleLp =
                    new LinearLayout.LayoutParams(titleCentered ? -1 : -2, -2);
            copy.addView(titleView, titleLp);

            StringBuilder meta = new StringBuilder();
            if (featured.year != null && !featured.year.trim().isEmpty()) {
                meta.append(featured.year.trim());
            }
            if (featured.area != null && !featured.area.trim().isEmpty()) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append(featured.area.trim());
            }
            if (featured.remarks != null && !featured.remarks.trim().isEmpty()) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append(featured.remarks.trim());
            }
            final TextView metaTv;
            if (meta.length() > 0) {
                metaTv = a.text(meta.toString(), 12.5f, 0xE6FFFFFF);
                metaTv.setGravity(titleCentered ? Gravity.CENTER : Gravity.LEFT);
                metaTv.setSingleLine(true);
                metaTv.setEllipsize(TextUtils.TruncateAt.END);
                metaTv.setPadding(0, a.dp(5), 0, 0);
                copy.addView(metaTv, new LinearLayout.LayoutParams(-1, -2));
            } else {
                metaTv = null;
            }

            final LinearLayout favCta;
            final MobileIcons.IconView favIc;
            final TextView favLbl;
            if (showInlineActions) {
                LinearLayout actionRow = a.row();
                actionRow.setGravity(
                        (titleCentered ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT)
                                | Gravity.CENTER_VERTICAL);
                favCta = a.row();
                favCta.setTag("home-hero-favorite");
                favCta.setGravity(Gravity.CENTER);
                favCta.setMinimumWidth(minTouchPx);
                favCta.setMinimumHeight(minTouchPx);
                favCta.setPadding(a.dp(16), a.dp(10), a.dp(18), a.dp(10));
                boolean initFav =
                        a.prefs != null
                                && Favorites.contains(
                                        a.prefs.getString(Prefs.FAVORITES, "[]"),
                                        site.key,
                                        featured.id);
                favIc =
                        MobileIcons.create(
                                a,
                                initFav ? MobileIcons.IC_HEART_FILLED : MobileIcons.IC_HEART,
                                15f,
                                initFav ? 0xFFFF453A : Color.WHITE);
                LinearLayout.LayoutParams fiLp = new LinearLayout.LayoutParams(a.dp(15), a.dp(15));
                fiLp.rightMargin = a.dp(5);
                favCta.addView(favIc, fiLp);
                favLbl = a.text(initFav ? "已收藏" : "收藏", 13.5f, Color.WHITE);
                favLbl.setSingleLine(true);
                favLbl.setMaxLines(1);
                favLbl.setEllipsize(TextUtils.TruncateAt.END);
                favLbl.setTypeface(null, Typeface.BOLD);
                favCta.addView(favLbl);
                MobileMotion.bindPress(favCta, 0.94f);
                favCta.setOnClickListener(
                        v ->
                                CloudSyncDialog.toggleFavoriteWithTombstone(
                                        a,
                                        site.key,
                                        featured,
                                        faved -> {
                                            favIc.setIcon(
                                                    faved
                                                            ? MobileIcons.IC_HEART_FILLED
                                                            : MobileIcons.IC_HEART);
                                            favIc.setTint(
                                                    faved
                                                            ? 0xFFFF453A
                                                            : favLbl.getCurrentTextColor());
                                            favLbl.setText(faved ? "已收藏" : "收藏");
                                            MobileMotion.popBounce(favIc);
                                        }));
                actionRow.addView(favCta, new LinearLayout.LayoutParams(-2, minTouchPx));
                LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(-2, -2);
                actLp.topMargin = a.dp(10);
                copy.addView(actionRow, actLp);
            } else {
                favCta = null;
                favIc = null;
                favLbl = null;
            }
            slidePlayViews[idx] = null;

            final int baseLeftPad;
            final int baseRightPad;
            final int[] activeTitleMaxW = {
                spec != null && spec.homeHeroTitleMaxWidthPx > 0
                        ? spec.homeHeroTitleMaxWidthPx
                        : Math.max(a.dp(140), effectiveHeroW - horizMarginPx * 2)
            };
            final int artSlotW;
            final int artSlotH;
            final int initDisplayMode;
            final int initScrimMode;

            if (isTabletopMode) {
                int topArtH =
                        spec.hingeRectPx != null && spec.hingeRectPx.top > 0
                                ? spec.hingeRectPx.top
                                : Math.max(a.dp(180), spec.homeHeroHeightPx);
                int hingeH =
                        spec.hingeRectPx != null && spec.hingeRectPx.height() > 0
                                ? spec.hingeRectPx.height()
                                : a.dp(16);
                int botDeckH = Math.max(a.dp(140), effectiveHeroH - topArtH - hingeH);
                artSlotW = effectiveHeroW;
                artSlotH = topArtH;
                initDisplayMode = MobileImmersiveBackdropView.MODE_TABLETOP_TOP_MEDIA;
                initScrimMode = MobileImmersiveBackdropView.SCRIM_NONE;
                baseLeftPad = horizMarginPx + safeInsetL;
                baseRightPad = horizMarginPx + safeInsetR;
                activeTitleMaxW[0] =
                        Math.min(
                                activeTitleMaxW[0],
                                Math.max(a.dp(140), effectiveHeroW - baseLeftPad - baseRightPad));

                LinearLayout tabletopCol = a.vertical();
                FrameLayout topArtPane = new FrameLayout(a);
                topArtPane.addView(backdropView, new FrameLayout.LayoutParams(-1, -1));
                View topScrim = new View(a);
                topScrim.setBackground(
                        new GradientDrawable(
                                GradientDrawable.Orientation.TOP_BOTTOM,
                                new int[] {0x75000000, 0x29000000, Color.TRANSPARENT}));
                topArtPane.addView(
                        topScrim,
                        new FrameLayout.LayoutParams(
                                -1, Math.min(topVignetteH, topArtH / 2), Gravity.TOP));
                tabletopCol.addView(topArtPane, new LinearLayout.LayoutParams(-1, topArtH));

                View hingeSpacer = new View(a);
                hingeSpacer.setTag("home-hero-hinge-spacer");
                hingeSpacer.setClickable(false);
                hingeSpacer.setFocusable(false);
                tabletopCol.addView(hingeSpacer, new LinearLayout.LayoutParams(-1, hingeH));

                FrameLayout bottomDeckHost = new FrameLayout(a);
                bottomDeckHost.addView(
                        bottomScrim, new FrameLayout.LayoutParams(-1, botDeckH, Gravity.BOTTOM));
                copy.setPadding(baseLeftPad, a.dp(10), baseRightPad, a.dp(count > 1 ? 28 : 14));
                FrameLayout.LayoutParams deckLp =
                        new FrameLayout.LayoutParams(
                                -1,
                                -2,
                                Gravity.CENTER_VERTICAL
                                        | (titleCentered
                                                ? Gravity.CENTER_HORIZONTAL
                                                : Gravity.LEFT));
                bottomDeckHost.addView(copy, deckLp);
                tabletopCol.addView(bottomDeckHost, new LinearLayout.LayoutParams(-1, botDeckH));
                slide.addView(tabletopCol, new FrameLayout.LayoutParams(-1, -1));
            } else if (isSplitMode) {
                float liveDensity =
                        (spec != null && spec.density > 0f)
                                ? spec.density
                                : Math.max(1f, a.getResources().getDisplayMetrics().density);
                int minLeftPx = Math.round(120f * liveDensity);
                int minRightPx = Math.round(140f * liveDensity);
                int leftW;
                int gapW;
                if (spec.homeMode == MobilePostureLayout.HeroLayoutMode.BOOK_LEFT_ART_RIGHT_DECK
                        && spec.hingeRectPx != null
                        && spec.hingeRectPx.width() > 0) {
                    int holderOffsetX = shell.getSideRailLeftPx();
                    int hingeRelLeft = Math.max(minLeftPx, spec.hingeRectPx.left - holderOffsetX);
                    gapW = Math.max(Math.round(16f * liveDensity), spec.hingeRectPx.width());
                    leftW =
                            Math.max(
                                    minLeftPx,
                                    Math.min(effectiveHeroW - minRightPx - gapW, hingeRelLeft));
                } else {
                    gapW =
                            Math.round(
                                    (spec.homeMode
                                                            == MobilePostureLayout.HeroLayoutMode
                                                                    .LOW_LANDSCAPE_SPLIT
                                                    ? 14f
                                                    : 18f)
                                            * liveDensity);
                    float ratio =
                            spec.homeMode == MobilePostureLayout.HeroLayoutMode.LOW_LANDSCAPE_SPLIT
                                    ? 0.45f
                                    : 0.48f;
                    leftW = Math.max(minLeftPx, Math.round((effectiveHeroW - gapW) * ratio));
                }
                int rightW = Math.max(minRightPx, effectiveHeroW - leftW - gapW);
                artSlotW = leftW;
                artSlotH = effectiveHeroH;
                initDisplayMode = MobileImmersiveBackdropView.MODE_FULL_BLEED_PORTRAIT;
                initScrimMode = MobileImmersiveBackdropView.SCRIM_NONE;
                baseLeftPad = a.dp(8);
                baseRightPad = horizMarginPx + safeInsetR;
                activeTitleMaxW[0] =
                        Math.min(
                                activeTitleMaxW[0],
                                Math.max(a.dp(120), rightW - baseLeftPad - baseRightPad));

                LinearLayout splitRow = a.row();
                FrameLayout artPane = new FrameLayout(a);
                artPane.addView(backdropView, new FrameLayout.LayoutParams(-1, -1));
                View topScrim = new View(a);
                topScrim.setBackground(
                        new GradientDrawable(
                                GradientDrawable.Orientation.TOP_BOTTOM,
                                new int[] {
                                    p.isDark ? 0x75000000 : 0x42000000,
                                    p.isDark ? 0x29000000 : 0x16000000,
                                    Color.TRANSPARENT
                                }));
                artPane.addView(
                        topScrim, new FrameLayout.LayoutParams(-1, topVignetteH, Gravity.TOP));
                artPane.addView(
                        bottomScrim,
                        new FrameLayout.LayoutParams(-1, bottomDissolveH, Gravity.BOTTOM));
                HeroHorizontalDissolveView rightFeather = new HeroHorizontalDissolveView(a, true);
                rightFeather.setAtmosphereColor(liveAtmoRef[0]);
                slideSideDissolves[idx] = rightFeather;
                int rightFeatherW = Math.max(a.dp(44), Math.round(leftW * 0.32f));
                artPane.addView(
                        rightFeather,
                        new FrameLayout.LayoutParams(rightFeatherW, -1, Gravity.RIGHT));
                splitRow.addView(artPane, new LinearLayout.LayoutParams(leftW, -1));

                View hingeSpacer = new View(a);
                hingeSpacer.setTag("home-hero-hinge-spacer");
                hingeSpacer.setClickable(false);
                hingeSpacer.setFocusable(false);
                splitRow.addView(hingeSpacer, new LinearLayout.LayoutParams(gapW, -1));

                FrameLayout rightDeckHost = new FrameLayout(a);
                int topCopyPad = Math.max(a.dp(16), safeInsetT + a.dp(46));
                copy.setPadding(baseLeftPad, topCopyPad, baseRightPad, a.dp(count > 1 ? 28 : 14));
                rightDeckHost.addView(
                        copy,
                        new FrameLayout.LayoutParams(
                                -1, -2, Gravity.LEFT | Gravity.CENTER_VERTICAL));
                splitRow.addView(rightDeckHost, new LinearLayout.LayoutParams(rightW, -1));
                slide.addView(splitRow, new FrameLayout.LayoutParams(-1, -1));
            } else {
                artSlotW = effectiveHeroW;
                artSlotH = effectiveHeroH;
                initDisplayMode =
                        preferLandscapeArt
                                ? MobileImmersiveBackdropView.MODE_WIDE_LANDSCAPE_16_9
                                : MobileImmersiveBackdropView.MODE_FULL_BLEED_PORTRAIT;
                // In Light Mode, avoid dark SCRIM_BOTTOM_CENTER and dark SCRIM_LEFT_NARRATIVE
                // overlays (which either create dark blocks or force white-on-white copy over the
                // Daylight Alabaster bottom dissolve). Dark Mode keeps SCRIM_LEFT_NARRATIVE for
                // left-aligned wide tablet copy, while Light Mode uses a high-key left wash.
                initScrimMode =
                        (!titleCentered && p.isDark)
                                ? MobileImmersiveBackdropView.SCRIM_LEFT_NARRATIVE
                                : MobileImmersiveBackdropView.SCRIM_NONE;
                int stageEdgePad =
                        a.dp(
                                MobileLargeScreenPolicy.curatedHorizontalPaddingDp(
                                        effectiveHeroW
                                                / Math.max(
                                                        1f,
                                                        a.getResources()
                                                                .getDisplayMetrics()
                                                                .density)));
                int alignedHorizPad = Math.max(horizMarginPx, stageEdgePad);
                baseLeftPad = alignedHorizPad + safeInsetL;
                baseRightPad = alignedHorizPad + safeInsetR;
                activeTitleMaxW[0] =
                        Math.min(
                                activeTitleMaxW[0],
                                Math.max(a.dp(140), effectiveHeroW - baseLeftPad - baseRightPad));

                slide.addView(backdropView, new FrameLayout.LayoutParams(-1, -1, Gravity.TOP));

                if (!titleCentered && !p.isDark) {
                    HeroHorizontalDissolveView leftLightWash =
                            new HeroHorizontalDissolveView(a, false);
                    leftLightWash.setAtmosphereColor(liveAtmoRef[0]);
                    slideSideDissolves[idx] = leftLightWash;
                    int washW = Math.max(a.dp(220), Math.round(effectiveHeroW * 0.68f));
                    slide.addView(
                            leftLightWash, new FrameLayout.LayoutParams(washW, -1, Gravity.LEFT));
                }

                // Top cinema vignette keeping status bar & floating Marco Movie header crisp even
                // over bright posters
                View topScrim = new View(a);
                topScrim.setBackground(
                        new GradientDrawable(
                                GradientDrawable.Orientation.TOP_BOTTOM,
                                new int[] {0xB8000000, 0x5C000000, Color.TRANSPARENT}));
                slide.addView(
                        topScrim, new FrameLayout.LayoutParams(-1, topVignetteH, Gravity.TOP));

                // Subtle mid-band readability cushion placed STRICTLY UNDERNEATH bottomScrim and
                // returning to transparent before y = effectiveHeroH so zero horizontal seam line
                // can ever form across the bottom edge of the Hero billboard!
                if (p.isDark || titleCentered) {
                    View textCushion = new View(a);
                    textCushion.setClickable(false);
                    textCushion.setBackground(
                            new GradientDrawable(
                                    GradientDrawable.Orientation.TOP_BOTTOM,
                                    new int[] {
                                        Color.TRANSPARENT,
                                        p.isDark ? 0x4A06080E : 0x1606080E,
                                        Color.TRANSPARENT
                                    }));
                    FrameLayout.LayoutParams tcLp =
                            new FrameLayout.LayoutParams(
                                    -1, Math.round(effectiveHeroH * 0.36f), Gravity.BOTTOM);
                    tcLp.bottomMargin = Math.round(effectiveHeroH * 0.04f);
                    slide.addView(textCushion, tcLp);
                }

                int effectiveBottomDissolveH =
                        (!titleCentered && !p.isDark)
                                ? Math.round(effectiveHeroH * 0.44f)
                                : bottomDissolveH;
                slide.addView(
                        bottomScrim,
                        new FrameLayout.LayoutParams(-1, effectiveBottomDissolveH, Gravity.BOTTOM));

                copy.setPadding(baseLeftPad, 0, baseRightPad, 0);
                FrameLayout.LayoutParams copyLp =
                        new FrameLayout.LayoutParams(
                                -1,
                                -2,
                                Gravity.BOTTOM
                                        | (titleCentered
                                                ? Gravity.CENTER_HORIZONTAL
                                                : Gravity.LEFT));
                copyLp.bottomMargin =
                        a.dp(count > 1 ? (!titleCentered ? 26 : 18) : (!titleCentered ? 14 : 8));
                slide.addView(copy, copyLp);
            }

            backdropView.configureAppearance(
                    initDisplayMode, initScrimMode, p.isDark, liveAtmoRef[0], reducedMotion);

            final int[] currentTitleMaxW = {activeTitleMaxW[0]};
            final Runnable syncAmbientRightClearance =
                    () -> {
                        if (isSplitMode || isTabletopMode || titleCentered) return;
                        int clearance =
                                backdropView.isPortraitAmbientExtensionActive()
                                        ? backdropView.getRecommendedTextRightClearancePx()
                                        : 0;
                        int nextRightPad = Math.max(baseRightPad, clearance);
                        if (copy.getPaddingRight() != nextRightPad) {
                            copy.setPadding(
                                    copy.getPaddingLeft(),
                                    copy.getPaddingTop(),
                                    nextRightPad,
                                    copy.getPaddingBottom());
                        }
                        int clampedW =
                                Math.min(
                                        activeTitleMaxW[0],
                                        Math.max(
                                                a.dp(120),
                                                effectiveHeroW - baseLeftPad - nextRightPad));
                        if (clampedW != currentTitleMaxW[0]) {
                            currentTitleMaxW[0] = clampedW;
                            boolean hasDarkScrim =
                                    initScrimMode != MobileImmersiveBackdropView.SCRIM_NONE;
                            boolean useLight =
                                    hasDarkScrim
                                            || useLightInkForHeroAtmo(liveAtmoRef[0], p.isDark);
                            titleView.configureLayout(
                                    clampedW,
                                    titleMaxH,
                                    false,
                                    useLight,
                                    p.isDark,
                                    fontScale,
                                    reducedMotion);
                        }
                    };
            backdropView.addOnLayoutChangeListener(
                    (v, l, t, r, b, ol, ot, or, ob) -> syncAmbientRightClearance.run());

            final Boolean[] lastSlideLight = {null};
            slideInkUpdaters[idx] =
                    () -> {
                        // When MobileImmersiveBackdropView renders a dark cinema scrim behind the
                        // copy column, keep foreground title & copy in crisp light ink even in
                        // Light Mode so contrast never collapses onto a dark scrim.
                        boolean hasDarkScrim =
                                initScrimMode != MobileImmersiveBackdropView.SCRIM_NONE;
                        boolean useLight =
                                hasDarkScrim || useLightInkForHeroAtmo(liveAtmoRef[0], p.isDark);
                        if (lastSlideLight[0] != null && lastSlideLight[0] == useLight) return;
                        lastSlideLight[0] = useLight;
                        int primaryInk = useLight ? Color.WHITE : 0xFF141821;
                        int secondaryInk = useLight ? 0xE6FFFFFF : 0xCC141821;
                        GradientDrawable eyeBg = a.bg(useLight ? 0x2BFFFFFF : 0xD8FFFFFF, 999);
                        eyeBg.setStroke(
                                MobileTheme.hairlinePx(a), useLight ? 0x42FFFFFF : 0x22000000);
                        eyebrow.setBackground(eyeBg);
                        sp.setTint(useLight ? 0xFF5AC8FA : p.accent);
                        eyeText.setTextColor(primaryInk);
                        titleView.configureLayout(
                                currentTitleMaxW[0],
                                titleMaxH,
                                titleCentered,
                                useLight,
                                p.isDark,
                                fontScale,
                                reducedMotion);
                        if (metaTv != null) {
                            metaTv.setTextColor(secondaryInk);
                            metaTv.setShadowLayer(
                                    a.dp(useLight ? 4f : 2f),
                                    0f,
                                    a.dp(useLight ? 1f : 0f),
                                    useLight ? 0x80000000 : 0x38FFFFFF);
                        }
                        if (favCta != null && favLbl != null && favIc != null) {
                            GradientDrawable favBg = a.bg(useLight ? 0x380E121C : 0xD8FFFFFF, 999);
                            favBg.setStroke(
                                    MobileTheme.hairlinePx(a), useLight ? 0x4DFFFFFF : 0x22000000);
                            favCta.setBackground(favBg);
                            favLbl.setTextColor(primaryInk);
                            boolean faved =
                                    a.prefs != null
                                            && Favorites.contains(
                                                    a.prefs.getString(Prefs.FAVORITES, "[]"),
                                                    site.key,
                                                    featured.id);
                            favIc.setTint(faved ? 0xFFFF453A : primaryInk);
                        }
                    };
            slideInkUpdaters[idx].run();

            final boolean isFixture =
                    (sQaFixtureSite != null && site == sQaFixtureSite)
                            || (featured.poster != null
                                    && featured.poster.startsWith("fixture://"));
            final boolean effectivePrivateArt = isPrivateSite || isFixture;
            String genreHint = safeStr(featured.genre) + " " + safeStr(featured.remarks);
            MobileClearLogoResolver.LogoRequest logoReq =
                    buildHomeLogoRequest(
                            featured, effectivePrivateArt, currentTitleMaxW[0], titleMaxH);
            titleView.bindWork(a, logoReq, safeStr(featured.title), genreHint);

            final long artGen = backdropView.nextBindGeneration();
            final boolean hasHttpPoster = isHttpUrl(featured.poster);
            final String curatedBd =
                    (MobileCuratedDiscovery.isCuratedSite(site)
                                    || (featured.id != null && featured.id.startsWith("curated:")))
                            ? safeStr(MobileCuratedDiscovery.backdropFor(featured))
                            : "";
            final String directBackdropUrl =
                    (isHttpUrl(curatedBd) && !curatedBd.equals(safeStr(featured.poster)))
                            ? curatedBd
                            : "";
            final boolean slidePreferLandscape =
                    MobileHeroArtworkResolver.shouldPreferLandscapeForSlot(
                            preferLandscapeArt, artSlotW, artSlotH);
            final MobileHeroArtworkResolver.HeroArtRequest artReq =
                    new MobileHeroArtworkResolver.HeroArtRequest(
                            0,
                            inferMediaType(featured),
                            safeStr(featured.title),
                            safeStr(featured.year),
                            safeStr(featured.poster),
                            directBackdropUrl,
                            slidePreferLandscape,
                            effectivePrivateArt,
                            artSlotW,
                            artSlotH);
            final boolean[] hdSlotResolved = {false};
            final Cms.Video fallbackArtVideo;
            if (slidePreferLandscape && !directBackdropUrl.isEmpty()) {
                fallbackArtVideo = new Cms.Video();
                fallbackArtVideo.id = featured.id;
                fallbackArtVideo.title = featured.title;
                fallbackArtVideo.year = featured.year;
                fallbackArtVideo.poster = directBackdropUrl;
            } else {
                fallbackArtVideo = featured;
            }
            final Runnable loadPortraitFallback =
                    () ->
                            ImageLoader.loadHeroHdPoster(
                                    a,
                                    fallbackArtVideo,
                                    posterProxy,
                                    isPrivateSite,
                                    slideIdx == initialIdx,
                                    bmp -> {
                                        if (bmp == null || bmp.isRecycled() || hdSlotResolved[0]) {
                                            return;
                                        }
                                        boolean isLand = bmp.getWidth() > bmp.getHeight() * 1.15f;
                                        int extracted =
                                                extractHeroLowerBandColor(
                                                        bmp, slideAtmos[slideIdx]);
                                        int nextMode = initDisplayMode;
                                        if (slidePreferLandscape
                                                && !isLand
                                                && !isSplitMode
                                                && !isTabletopMode) {
                                            nextMode =
                                                    MobileImmersiveBackdropView
                                                            .MODE_WIDE_PORTRAIT_AMBIENT_EXTENSION;
                                        } else if (isLand && artSlotW > artSlotH) {
                                            nextMode =
                                                    MobileImmersiveBackdropView
                                                            .MODE_WIDE_LANDSCAPE_16_9;
                                        }
                                        backdropView.configureAppearance(
                                                nextMode,
                                                initScrimMode,
                                                p.isDark,
                                                liveAtmoRef[0],
                                                reducedMotion);
                                        backdropView.setArtwork(
                                                artGen, bmp, isLand, extracted, extracted,
                                                extracted, 0.25f);
                                        syncAmbientRightClearance.run();
                                        slideAtmos[slideIdx] =
                                                resolveHeroEdgeDiffusionColor(extracted, p.isDark);
                                        applyLiveAtmo.run();
                                    });

            // Paint warm cached artwork immediately on Frame 0 when present; otherwise load fast
            // curated backdrop / HD poster immediately on BOTH phones and tablets so slides never
            // sit blank while TMDB high-res artwork resolves in the background!
            MobileHeroArtworkResolver.ResolvedHeroArt warmArt =
                    MobileHeroArtworkResolver.peekMemory(artReq);
            if (warmArt != null && warmArt.isValid()) {
                hdSlotResolved[0] = true;
                int warmMode = initDisplayMode;
                if (slidePreferLandscape
                        && !warmArt.isLandscape
                        && !isSplitMode
                        && !isTabletopMode) {
                    warmMode = MobileImmersiveBackdropView.MODE_WIDE_PORTRAIT_AMBIENT_EXTENSION;
                } else if (warmArt.isLandscape && artSlotW > artSlotH) {
                    warmMode = MobileImmersiveBackdropView.MODE_WIDE_LANDSCAPE_16_9;
                } else if (!warmArt.isLandscape && !slidePreferLandscape) {
                    warmMode = MobileImmersiveBackdropView.MODE_FULL_BLEED_PORTRAIT;
                }
                backdropView.configureAppearance(
                        warmMode, initScrimMode, p.isDark, liveAtmoRef[0], reducedMotion);
                backdropView.setArtwork(
                        artGen,
                        warmArt.bitmap,
                        warmArt.isLandscape,
                        warmArt.dominantColor,
                        warmArt.secondaryColor,
                        warmArt.bottomEdgeColor,
                        warmArt.highKeyFactor);
                syncAmbientRightClearance.run();
                slideAtmos[slideIdx] =
                        resolveHeroEdgeDiffusionColor(warmArt.bottomEdgeColor, p.isDark);
            } else if ((hasHttpPoster || !directBackdropUrl.isEmpty()) && !isFixture) {
                loadPortraitFallback.run();
            }
            MobileHeroArtworkResolver.resolveAsync(
                    a,
                    artReq,
                    art -> {
                        if (art != null && art.isValid()) {
                            hdSlotResolved[0] = true;
                            int nextMode = initDisplayMode;
                            if (slidePreferLandscape
                                    && !art.isLandscape
                                    && !isSplitMode
                                    && !isTabletopMode) {
                                nextMode =
                                        MobileImmersiveBackdropView
                                                .MODE_WIDE_PORTRAIT_AMBIENT_EXTENSION;
                            } else if (art.isLandscape && artSlotW > artSlotH) {
                                nextMode = MobileImmersiveBackdropView.MODE_WIDE_LANDSCAPE_16_9;
                            } else if (!art.isLandscape && !slidePreferLandscape) {
                                nextMode = MobileImmersiveBackdropView.MODE_FULL_BLEED_PORTRAIT;
                            }
                            backdropView.configureAppearance(
                                    nextMode,
                                    initScrimMode,
                                    p.isDark,
                                    liveAtmoRef[0],
                                    reducedMotion);
                            backdropView.setArtwork(
                                    artGen,
                                    art.bitmap,
                                    art.isLandscape,
                                    art.dominantColor,
                                    art.secondaryColor,
                                    art.bottomEdgeColor,
                                    art.highKeyFactor);
                            syncAmbientRightClearance.run();
                            slideAtmos[slideIdx] =
                                    resolveHeroEdgeDiffusionColor(art.bottomEdgeColor, p.isDark);
                            applyLiveAtmo.run();
                        } else if (hasHttpPoster && slidePreferLandscape) {
                            loadPortraitFallback.run();
                        }
                    });

            slide.setOnClickListener(
                    v ->
                            MobilePosterTransition.openDetailFromCard(
                                    a, site, featured, slide, 0f, true));
            pager.addSlide(slide, effectiveHeroH);
        }

        billboard.addView(pager, new FrameLayout.LayoutParams(-1, effectiveHeroH));

        // Animated capsule page indicator dots
        if (count > 1 && dots != null) {
            LinearLayout dotRow = a.row();
            dotRow.setGravity(Gravity.CENTER);
            for (int i = 0; i < count; i++) {
                final int targetIdx = i;
                View dot = new View(a);
                dots[i] = dot;
                LinearLayout.LayoutParams dlp =
                        new LinearLayout.LayoutParams(
                                a.dp(i == initialIdx ? 18 : 5.5f), a.dp(5.5f));
                dlp.leftMargin = a.dp(3);
                dlp.rightMargin = a.dp(3);
                dot.setOnClickListener(v -> pager.animateToPage(targetIdx));
                dotRow.addView(dot, dlp);
            }
            FrameLayout.LayoutParams drLp =
                    new FrameLayout.LayoutParams(
                            -2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            drLp.bottomMargin = a.dp(5);
            billboard.addView(dotRow, drLp);
        }

        if (initialIdx > 0) {
            pager.snapToPage(initialIdx);
        }
        final boolean isFixtureSiteFinal =
                (sQaFixtureSite != null && site == sQaFixtureSite)
                        || (site != null && "qa_fixture".equals(site.key));
        if (isFixtureSiteFinal) {
            pager.setAutoCarouselEnabled(false);
        }
        prewarmNeighborLogo(
                a,
                featuredList,
                initialIdx,
                isPrivateSite || isFixtureSiteFinal,
                prewarmMaxW,
                titleMaxH);
        applyLiveAtmo.run();
        heroHolder.addView(billboard, new FrameLayout.LayoutParams(-1, effectiveHeroH));
    }

    /**
     * Pure-JVM helper comparing the top-5 poster-bearing Hero slides between a cold-start disk
     * snapshot and a fresh background refresh so unchanged Hero billboards stay untouched without
     * flicker or scroll jumps.
     */
    static boolean hasSameHeroLead(List<Cms.Video> prev, List<Cms.Video> next) {
        List<Cms.Video> prevHero = collectHeroCandidates(prev);
        List<Cms.Video> nextHero = collectHeroCandidates(next);
        if (prevHero.size() != nextHero.size() || prevHero.isEmpty()) return false;
        for (int i = 0; i < prevHero.size(); i++) {
            Cms.Video a = prevHero.get(i);
            Cms.Video b = nextHero.get(i);
            if (!java.util.Objects.equals(a.id, b.id)
                    || !java.util.Objects.equals(a.title, b.title)
                    || !java.util.Objects.equals(a.poster, b.poster)) {
                return false;
            }
        }
        return true;
    }

    private static String buildHeroListSignature(List<Cms.Video> items) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("rev=").append(MobileHomeSections.revision()).append(';');
        for (int i = 0; i < items.size(); i++) {
            Cms.Video v = items.get(i);
            if (v == null) continue;
            sb.append(v.id == null ? "" : v.id)
                    .append('|')
                    .append(v.title == null ? "" : v.title)
                    .append('|')
                    .append(v.poster == null ? "" : v.poster)
                    .append(';');
        }
        return sb.toString();
    }

    private static List<Cms.Video> collectHeroCandidates(List<Cms.Video> videos) {
        List<Cms.Video> out = new ArrayList<>();
        if (videos == null) return out;
        for (Cms.Video cand : videos) {
            if (cand == null) continue;
            if (cand.id != null && cand.id.startsWith("netdisk_qr:")) continue;
            if (cand.poster == null || cand.poster.trim().isEmpty()) continue;
            out.add(cand);
            if (out.size() >= 5) break;
        }
        return out;
    }

    private static void presentVideos(
            MobileRootShell shell,
            final Cms.Site site,
            List<Cms.Video> videos,
            FrameLayout heroHolder,
            HeroAtmosphereView heroAtmosphereView,
            View historyWrap,
            View curatedWrap,
            LinearLayout gridWrap,
            boolean allowHero,
            int heroHeightPx) {
        presentVideos(
                shell,
                site,
                videos,
                heroHolder,
                heroAtmosphereView,
                historyWrap,
                curatedWrap,
                gridWrap,
                allowHero,
                heroHeightPx,
                null);
    }

    private static void presentVideos(
            MobileRootShell shell,
            final Cms.Site site,
            List<Cms.Video> videos,
            FrameLayout heroHolder,
            HeroAtmosphereView heroAtmosphereView,
            View historyWrap,
            View curatedWrap,
            LinearLayout gridWrap,
            boolean allowHero,
            int heroHeightPx,
            Runnable onHeroHeightUpdated) {
        final MainActivity a = shell.a;
        final MobileTheme.Palette p = MobileTheme.of(a);
        if (videos == null || videos.isEmpty()) return;

        MobilePostureLayout.Spec spec = computeHomePostureSpec(shell);
        int contentPx = resolveHomeStageWidthPx(shell, spec);

        if (allowHero
                && a.privateMode
                && MobileHomeSections.isVisible(a, MobileHomeSections.ID_HERO_BILLBOARD)
                && heroHolder.getChildCount() == 0) {
            final List<Cms.Video> featuredList = new ArrayList<>();
            for (Cms.Video cand : videos) {
                if (cand == null) continue;
                if (cand.id != null && cand.id.startsWith("netdisk_qr:")) continue;
                if (cand.poster == null || cand.poster.trim().isEmpty()) continue;
                featuredList.add(cand);
                if (featuredList.size() >= 5) break;
            }
            if (!featuredList.isEmpty()) {
                buildImmersiveHeroBillboard(
                        shell,
                        site,
                        featuredList,
                        heroHolder,
                        heroAtmosphereView,
                        historyWrap,
                        curatedWrap,
                        contentPx,
                        heroHeightPx,
                        onHeroHeightUpdated);
            }
        }

        float contentWidthDp =
                contentPx / Math.max(1f, a.getResources().getDisplayMetrics().density);
        int densityPref = a.prefs.getInt(Prefs.MOBILE_POSTER_DENSITY, 1);
        int cols = resolvePosterColumns(contentWidthDp, a.isPortrait(), densityPref);
        int gapPx = a.dp(contentWidthDp >= 700f ? 12 : 10);
        int sidePadPx = resolveHomeHorizontalPadPx(a, shell);
        int availW = Math.max(a.dp(220), contentPx - sidePadPx * 2 - gapPx * (cols - 1));
        int cardW = availW / cols;
        int posterH = Math.round(cardW * 1.5f);

        final String rowTag = "grid-row:" + cols;
        LinearLayout row = null;
        int countInRow = 0;
        if (gridWrap.getChildCount() > 0) {
            View tail = gridWrap.getChildAt(gridWrap.getChildCount() - 1);
            if (tail instanceof LinearLayout && rowTag.equals(tail.getTag())) {
                LinearLayout tailRow = (LinearLayout) tail;
                int spacersRemoved = 0;
                for (int c = tailRow.getChildCount() - 1; c >= 0; c--) {
                    View child = tailRow.getChildAt(c);
                    if ("grid-row-spacer".equals(child.getTag())) {
                        tailRow.removeViewAt(c);
                        spacersRemoved++;
                    } else {
                        break;
                    }
                }
                if (spacersRemoved > 0
                        && tailRow.getChildCount() > 0
                        && tailRow.getChildCount() < cols) {
                    View prevCard = tailRow.getChildAt(tailRow.getChildCount() - 1);
                    if (prevCard.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                        LinearLayout.LayoutParams prevLp =
                                (LinearLayout.LayoutParams) prevCard.getLayoutParams();
                        prevLp.rightMargin = gapPx;
                        prevCard.setLayoutParams(prevLp);
                    }
                    row = tailRow;
                    countInRow = tailRow.getChildCount();
                }
            }
        }
        for (int i = 0; i < videos.size(); i++) {
            final Cms.Video v = videos.get(i);
            if (row == null || countInRow == cols) {
                row = a.row();
                row.setTag(rowTag);
                row.setGravity(Gravity.TOP);
                row.setBaselineAligned(false);
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
                rLp.bottomMargin = a.dp(14);
                gridWrap.addView(row, rLp);
                countInRow = 0;
            }
            LinearLayout card = buildPosterCard(a, cardW, posterH, v.title, v.remarks, v.poster);
            final View posterAnchor = card.findViewWithTag("poster-card-box");
            card.setOnClickListener(
                    view ->
                            MobilePosterTransition.openDetailFromCard(
                                    a,
                                    site,
                                    v,
                                    posterAnchor != null ? posterAnchor : card,
                                    12f,
                                    false));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (countInRow < cols - 1) cLp.rightMargin = gapPx;
            row.addView(card, cLp);
            countInRow++;
        }
        if (row != null && countInRow > 0 && countInRow < cols) {
            for (int pad = countInRow; pad < cols; pad++) {
                View spacer = new View(a);
                spacer.setTag("grid-row-spacer");
                LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, 1, 1f);
                if (pad < cols - 1) pLp.rightMargin = gapPx;
                row.addView(spacer, pLp);
            }
        }
    }

    static LinearLayout buildPosterCard(
            MainActivity a,
            int cardW,
            int posterH,
            String title,
            String badgeText,
            String posterUrl) {
        MobileTheme.Palette p = MobileTheme.of(a);
        LinearLayout card = a.vertical();
        FrameLayout box = new FrameLayout(a);
        box.setTag("poster-card-box");
        box.setClipToOutline(true);
        box.setBackground(MobileTheme.subtleBg(a, 12));

        ImageView img = new ImageView(a);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (posterUrl != null && !posterUrl.isEmpty() && !posterUrl.startsWith("fixture://")) {
            a.poster(posterUrl, img);
        }
        box.addView(img, new FrameLayout.LayoutParams(-1, posterH));

        int subtitleMode = a.prefs.getInt(Prefs.MOBILE_CARD_SUBTITLE, 0);
        boolean showBadge = subtitleMode != 2;
        boolean showTitle = subtitleMode != 1;

        if (showBadge && badgeText != null && !badgeText.trim().isEmpty()) {
            TextView rem = a.text(badgeText.trim(), 10f, Color.WHITE);
            rem.setSingleLine(true);
            rem.setEllipsize(TextUtils.TruncateAt.END);
            rem.setPadding(a.dp(6), a.dp(2), a.dp(6), a.dp(2));
            rem.setBackground(a.bg(0xBF0A0B0E, 6));
            FrameLayout.LayoutParams bLp =
                    new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.RIGHT);
            bLp.setMargins(a.dp(5), 0, a.dp(5), a.dp(5));
            box.addView(rem, bLp);
        }
        card.addView(box, new LinearLayout.LayoutParams(-1, posterH));

        if (showTitle) {
            TextView t = a.text(title == null ? "" : title, 12.5f, p.textPrimary);
            t.setSingleLine(true);
            t.setMaxLines(1);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setPadding(a.dp(2), a.dp(6), a.dp(2), 0);
            card.addView(t, new LinearLayout.LayoutParams(-1, -2));
        }
        MobileMotion.bindPress(card, 0.97f);
        return card;
    }

    static void openVideoOrFolder(MainActivity a, Cms.Site site, Cms.Video v) {
        if (v == null) return;
        if (a.shouldBypassDetailTransition(site, v)) {
            a.openListing(site, v);
            return;
        }
        a.open(new MainActivity.Screen(() -> a.detail(site, v)), true);
    }

    /**
     * Unified iOS-style Curated Discovery Home rendered even BEFORE the user adds any subscription
     * source: displays the full-bleed zero-seam HD Hero + all 6 editorial modules ({@link
     * MobileCuratedSection}) + smart clipboard import prompt & top-right {@code + 导入片源} CTA.
     * Tapping any item opens {@link MobileDetailScreen}, which clearly prompts to add resources.
     */
    private static void renderMediaLibraryEmptyHub(
            final MobileRootShell shell, final FrameLayout container) {
        final MainActivity a = shell.a;
        final MobileTheme.Palette p = MobileTheme.of(a);
        FrameLayout page = new FrameLayout(a);
        page.setTag("mobile-media-library-hub");
        container.addView(page, new FrameLayout.LayoutParams(-1, -1));

        final boolean classicStyle = shell.isClassicChromeStyle();
        if (!classicStyle) {
            shell.setTopBarBrandHub(
                    shell::showUnifiedSourceHubSheet, () -> PrivacySpace.openOrExit(a));
            shell.setStatusBarVeilAlpha(1f);
        }

        ScrollView sv = new ScrollView(a);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);
        int topPad =
                classicStyle
                        ? (shell.getTopDockClearancePx() + a.dp(60))
                        : (shell.getPersistentTopBarHeightPx() + a.dp(14));
        int bottomPad =
                classicStyle
                        ? (shell.getBottomDockClearancePx() + a.dp(28))
                        : (a.navigationBarHeight() + a.dp(116));
        int padH = resolveHomeHorizontalPadPx(a, shell);
        LinearLayout body = a.vertical();
        body.setPadding(padH, topPad, padH, bottomPad);
        sv.addView(body, new ScrollView.LayoutParams(-1, -2));
        page.addView(sv, new FrameLayout.LayoutParams(-1, -1));
        if (classicStyle) {
            mountClassicFloatingTopBar(shell, page, p, false);
        }

        LinearLayout heroCard = a.vertical();
        heroCard.setPadding(a.dp(18), a.dp(18), a.dp(18), a.dp(18));
        heroCard.setBackground(MobileTheme.cardBg(a, 20));
        LinearLayout headRow = a.row();
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout badge = MobileIcons.badge(a, MobileIcons.IC_FOLDER, p.accent, 42, 21);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(a.dp(42), a.dp(42));
        blp.rightMargin = a.dp(12);
        headRow.addView(badge, blp);
        LinearLayout titleCol = a.vertical();
        TextView t = a.text("资源库模式 · 智能海报墙", 17f, p.textPrimary);
        t.setTypeface(null, Typeface.BOLD);
        titleCol.addView(t);
        TextView sub =
                a.text(
                        "挂载 OpenList / AList（夸克、阿里、百度等网盘）或连接 Emby，自动刮削封面、评分与剧集简介，呈现原生海报墙。",
                        12.5f,
                        p.textSecondary);
        sub.setLineSpacing(a.dp(2.5f), 1f);
        sub.setPadding(0, a.dp(3), 0, 0);
        titleCol.addView(sub);
        headRow.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1f));
        heroCard.addView(headRow, new LinearLayout.LayoutParams(-1, -2));
        a.gap(heroCard, 14);

        TextView mountOpenListBtn = a.text("＋ 挂载 OpenList / AList（夸克网盘海报墙）", 14f, p.accentOnFill);
        mountOpenListBtn.setTypeface(null, Typeface.BOLD);
        mountOpenListBtn.setGravity(Gravity.CENTER);
        mountOpenListBtn.setBackground(MobileTheme.accentPillBg(a, 14));
        MobileMotion.bindPress(mountOpenListBtn, 0.96f);
        mountOpenListBtn.setOnClickListener(
                v -> AlistAccounts.openManager(a, () -> shell.switchTab(MobileRootShell.TAB_HOME, true)));
        heroCard.addView(mountOpenListBtn, new LinearLayout.LayoutParams(-1, a.dp(44)));
        a.gap(heroCard, 9);

        LinearLayout secondActions = a.row();
        TextView embyBtn = a.text("＋ 连接 Emby 媒体库", 13f, p.textPrimary);
        embyBtn.setTypeface(null, Typeface.BOLD);
        embyBtn.setGravity(Gravity.CENTER);
        embyBtn.setBackground(MobileTheme.pillBg(a, false, 13));
        MobileMotion.bindPress(embyBtn, 0.96f);
        embyBtn.setOnClickListener(
                v ->
                        MobileEmbyAccounts.connect(
                                a,
                                site ->
                                        a.ui.post(
                                                () ->
                                                        shell.switchTab(
                                                                MobileRootShell.TAB_HOME, true))));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, a.dp(42), 1f);
        elp.rightMargin = a.dp(8);
        secondActions.addView(embyBtn, elp);

        TextView driveBtn = a.text("个人网盘 / 离线缓存", 13f, p.textPrimary);
        driveBtn.setTypeface(null, Typeface.BOLD);
        driveBtn.setGravity(Gravity.CENTER);
        driveBtn.setBackground(MobileTheme.pillBg(a, false, 13));
        MobileMotion.bindPress(driveBtn, 0.96f);
        driveBtn.setOnClickListener(
                v -> MobileWalletCardDeck.show(a, MobileWalletCardDeck.TAB_NETDISK));
        secondActions.addView(driveBtn, new LinearLayout.LayoutParams(0, a.dp(42), 1f));
        heroCard.addView(secondActions, new LinearLayout.LayoutParams(-1, -2));

        body.addView(heroCard, new LinearLayout.LayoutParams(-1, -2));
        a.gap(body, 14);

        TextView switchBackBtn = a.text("切换回订阅源模式（长按底栏设置键也可随时切换）", 12.5f, p.accent);
        switchBackBtn.setTypeface(null, Typeface.BOLD);
        switchBackBtn.setGravity(Gravity.CENTER);
        switchBackBtn.setPadding(a.dp(14), a.dp(11), a.dp(14), a.dp(11));
        switchBackBtn.setBackground(MobileTheme.subtleBg(a, 14));
        MobileMotion.bindPress(switchBackBtn, 0.96f);
        switchBackBtn.setOnClickListener(
                v -> shell.switchAppContentMode(Prefs.CONTENT_MODE_SUBSCRIPTION));
        body.addView(switchBackBtn, new LinearLayout.LayoutParams(-1, -2));
    }

    private static void renderCuratedDiscoveryHome(
            final MobileRootShell shell, final FrameLayout container) {
        final MainActivity a = shell.a;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final View ownerShellRoot = shell.shellRoot;
        final Cms.Site curatedSite = MobileCuratedDiscovery.curatedSiteSentinel();

        FrameLayout page = new FrameLayout(a);
        container.addView(page, new FrameLayout.LayoutParams(-1, -1));

        final int defaultHeroHeightPx =
                computeImmersiveHeroHeightPx(a.windowHeight(), a.dp(436), a.dp(600));
        final MobilePostureLayout.Spec initCuratedSpec = computeHomePostureSpec(shell);
        final int[] heroHeightRef = {
            initCuratedSpec != null
                    ? resolveHeroBillboardHeightPx(a, initCuratedSpec)
                    : defaultHeroHeightPx
        };

        final CinemaViewportBackdropView curatedCinemaBackdrop = new CinemaViewportBackdropView(a);
        curatedCinemaBackdrop.setVisibility(View.GONE);
        page.addView(curatedCinemaBackdrop, new FrameLayout.LayoutParams(-1, -1));

        final ScrollView sv = new ScrollView(a);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);

        FrameLayout scrollContentHost = new FrameLayout(a);
        final HeroAtmosphereView heroAtmosphereView =
                new HeroAtmosphereView(a, heroHeightRef[0], 0, a.dp(116));
        heroAtmosphereView.viewportBackdrop = curatedCinemaBackdrop;
        scrollContentHost.addView(
                heroAtmosphereView,
                new FrameLayout.LayoutParams(-1, heroHeightRef[0] + a.dp(116), Gravity.TOP));

        final boolean showHero =
                MobileHomeSections.isVisible(a, MobileHomeSections.ID_HERO_BILLBOARD);
        final boolean showHistorySection =
                MobileHomeSections.isVisible(a, MobileHomeSections.ID_WATCH_HISTORY)
                        && !a.watchHistory().isEmpty();
        final List<String> enabledCurated = MobileHomeSections.visibleCuratedIds(a);
        final boolean allHidden = MobileHomeSections.areAllHidden(a, false);

        final boolean classicStyle = shell.isClassicChromeStyle();
        final int standardTopPad =
                classicStyle
                        ? (shell.getTopDockClearancePx() + a.dp(56))
                        : (shell.getPersistentTopBarHeightPx() + a.dp(6));
        final LinearLayout body = a.vertical();
        body.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        final int bottomPad =
                classicStyle
                        ? (shell.getBottomDockClearancePx() + a.dp(24))
                        : (a.navigationBarHeight() + a.dp(116));
        body.setPadding(0, standardTopPad, 0, bottomPad);
        scrollContentHost.addView(body, new FrameLayout.LayoutParams(-1, -2));
        sv.addView(scrollContentHost, new ScrollView.LayoutParams(-1, -2));
        page.addView(sv, new FrameLayout.LayoutParams(-1, -1));

        final FrameLayout heroHolder = new FrameLayout(a);
        heroHolder.setClipChildren(true);
        heroHolder.setClipToPadding(true);
        heroHolder.setVisibility(View.GONE);
        heroAtmosphereView.setVisibility(View.GONE);
        body.addView(heroHolder, new LinearLayout.LayoutParams(-1, -2));

        // Optional 1-tap clipboard import banner when user copied a source URL
        final String detectedClip = detectClipboardCandidate(a);
        if (detectedClip != null) {
            String kind = UiWidgets.classifyImportCandidate(detectedClip);
            final LinearLayout clipBanner = a.row();
            clipBanner.setGravity(Gravity.CENTER_VERTICAL);
            clipBanner.setBackground(MobileTheme.cardBg(a, 16));
            clipBanner.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
            TextView cTxt = a.text("检测到剪贴板中的" + kind, 13f, p.textPrimary);
            cTxt.setTypeface(null, Typeface.BOLD);
            clipBanner.addView(cTxt, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView cBtn = a.text("立即导入", 12.5f, p.accentOnFill);
            cBtn.setTypeface(null, Typeface.BOLD);
            cBtn.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
            cBtn.setBackground(MobileTheme.accentPillBg(a, 999));
            MobileMotion.bindPress(cBtn, 0.94f);
            cBtn.setOnClickListener(v -> UiWidgets.pasteConfigFromClipboard(a));
            clipBanner.addView(cBtn);
            LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(-1, -2);
            cbLp.setMargins(a.dp(16), a.dp(10), a.dp(16), a.dp(4));
            body.addView(clipBanner, cbLp);
        }

        final LinearLayout historyWrap = a.vertical();
        body.addView(historyWrap, new LinearLayout.LayoutParams(-1, -2));
        if (showHistorySection) {
            renderContinueWatchingStrip(a, shell, historyWrap);
        } else {
            historyWrap.setVisibility(View.GONE);
        }
        HISTORY_REFRESHERS.put(
                container,
                () -> {
                    if (!UiCompat.isAttached(historyWrap)) return;
                    if (!MobileHomeSections.isVisible(a, MobileHomeSections.ID_WATCH_HISTORY)) {
                        historyWrap.setVisibility(View.GONE);
                        return;
                    }
                    renderContinueWatchingStrip(a, shell, historyWrap);
                    Object liveAtmoObj = heroHolder.getTag();
                    if (heroHolder.getChildCount() > 0 && liveAtmoObj instanceof Integer) {
                        boolean lightInk = useLightInkForHeroAtmo((Integer) liveAtmoObj, p.isDark);
                        applyFirstShelfInk(
                                historyWrap,
                                p,
                                historyWrap.getVisibility() == View.VISIBLE,
                                lightInk);
                    }
                });

        final LinearLayout curatedWrap = a.vertical();
        curatedWrap.setPadding(0, 0, 0, a.dp(10));
        curatedWrap.setVisibility(enabledCurated.isEmpty() ? View.GONE : View.VISIBLE);
        body.addView(curatedWrap, new LinearLayout.LayoutParams(-1, -2));

        if (allHidden) {
            body.addView(buildAllSectionsHiddenCard(shell), new LinearLayout.LayoutParams(-1, -2));
        }

        // Dual Top Header: Classic floating Brand + 3 compact pills OR Editorial PersistentTopBar
        final ClassicHomeTopBar classicTopBar =
                classicStyle ? mountClassicFloatingTopBar(shell, page, p, false) : null;
        if (!classicStyle) {
            shell.setTopBarBrandHub(
                    shell::showUnifiedSourceHubSheet, () -> PrivacySpace.openOrExit(a));
        }
        final boolean[] heroVisibleFlag = {false};
        final Boolean[] lastOverHeroState = {null};
        final Runnable syncPolarity =
                () -> {
                    if (page.getParent() != container
                            || shell.shellRoot != ownerShellRoot
                            || a.mobileShell != shell) {
                        return;
                    }
                    int scrollY = sv.getScrollY();
                    boolean hasHero = heroVisibleFlag[0];
                    int curHeroH = Math.max(a.dp(200), heroHeightRef[0]);
                    if (hasHero) {
                        float scrollMix = computeScrollBackgroundTransition(scrollY, curHeroH);
                        ActiveHeroSession liveSess = sActiveHeroSession.get();
                        if (liveSess != null
                                && liveSess.heroHolder == heroHolder
                                && Math.abs(liveSess.scrollTransitionProgress - scrollMix)
                                        > 0.008f) {
                            liveSess.scrollTransitionProgress = scrollMix;
                            if (liveSess.scrollAtmoUpdater != null) {
                                liveSess.scrollAtmoUpdater.run();
                            }
                        }
                    }
                    if (classicTopBar != null) {
                        classicTopBar.updateScrollState(
                                shell,
                                a,
                                p,
                                page,
                                container,
                                ownerShellRoot,
                                scrollY,
                                hasHero,
                                curHeroH,
                                standardTopPad,
                                lastOverHeroState);
                        return;
                    }
                    shell.updateTopBarScrolled(MobileRootShell.TAB_HOME, scrollY > a.dp(8));
                    boolean overHero =
                            hasHero
                                    && computeHeroHeaderOverState(
                                            scrollY, curHeroH, lastOverHeroState[0]);
                    if (lastOverHeroState[0] != null && lastOverHeroState[0] == overHero) return;
                    lastOverHeroState[0] = overHero;
                    shell.updateTopBarOverHero(MobileRootShell.TAB_HOME, overHero);
                    if (shell.isHomeTabActive()) {
                        a.updateMobileStatusBarIconPolarity(overHero);
                    }
                };
        syncPolarity.run();
        shell.bindReturnToTop(page, sv, syncPolarity);

        final Runnable onCuratedHeroHeightUpdated =
                () -> {
                    boolean hasHero = showHero && heroHolder.getChildCount() > 0;
                    heroVisibleFlag[0] = hasHero;
                    heroHolder.setVisibility(hasHero ? View.VISIBLE : View.GONE);
                    heroAtmosphereView.setVisibility(hasHero ? View.VISIBLE : View.GONE);
                    curatedCinemaBackdrop.setVisibility(hasHero ? View.VISIBLE : View.GONE);
                    MobilePostureLayout.Spec liveSpec = computeHomePostureSpec(shell);
                    if (liveSpec != null) {
                        heroHeightRef[0] = resolveHeroBillboardHeightPx(a, liveSpec);
                    }
                    int curHeroH = Math.max(a.dp(200), heroHeightRef[0]);
                    int solidPast = 0;
                    int dissolveLen = a.dp(500);
                    heroAtmosphereView.setDissolveRange(curHeroH + solidPast, dissolveLen);
                    ViewGroup.LayoutParams atmoLp = heroAtmosphereView.getLayoutParams();
                    int desiredAtmoH = curHeroH + solidPast + dissolveLen;
                    if (atmoLp != null && atmoLp.height != desiredAtmoH) {
                        atmoLp.height = desiredAtmoH;
                        heroAtmosphereView.setLayoutParams(atmoLp);
                    }
                    curatedWrap.setPadding(0, hasHero ? 0 : a.dp(6), 0, a.dp(10));
                    int topPad = hasHero ? 0 : standardTopPad;
                    if (body.getPaddingTop() != topPad) {
                        body.setPadding(0, topPad, 0, bottomPad);
                    }
                    lastOverHeroState[0] = null;
                    syncPolarity.run();
                };

        final int contentPx = resolveHomeStageWidthPx(shell, initCuratedSpec);
        final boolean[] heroBuiltWithLivePosters = {false};

        final Runnable renderAll =
                () -> {
                    if (a.isFinishing()
                            || page.getParent() != container
                            || shell.shellRoot != ownerShellRoot
                            || a.mobileShell != shell) {
                        return;
                    }
                    final int savedScrollY = sv.getScrollY();
                    boolean curatedIsFirst = historyWrap.getVisibility() != View.VISIBLE;
                    if (!showHero) {
                        onCuratedHeroHeightUpdated.run();
                    } else {
                        MobileHeroRecommendConfig.Config curatedHeroCfg =
                                MobileHeroRecommendConfig.load(a);
                        List<Cms.Video> heroPool =
                                MobileCuratedDiscovery.buildConfiguredCuratedHeroItems(
                                        curatedHeroCfg.categories);
                        boolean hasLiveHero = false;
                        for (Cms.Video v : heroPool) {
                            if (v != null && v.poster != null && !v.poster.trim().isEmpty()) {
                                hasLiveHero = true;
                                break;
                            }
                        }
                        if (!heroPool.isEmpty()
                                && (heroHolder.getChildCount() == 0
                                        || (hasLiveHero && !heroBuiltWithLivePosters[0]))) {
                            ImageLoader.detachImageViews(heroHolder);
                            heroHolder.removeAllViews();
                            buildImmersiveHeroBillboard(
                                    shell,
                                    curatedSite,
                                    heroPool,
                                    heroHolder,
                                    heroAtmosphereView,
                                    historyWrap,
                                    curatedWrap,
                                    contentPx,
                                    heroHeightRef[0],
                                    onCuratedHeroHeightUpdated);
                            onCuratedHeroHeightUpdated.run();
                            if (hasLiveHero) heroBuiltWithLivePosters[0] = true;
                        } else if (heroHolder.getChildCount() == 0) {
                            onCuratedHeroHeightUpdated.run();
                        }
                    }

                    boolean hasMountedHero = heroVisibleFlag[0];
                    if (!enabledCurated.isEmpty()) {
                        MobileCuratedSection.renderInto(
                                a,
                                curatedWrap,
                                false,
                                hasMountedHero && curatedIsFirst,
                                enabledCurated,
                                shell.getContentStageWidthPx());
                    }
                    if (!hasMountedHero) {
                        MobileCuratedSection.applyFirstHeaderInk(curatedWrap, p, false, false);
                        if (!showHero && savedScrollY > 0) {
                            sv.post(
                                    () -> {
                                        if (sv.getScrollY() == 0) {
                                            sv.scrollTo(0, savedScrollY);
                                        }
                                    });
                        }
                    } else if (curatedIsFirst && heroHolder.getTag() instanceof Integer) {
                        boolean lightInk =
                                useLightInkForHeroAtmo((Integer) heroHolder.getTag(), p.isDark);
                        MobileCuratedSection.applyFirstHeaderInk(curatedWrap, p, true, lightInk);
                    }
                };

        final Runnable debouncedRender =
                () -> {
                    a.ui.removeCallbacks(renderAll);
                    a.ui.postDelayed(renderAll, 160L);
                };
        MobileCuratedDiscovery.hydrateFromDiskIfNeeded(a);
        renderAll.run();
        if (showHero || !enabledCurated.isEmpty()) {
            MobileCuratedDiscovery.fetchAllAsync(a, a.generation, debouncedRender);
        }
    }

    /**
     * Offline deterministic QA fixture Home renderer exercising the exact production Hero
     * billboard, posture engine, artwork/ClearLogo pipeline, and next-row poster shelf without
     * touching external networks.
     */
    private static void renderFixtureHome(
            final MobileRootShell shell,
            final FrameLayout container,
            final Cms.Site site,
            final List<Cms.Video> videos) {
        final MainActivity a = shell.a;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final View ownerShellRoot = shell.shellRoot;
        final MobilePostureLayout.Spec initSpec = computeHomePostureSpec(shell);
        final int[] heroHeightRef = {resolveHeroBillboardHeightPx(a, initSpec)};

        FrameLayout page = new FrameLayout(a);
        container.addView(page, new FrameLayout.LayoutParams(-1, -1));

        final ScrollView sv = new ScrollView(a);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);

        FrameLayout scrollContentHost = new FrameLayout(a);
        final HeroAtmosphereView heroAtmosphereView =
                new HeroAtmosphereView(a, heroHeightRef[0], a.dp(24), a.dp(156));
        scrollContentHost.addView(
                heroAtmosphereView,
                new FrameLayout.LayoutParams(-1, heroHeightRef[0] + a.dp(180), Gravity.TOP));

        final LinearLayout body = a.vertical();
        body.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        body.setPadding(0, 0, 0, a.navigationBarHeight() + a.dp(108));
        scrollContentHost.addView(body, new FrameLayout.LayoutParams(-1, -2));
        sv.addView(scrollContentHost, new ScrollView.LayoutParams(-1, -2));
        page.addView(sv, new FrameLayout.LayoutParams(-1, -1));

        final FrameLayout heroHolder = new FrameLayout(a);
        body.addView(heroHolder, new LinearLayout.LayoutParams(-1, -2));

        final LinearLayout shelfHeader = a.row();
        shelfHeader.setGravity(Gravity.CENTER_VERTICAL);
        shelfHeader.setPadding(a.dp(16), a.dp(16), a.dp(16), a.dp(8));
        TextView shelfTitle = a.text("推荐片单", 17f, p.textPrimary);
        shelfTitle.setTag("continue-watching-title");
        shelfTitle.setTypeface(null, Typeface.BOLD);
        shelfHeader.addView(shelfTitle);
        body.addView(shelfHeader, new LinearLayout.LayoutParams(-1, -2));

        final LinearLayout gridWrap = a.vertical();
        gridWrap.setPadding(a.dp(16), a.dp(2), a.dp(16), 0);
        body.addView(gridWrap, new LinearLayout.LayoutParams(-1, -2));

        final Runnable onHeightUpdated =
                () -> {
                    MobilePostureLayout.Spec liveSpec = computeHomePostureSpec(shell);
                    if (liveSpec != null) {
                        heroHeightRef[0] = resolveHeroBillboardHeightPx(a, liveSpec);
                    }
                    int curHeroH = Math.max(a.dp(200), heroHeightRef[0]);
                    heroAtmosphereView.setDissolveRange(curHeroH + a.dp(24), a.dp(156));
                    ViewGroup.LayoutParams atmoLp = heroAtmosphereView.getLayoutParams();
                    int desiredH = curHeroH + a.dp(180);
                    if (atmoLp != null && atmoLp.height != desiredH) {
                        atmoLp.height = desiredH;
                        heroAtmosphereView.setLayoutParams(atmoLp);
                    }
                };

        presentVideos(
                shell,
                site,
                videos,
                heroHolder,
                heroAtmosphereView,
                shelfHeader,
                null,
                gridWrap,
                true,
                heroHeightRef[0],
                onHeightUpdated);
        onHeightUpdated.run();
        final boolean classicStyle = shell.isClassicChromeStyle();
        final ClassicHomeTopBar classicTopBar =
                classicStyle ? mountClassicFloatingTopBar(shell, page, p, true) : null;
        final Boolean[] fixtureOverHeroState = {null};
        final Runnable syncFixturePolarity =
                classicTopBar == null
                        ? null
                        : () ->
                                classicTopBar.updateScrollState(
                                        shell,
                                        a,
                                        p,
                                        page,
                                        container,
                                        ownerShellRoot,
                                        sv.getScrollY(),
                                        true,
                                        Math.max(a.dp(200), heroHeightRef[0]),
                                        shell.getTopDockClearancePx() + a.dp(56),
                                        fixtureOverHeroState);
        if (syncFixturePolarity != null) {
            syncFixturePolarity.run();
        }
        shell.bindReturnToTop(page, sv, syncFixturePolarity);
    }

    private static LinearLayout buildAllSectionsHiddenCard(final MobileRootShell shell) {
        final MainActivity a = shell.a;
        final MobileTheme.Palette p = MobileTheme.of(a);
        LinearLayout card = a.vertical();
        card.setTag("home-all-sections-hidden");
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(MobileTheme.cardBg(a, 18));
        card.setPadding(a.dp(20), a.dp(26), a.dp(20), a.dp(24));
        LinearLayout.LayoutParams outerLp = new LinearLayout.LayoutParams(-1, -2);
        outerLp.setMargins(a.dp(16), a.dp(24), a.dp(16), a.dp(16));
        card.setLayoutParams(outerLp);

        TextView title = a.text("所有首页专题均已隐藏", 16.5f, p.textPrimary);
        title.setTypeface(null, Typeface.BOLD);
        card.addView(title);
        a.gap(card, 8);

        TextView desc = a.text("你可以随时在此重新开启首页专题，或前往底部「设置 → 外观与导航」恢复默认显示。", 12.5f, p.textSecondary);
        desc.setGravity(Gravity.CENTER);
        desc.setLineSpacing(a.dp(2), 1f);
        card.addView(desc);
        a.gap(card, 16);

        LinearLayout btnRow = a.row();
        TextView manageBtn = a.text("管理首页专题", 13f, p.accentOnFill);
        manageBtn.setTypeface(null, Typeface.BOLD);
        manageBtn.setGravity(Gravity.CENTER);
        manageBtn.setPadding(a.dp(16), a.dp(10), a.dp(16), a.dp(10));
        manageBtn.setBackground(MobileTheme.accentPillBg(a, 999));
        MobileMotion.bindPress(manageBtn, 0.95f);
        manageBtn.setOnClickListener(
                v ->
                        MobileHomeSections.showSettingsSheet(
                                a, () -> shell.switchTab(MobileRootShell.TAB_HOME)));
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, -2, 1f);
        b1.rightMargin = a.dp(8);
        btnRow.addView(manageBtn, b1);

        TextView settingsBtn = a.text("前往设置", 13f, p.textPrimary);
        settingsBtn.setTypeface(null, Typeface.BOLD);
        settingsBtn.setGravity(Gravity.CENTER);
        settingsBtn.setPadding(a.dp(16), a.dp(10), a.dp(16), a.dp(10));
        settingsBtn.setBackground(MobileTheme.pillBg(a, false, 999));
        MobileMotion.bindPress(settingsBtn, 0.95f);
        settingsBtn.setOnClickListener(v -> shell.switchTab(MobileRootShell.TAB_SETTINGS));
        btnRow.addView(settingsBtn, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(btnRow, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    private interface PanStringAction {
        void accept(String value);
    }

    private interface PanTitleListAction {
        void accept(List<String> values);
    }

    /**
     * Pure-JVM bounded header width computation ensuring source pill text truncates inside the row
     * without pushing off-screen on narrow phones.
     */
    static int computeMaxSourceLabelWidthPx(
            int rowWidthPx, int brandWidthPx, int depotWidthPx, int chromePx, int capPx) {
        int avail =
                rowWidthPx
                        - Math.max(0, brandWidthPx)
                        - Math.max(0, depotWidthPx)
                        - Math.max(0, chromePx);
        return Math.max(Math.min(capPx, 72), Math.min(capPx, avail));
    }
}
