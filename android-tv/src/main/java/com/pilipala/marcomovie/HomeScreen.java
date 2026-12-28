package com.pilipala.marcomovie;

import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.*;

/** Recent history above one category-based, vertically browsed library. */
final class HomeScreen {
    static final int MAX_RETAINED_CARDS = 360;
    static final int LOW_RAM_TV_RETAINED_CARDS = 240;
    static final int MIN_IMPLICIT_PAGE_PROBE_ITEMS = 8;
    static final long HERO_CROSSFADE_DURATION_MS = 360L;
    static final long HERO_FOCUS_DEBOUNCE_MS = 180L;
    static final long LIBRARY_HOME_BUDGET_MS = 14_000L;
    static final long LIBRARY_HOME_VIDEOS_PROBE_MS = 4_000L;
    static final long LIBRARY_CATEGORY_BUDGET_MS = 14_000L;
    static final long CATEGORY_DISK_CACHE_MAX_AGE_MS = 24L * 3600L * 1000L;
    static final long CATEGORY_PREFETCH_FRESH_MS = 15L * 60L * 1000L;
    static final int CATEGORY_PREFETCH_BUDGET_PER_SITE = 4;
    static final long LIBRARY_SILENT_REFRESH_BUDGET_MS = 10_000L;
    private static final java.util.concurrent.ScheduledExecutorService LIBRARY_WATCHDOG =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        Thread t = new Thread(r, "tv-library-watchdog");
                        t.setDaemon(true);
                        return t;
                    });
    static final long NAVIGATION_QUIET_MS = 300L;
    static final long RAPID_NAV_KEY_INTERVAL_MS = 125L;
    static final int RAPID_NAV_KEY_STREAK_THRESHOLD = 2;
    private long navigationUntil;
    private long lastNavKeyDownMs;
    private int rapidNavKeyStreak;
    private volatile boolean navigationBusy;
    private volatile boolean rapidNavBurstActive;
    private boolean viewportPostersDeferred;
    private Runnable deferredFocusWork;
    private final List<Runnable> postNavigationUiTasks = new ArrayList<>();
    private boolean pendingGridPausedForNav;
    private boolean forceGridRowAppend;
    private boolean pendingAutoLoadMoreOnSettle;
    private Runnable pendingLoadedPageTask;
    private boolean nextLoadExplicitWindowAdvance;
    private int autoLoadMoreThresholdPx;
    private int perfKeySeq;
    private int lastPerfKeySeq;
    private long lastPerfKeyEntryNs;
    private volatile int pendingPresentSeq;
    private volatile String pendingPresentPrefix = "key";
    private volatile long pendingPresentEntryNs;
    private Object frameMetricsHook;
    private Runnable pendingSilentRefresh;
    static final float[] BOTTOM_FEATHER_POSITIONS = HeroBackdropStageView.BOTTOM_FEATHER_POSITIONS;
    static final float[] BOTTOM_FEATHER_ALPHAS = HeroBackdropStageView.BOTTOM_FEATHER_ALPHAS;
    final MainActivity a;
    Cms.Site site;
    final int COLUMNS;
    final float navScale;
    long sourceSwitchSerial;
    HomeSourceSwitchAnchor pendingSwitchAnchor;
    final Map<View, String> tabIds = new HashMap<>();
    final List<View> historyCards = new ArrayList<>(), tabs = new ArrayList<>();
    final List<List<View>> rows = new ArrayList<>();
    LinearLayout historyHost, content;
    LinearLayout curatedHost;
    View curatedHeroBtn;
    int curatedHeroHeightPx;
    HeroBackdropStageView heroBackdropStage;
    HeroAmbientPlaceholderView heroAmbientPlaceholder;
    HeroCoverImageView heroArt;
    HeroFeatherScrimView heroFeatherScrim;
    int heroBackdropStageHeightPx;
    private TextView heroEyebrowView;
    private TvArtisticTitleView heroArtisticTitle;
    private LinearLayout heroMetaRow;
    private TextView heroMetaTv;
    private TextView heroScorePill;
    private TextView heroDescTv;
    private HeroDotsView heroDotsRow;
    private TextView heroSwipeHint;
    private Runnable heroSyncLeftEdge;
    private boolean heroTextAnimating;
    private int heroTextAnimSeq;
    private List<Cms.Video> activeHeroList;
    private boolean activeHeroFromSubscription;
    private String lastSubscriptionHeroSig = "";
    private String activeHeroDisplayKey = "";
    private boolean heroPreviewActive;
    private Cms.Video pendingOffscreenHeroTextItem;
    private String pendingOffscreenHeroTextLabel = "";
    private String pendingOffscreenHeroLogoUrl = "";
    private Runnable pendingHeroLogoApply;
    private Runnable pendingHeroPreview, deferredHeroDisplay;
    private View heroPreviewAnchorView;
    private final int[] heroPreviewToken = new int[1];
    private int lastHeroAmbientC0;
    private int lastHeroAmbientC1;
    private final WeakHashMap<android.graphics.Bitmap, int[]> heroBottomEdgeColors =
            new WeakHashMap<>();
    final int[] heroImageToken = new int[1];
    private Runnable pendingHeroLoad;
    private Runnable pendingHeroLoadAfterText;
    private Runnable pendingHeroPrewarm;
    private Runnable pendingColdMovieShelf;
    private View crossShelfTarget;
    private int shelfKeySequence;
    static final long POSTER_BACKFILL_FRAME_BUDGET_NS = 2_000_000L;

    private static final class RegisteredShelf {
        final CuratedShelfViewport viewport;
        final LinearLayout strip;
        final int[] range;
        final int overscanPx;
        final boolean firstShelf;
        boolean layoutDirty = true;

        RegisteredShelf(
                CuratedShelfViewport viewport,
                LinearLayout strip,
                int[] range,
                int overscanPx,
                boolean firstShelf) {
            this.viewport = viewport;
            this.strip = strip;
            this.range = range;
            this.overscanPx = overscanPx;
            this.firstShelf = firstShelf;
        }
    }

    private final List<RegisteredShelf> registeredShelves = new ArrayList<>();
    private final java.util.ArrayDeque<ImageView> backfillQueue = new java.util.ArrayDeque<>();
    private final java.util.Set<ImageView> backfillQueuedSet =
            java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<ImageView, Boolean>());
    private int backfillSerial;
    private Runnable pendingBackfill;
    private Runnable postBackfillDeferredWork;
    int tvContentLeftPadPx, tvContentRightPadPx, tvHeroHiddenTopPadDp;
    boolean fullBleedTvHero;
    static final String CURATED_HISTORY_SHELF_TITLE = "未完待续";
    final List<View> curatedHistoryCards = new ArrayList<>(),
            curatedDramaCards = new ArrayList<>(),
            curatedMovieCards = new ArrayList<>(),
            curatedAnimeCards = new ArrayList<>(),
            curatedVarietyCards = new ArrayList<>();
    LinearLayout curatedFirstShelfHost, sourceLibraryHost, panSearchWorkbench;
    private HomeModules homeModules;
    private int homeModuleRevision;
    String lastCuratedHistorySig = "";
    TvCuratedHome.Catalog curatedCatalog;
    int curatedHeroIndex;
    android.widget.HorizontalScrollView categoryScroll;
    CategoryFlow filters;
    InlineFilters inlineFilters;
    HomeAmbient ambient;
    TextView status, source, filterToggle, more, earlier, allHistory;
    TextView libraryAction;
    int ticket, request, posterWidth, gridEpoch;
    Runnable pendingGrid;
    Runnable pendingTabSwitch;
    private Runnable pendingAutoOpenLibrary;
    private Runnable pendingCategoryPrefetch;
    private volatile CategoryPrefetchFlight activeCategoryPrefetch;
    private final Set<String> categoryPrefetchFailed = new HashSet<>();
    private final Set<String> categoryPrefetchedIds = new HashSet<>();
    private final java.util.ArrayDeque<String> pendingSwrRevalidateCategories =
            new java.util.ArrayDeque<>();
    private int categoryCacheEpoch;
    private int categoryPrefetchImageScope = ImageLoader.newScope();
    private java.util.concurrent.ScheduledFuture<?> activeLoadWatchdog;

    static final class DiskCategoryEntry {
        final Cms.Listing listing;
        final long savedAtMs;

        DiskCategoryEntry(Cms.Listing listing, long savedAtMs) {
            this.listing = listing;
            this.savedAtMs = savedAtMs;
        }
    }

    private static final class CategoryPrefetchFlight {
        final String siteKey;
        final String categoryId;
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        volatile java.util.concurrent.Future<?> future;
        volatile java.util.concurrent.ScheduledFuture<?> watchdog;
        volatile java.util.concurrent.ScheduledFuture<?> wedgeCheck;
        volatile Thread workerThread;
        volatile boolean started;
        volatile Cms.Listing listing;
        volatile boolean cancelled;
        volatile boolean failed;

        CategoryPrefetchFlight(String siteKey, String categoryId) {
            this.siteKey = siteKey;
            this.categoryId = categoryId;
        }
    }

    private void replaceLoadWatchdog(java.util.concurrent.ScheduledFuture<?> next) {
        java.util.concurrent.ScheduledFuture<?> prev = activeLoadWatchdog;
        activeLoadWatchdog = next;
        if (prev != null && prev != next) {
            prev.cancel(false);
        }
    }

    /** Tag of the card that should take focus once drawn after "加载更多". */
    String pendingFocus;

    boolean busy, buildingTabs, applyingFilters;
    Snapshot snapshot;
    State state;
    FrameLayout retainedRoot;
    LinearLayout retainedBody;
    android.widget.ScrollView retainedScroll;
    HomeDock retainedDock;
    int retainedWidth, retainedHeight, retainedEngineEpoch;
    float retainedFontScale;
    Map<String, Object> retainedAppearance;

    static final class Snapshot {
        long time = System.currentTimeMillis();
        final List<Cms.Video> videos;
        final List<Cms.Category> categories;
        final String skip;
        final int pages;
        String filterSchema = "{}";
        boolean recommendationsPending;

        Snapshot(List<Cms.Video> videos, List<Cms.Category> categories, String skip, int pages) {
            this.videos = videos;
            this.categories = categories;
            this.skip = skip;
            this.pages = pages;
        }
    }

    /** Navigation-entry state survives detail/back without changing the active category. */
    static final class State {
        String site, category = "";
        int engineEpoch;
        List<Cms.Video> videos = new ArrayList<>();
        int page = 1, pages = 1, windowStart = 0;
        boolean ready, initialized, filtersExpanded, library, categoryFailed;
        String activeFilterNote = "";
        boolean activeFilterLocalFallback;
        int homeScroll, libraryScroll;
        String homeFocus, libraryFocus;
        Snapshot snapshot;
        final Map<String, String> selectedFilters = new LinkedHashMap<>();
        final Map<String, Cms.Listing> categoryCache = new HashMap<>();
        final Map<String, Long> categoryCacheTimes = new HashMap<>();

        State(String key) {
            site = key;
        }
    }

    HomeScreen(MainActivity activity, Cms.Site selected) {
        a = activity;
        site = selected;
        navScale = Prefs.clampNavScale(a.prefs.getInt(Prefs.NAV_SCALE_PERCENT, 100)) / 100f;
        COLUMNS =
                TvLayoutPolicy.responsiveHomeColumns(
                        a.windowWidth() / a.getResources().getDisplayMetrics().density,
                        a.prefs.getInt(Prefs.HOME_COLUMNS, 5),
                        a.formFactor,
                        a.isPortrait());
    }

    /**
     * Pure-JVM visible child index window for monotonically ordered horizontal strips. Uses binary
     * search to locate the first intersecting child and returns {@code {first, last}} (or {@code
     * {-1, -1}} when empty / completely off-screen).
     */
    static int[] computeVisibleIndexRange(int[] lefts, int[] rights, int visLeft, int visRight) {
        if (lefts == null || rights == null || lefts.length == 0 || lefts.length != rights.length) {
            return new int[] {-1, -1};
        }
        int n = lefts.length;
        int lo = 0, hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (rights[mid] < visLeft) lo = mid + 1;
            else hi = mid;
        }
        int first = -1, last = -1;
        for (int i = lo; i < n; i++) {
            if (lefts[i] > visRight) break;
            if (rights[i] >= visLeft) {
                if (first < 0) first = i;
                last = i;
            }
        }
        return new int[] {first, last};
    }

    /**
     * Pure-JVM incremental delta between previous and new visible index ranges. Returns only
     * indices in {@code [newFirst, newLast]} that were not inside {@code [oldFirst, oldLast]}.
     */
    static int[] newlyVisibleIndices(int oldFirst, int oldLast, int newFirst, int newLast) {
        if (newFirst < 0 || newLast < newFirst) return new int[0];
        if (oldFirst < 0 || oldLast < oldFirst || newLast < oldFirst || newFirst > oldLast) {
            int count = newLast - newFirst + 1;
            int[] out = new int[count];
            for (int i = 0; i < count; i++) out[i] = newFirst + i;
            return out;
        }
        int leftCount = Math.max(0, oldFirst - newFirst);
        int rightCount = Math.max(0, newLast - oldLast);
        int total = leftCount + rightCount;
        if (total == 0) return new int[0];
        int[] out = new int[total];
        int pos = 0;
        for (int i = newFirst; i < oldFirst; i++) out[pos++] = i;
        for (int i = oldLast + 1; i <= newLast; i++) out[pos++] = i;
        return out;
    }

    /**
     * Pure-JVM coordinator tracking whether visible poster backfill must re-scan after navigation
     * settles or after returning from an occluded page, even if the visible range did not move.
     */
    static final class PosterBackfillState {
        boolean viewportDeferred;

        void markViewportChanged() {
            viewportDeferred = true;
        }

        void onBackfillCancelled(boolean preserveRescanIfUnfinished, boolean hadUnfinishedWork) {
            if (preserveRescanIfUnfinished && hadUnfinishedWork) {
                viewportDeferred = true;
            }
        }

        boolean consumeForSettle() {
            boolean shouldScan = viewportDeferred;
            viewportDeferred = false;
            return shouldScan;
        }

        boolean consumeForResume() {
            boolean shouldScan = viewportDeferred;
            viewportDeferred = false;
            return shouldScan;
        }

        void reset() {
            viewportDeferred = false;
        }
    }

    private final PosterBackfillState backfillState = new PosterBackfillState();

    private void cancelPosterBackfill() {
        cancelPosterBackfill(false);
    }

    private void cancelPosterBackfill(boolean preserveRescanIfUnfinished) {
        boolean hadUnfinishedWork = !backfillQueue.isEmpty() || pendingBackfill != null;
        backfillSerial++;
        if (pendingBackfill != null && a != null && a.ui != null) {
            a.ui.removeCallbacks(pendingBackfill);
        }
        pendingBackfill = null;
        backfillQueue.clear();
        backfillQueuedSet.clear();
        postBackfillDeferredWork = null;
        backfillState.onBackfillCancelled(preserveRescanIfUnfinished, hadUnfinishedWork);
        viewportPostersDeferred = backfillState.viewportDeferred;
    }

    private boolean isShelfVerticallyVisible(View container, int scrollY, int viewportH) {
        if (container == null || container.getVisibility() != View.VISIBLE) return false;
        if (a.scroll == null || viewportH <= 0) return true;
        int top = 0;
        View cur = container;
        while (cur != null && cur != a.scroll) {
            top += cur.getTop();
            android.view.ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        if (cur != a.scroll) {
            android.graphics.Rect r = new android.graphics.Rect();
            return container.getGlobalVisibleRect(r);
        }
        int bottom = top + container.getHeight();
        int overscan = a.dp(48);
        return bottom >= scrollY - overscan && top <= scrollY + viewportH + overscan;
    }

    private int[] computeStripVisibleRange(LinearLayout strip, int visLeft, int visRight) {
        int n = strip.getChildCount();
        if (n <= 0) return new int[] {-1, -1};
        int lo = 0, hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            View c = strip.getChildAt(mid);
            if (c.getRight() < visLeft) lo = mid + 1;
            else hi = mid;
        }
        int first = -1, last = -1;
        for (int i = lo; i < n; i++) {
            View c = strip.getChildAt(i);
            if (c.getVisibility() == View.GONE) continue;
            if (c.getLeft() > visRight) break;
            if (c.getRight() >= visLeft) {
                if (first < 0) first = i;
                last = i;
            }
        }
        return new int[] {first, last};
    }

    private boolean posterNeedsLoad(ImageView image) {
        if (image == null || image.getVisibility() != View.VISIBLE) return false;
        if (image instanceof AmbientPoster && ((AmbientPoster) image).curatedItem != null) {
            return ((AmbientPoster) image).needsCuratedArt();
        }
        return image.getDrawable() == null && image.getTag() instanceof String;
    }

    private boolean posterNeedsFocusedLoad(ImageView image) {
        if (image == null || image.getVisibility() != View.VISIBLE) return false;
        if (image instanceof AmbientPoster && ((AmbientPoster) image).curatedItem != null) {
            return ((AmbientPoster) image).needsFocusedCuratedArt();
        }
        return image.getDrawable() == null && image.getTag() instanceof String;
    }

    private void triggerPosterLoad(ImageView image) {
        if (image == null) return;
        if (image instanceof AmbientPoster && ((AmbientPoster) image).curatedItem != null) {
            ((AmbientPoster) image).requestCuratedArt();
            return;
        }
        if (image.getDrawable() == null && image.getTag() instanceof String) {
            a.poster((String) image.getTag(), image);
        }
    }

    private void triggerFocusedPosterOnFocus(final View card, final ImageView art) {
        if (card == null || art == null || !posterNeedsLoad(art)) return;
        if (a.isTvDevice()
                && navigationBusy
                && !(art instanceof AmbientPoster && ((AmbientPoster) art).curatedItem != null)
                && art.getTag() instanceof String) {
            String addr = (String) art.getTag();
            int w = art.getWidth();
            int h = art.getHeight();
            if (w <= 0 || h <= 0) {
                android.view.ViewGroup.LayoutParams lp = art.getLayoutParams();
                if (lp != null) {
                    if (w <= 0 && lp.width > 0) w = lp.width;
                    if (h <= 0 && lp.height > 0) h = lp.height;
                }
            }
            android.graphics.Bitmap memHit = ImageLoader.peekMemoryCachedPoster(a, addr, w, h);
            if (memHit != null && !memHit.isRecycled()) {
                art.setImageBitmap(memHit);
                TvV17PosterCard.onPosterBitmapBound(art, memHit);
                return;
            }
            backfillState.markViewportChanged();
            viewportPostersDeferred = true;
            a.ui.post(
                    () -> {
                        if (active() && card.hasFocus() && posterNeedsLoad(art)) {
                            triggerPosterLoad(art);
                        }
                    });
            return;
        }
        triggerPosterLoad(art);
    }

    private void triggerFocusedCuratedPosterOnFocus(final View card, final AmbientPoster art) {
        if (card == null || art == null || !art.needsFocusedCuratedArt()) return;
        if (a.isTvDevice() && navigationBusy && art.curatedItem != null) {
            String src = art.curatedItem.poster == null ? "" : art.curatedItem.poster.trim();
            if (!src.isEmpty()) {
                int w = art.getWidth();
                int h = art.getHeight();
                if (w <= 0 || h <= 0) {
                    android.view.ViewGroup.LayoutParams lp = art.getLayoutParams();
                    if (lp != null) {
                        if (w <= 0 && lp.width > 0) w = lp.width;
                        if (h <= 0 && lp.height > 0) h = lp.height;
                    }
                }
                android.graphics.Bitmap memHit = ImageLoader.peekMemoryCachedPoster(a, src, w, h);
                if (memHit != null && !memHit.isRecycled()) {
                    art.setImageBitmap(memHit);
                    TvV17PosterCard.onPosterBitmapBound(art, memHit);
                    return;
                }
            }
            if (art.needsCuratedArt()) {
                backfillState.markViewportChanged();
                viewportPostersDeferred = true;
            }
            return;
        }
        art.requestFocusedCuratedArt();
    }

    private void enqueueMissingPoster(ImageView image) {
        if (image == null || !posterNeedsLoad(image)) return;
        if (backfillQueuedSet.add(image)) {
            backfillQueue.addLast(image);
        }
    }

    private void enqueueShelfIndices(LinearLayout strip, int[] indices) {
        if (strip == null || indices == null || indices.length == 0) return;
        int childCount = strip.getChildCount();
        for (int idx : indices) {
            if (idx < 0 || idx >= childCount) continue;
            ImageView poster = TvV17PosterCard.findPosterView(strip.getChildAt(idx));
            enqueueMissingPoster(poster);
        }
    }

    private void enqueueShelfRange(LinearLayout strip, int first, int last) {
        if (strip == null || first < 0 || last < first) return;
        int limit = Math.min(last, strip.getChildCount() - 1);
        for (int i = first; i <= limit; i++) {
            ImageView poster = TvV17PosterCard.findPosterView(strip.getChildAt(i));
            enqueueMissingPoster(poster);
        }
    }

    private void pumpBackfillQueue(final int serial, final boolean runDeferredWhenEmpty) {
        if (serial != backfillSerial
                || navigationBusy
                || !active()
                || a.current == null
                || a.current.retainedHome != HomeScreen.this) {
            return;
        }
        final long startNs = System.nanoTime();
        final int maxDispatches = maxBackfillDispatchesPerFrame(android.os.Build.VERSION.SDK_INT);
        int dispatched = 0;
        while (!backfillQueue.isEmpty()) {
            ImageView next = backfillQueue.pollFirst();
            backfillQueuedSet.remove(next);
            if (next == null || !next.isAttachedToWindow()) continue;
            if (posterNeedsLoad(next)) {
                triggerPosterLoad(next);
                dispatched++;
            }
            if (dispatched >= maxDispatches
                    || (dispatched > 0
                            && (System.nanoTime() - startNs) >= POSTER_BACKFILL_FRAME_BUDGET_NS)) {
                break;
            }
        }
        if (dispatched > 0 && MainActivity.isHomePerfLogEnabled()) {
            long nowNs = System.nanoTime();
            long relMs = a.perfHomeElapsedMs(nowNs);
            android.util.Log.d(
                    "MarcoHomePerf",
                    "backfill_pump t_ms="
                            + relMs
                            + " dispatched="
                            + dispatched
                            + " remaining="
                            + backfillQueue.size()
                            + " cost_us="
                            + ((nowNs - startNs) / 1000L));
        }
        if (!backfillQueue.isEmpty()) {
            Runnable continuation =
                    () -> {
                        pendingBackfill = null;
                        pumpBackfillQueue(serial, runDeferredWhenEmpty);
                    };
            pendingBackfill = continuation;
            long contDelayMs = backfillContinuationDelayMs(android.os.Build.VERSION.SDK_INT);
            if (contDelayMs > 0L) {
                a.ui.postDelayed(continuation, contDelayMs);
            } else if (retainedRoot != null && retainedRoot.isAttachedToWindow()) {
                retainedRoot.postOnAnimation(continuation);
            } else {
                a.ui.post(continuation);
            }
            return;
        }
        if (runDeferredWhenEmpty && postBackfillDeferredWork != null) {
            Runnable tail = postBackfillDeferredWork;
            postBackfillDeferredWork = null;
            tail.run();
        }
    }

    private void collectVisibleRegisteredShelfPosters() {
        int scrollY = a.scroll == null ? 0 : a.scroll.getScrollY();
        int viewportH = a.scroll == null ? 0 : a.scroll.getHeight();
        for (int s = 0; s < registeredShelves.size(); s++) {
            RegisteredShelf shelf = registeredShelves.get(s);
            if (shelf == null || shelf.strip == null || !shelf.strip.isAttachedToWindow()) continue;
            View container = shelf.viewport != null ? shelf.viewport : shelf.strip;
            if (!isShelfVerticallyVisible(container, scrollY, viewportH)) continue;
            if (shelf.viewport != null) {
                int vw = shelf.viewport.getWidth();
                if (vw > 0 && (shelf.layoutDirty || shelf.range[0] == Integer.MIN_VALUE)) {
                    int sx = shelf.viewport.getScrollX();
                    int[] computed =
                            computeStripVisibleRange(
                                    shelf.strip, sx - shelf.overscanPx, sx + vw + shelf.overscanPx);
                    shelf.range[0] = computed[0];
                    shelf.range[1] = computed[1];
                    shelf.layoutDirty = false;
                }
                if (shelf.range[0] >= 0 && shelf.range[1] >= shelf.range[0]) {
                    enqueueShelfRange(shelf.strip, shelf.range[0], shelf.range[1]);
                } else {
                    enqueueShelfRange(shelf.strip, 0, shelf.strip.getChildCount() - 1);
                }
            } else {
                enqueueShelfRange(shelf.strip, 0, shelf.strip.getChildCount() - 1);
            }
        }
    }

    private void collectVisibleLibraryGridPosters() {
        if (content == null
                || !content.isAttachedToWindow()
                || content.getVisibility() != View.VISIBLE) {
            return;
        }
        int scrollY = a.scroll == null ? 0 : a.scroll.getScrollY();
        int viewportH = a.scroll == null ? 0 : a.scroll.getHeight();
        if (!isShelfVerticallyVisible(content, scrollY, viewportH)) return;
        int childCount = content.getChildCount();
        int firstVisibleRow = -1;
        int lastVisibleRow = -1;
        for (int i = 0; i < childCount; i++) {
            View row = content.getChildAt(i);
            if (!isShelfVerticallyVisible(row, scrollY, viewportH)) continue;
            if (firstVisibleRow < 0) firstVisibleRow = i;
            lastVisibleRow = i;
            if (row instanceof android.view.ViewGroup) {
                android.view.ViewGroup rg = (android.view.ViewGroup) row;
                for (int j = 0, m = rg.getChildCount(); j < m; j++) {
                    ImageView poster = TvV17PosterCard.findPosterView(rg.getChildAt(j));
                    enqueueMissingPoster(poster);
                }
            }
        }
        if (a.isTvDevice() && childCount > 16 && firstVisibleRow >= 0) {
            int keepStart = Math.max(0, firstVisibleRow - 6);
            int keepEnd = Math.min(childCount - 1, lastVisibleRow + 6);
            View focused = a.getCurrentFocus();
            boolean unboundAny = false;
            for (int i = 0; i < childCount; i++) {
                if (i >= keepStart && i <= keepEnd) continue;
                View row = content.getChildAt(i);
                if (row instanceof android.view.ViewGroup) {
                    android.view.ViewGroup rg = (android.view.ViewGroup) row;
                    for (int j = 0, m = rg.getChildCount(); j < m; j++) {
                        View cell = rg.getChildAt(j);
                        if (cell == null || cell == focused || cell.hasFocus()) continue;
                        ImageView poster = TvV17PosterCard.findPosterView(cell);
                        if (poster != null
                                && poster.getDrawable() != null
                                && poster.getTag() instanceof String) {
                            poster.setImageDrawable(null);
                            TvV17PosterCard.onPosterBitmapCleared(poster);
                            unboundAny = true;
                        }
                    }
                }
            }
            if (unboundAny) {
                backfillState.markViewportChanged();
                viewportPostersDeferred = true;
            }
        }
    }

    private int startSettledBackfillAndDeferredWork(final boolean scan, final Runnable work) {
        int queuedCount = 0;
        if (scan) {
            cancelPosterBackfill();
            final int serial = backfillSerial;
            collectVisibleRegisteredShelfPosters();
            collectVisibleLibraryGridPosters();
            queuedCount = backfillQueue.size();
            if (queuedCount > 0) {
                postBackfillDeferredWork = work;
                pumpBackfillQueue(serial, true);
            } else if (work != null) {
                work.run();
            }
        } else if (work != null) {
            work.run();
        }
        return queuedCount;
    }

    // A single trailing callback for a burst, not a posted task or a tree walk for every frame.
    private final Runnable settleNavigation =
            new Runnable() {
                @Override
                public void run() {
                    if (!navigationBusy) return;
                    long remaining = navigationUntil - android.os.SystemClock.uptimeMillis();
                    if (remaining > 0 && active()) {
                        a.ui.postDelayed(this, remaining);
                        return;
                    }
                    navigationBusy = false;
                    rapidNavBurstActive = false;
                    rapidNavKeyStreak = 0;
                    final Runnable work = deferredFocusWork;
                    deferredFocusWork = null;
                    final boolean scan =
                            backfillState.consumeForSettle() || viewportPostersDeferred;
                    viewportPostersDeferred = false;
                    if (!active() || a.current == null || a.current.retainedHome != HomeScreen.this)
                        return;

                    final boolean tracePerf = MainActivity.isHomePerfLogEnabled();
                    final long t0 = tracePerf ? System.nanoTime() : 0L;

                    if (heroArt != null) {
                        heroArt.setNavigationBusy(false);
                    }
                    int sy = a.scroll == null ? 0 : a.scroll.getScrollY();
                    syncBackdropScrollState(sy);
                    final boolean heroUpdatePending = pendingHeroLoad != null;
                    final View focused = a.getCurrentFocus();
                    final ImageView focusedPoster =
                            (focused != null && focused.isAttachedToWindow())
                                    ? TvV17PosterCard.findPosterView(focused)
                                    : null;
                    final boolean allowCardAmbient =
                            shouldAllowCardAmbientFollow(
                                    fullBleedTvHero, sy, heroBackdropStageHeightPx);
                    if (ambient != null) {
                        ambient.setNavigationPaused(false);
                        if (shouldSyncFocusedPosterAmbientOnSettle(
                                fullBleedTvHero,
                                sy,
                                heroBackdropStageHeightPx,
                                focusedPoster instanceof AmbientPoster)) {
                            if (ambient.wanted == focusedPoster) {
                                ambient.posterReady(focusedPoster);
                            } else {
                                ambient.follow(focusedPoster);
                            }
                        } else if (!allowCardAmbient && fullBleedTvHero && heroUpdatePending) {
                            ambient.wanted = null;
                        }
                        ambient.setScrollReveal(
                                HomeAmbient.computeScrollReveal(sy, curatedHeroHeightPx));
                        if (!heroUpdatePending
                                && fullBleedTvHero
                                && lastHeroAmbientC0 != 0
                                && !allowCardAmbient) {
                            ambient.followHeroColors(lastHeroAmbientC0, lastHeroAmbientC1);
                        }
                    }

                    final long t1 = tracePerf ? System.nanoTime() : 0L;

                    // Priority 1: ensure currently focused poster card starts immediately before
                    // any visible-shelf batching or neighbor prewarm.
                    if (focusedPoster != null && posterNeedsFocusedLoad(focusedPoster)) {
                        if (focusedPoster instanceof AmbientPoster
                                && ((AmbientPoster) focusedPoster).curatedItem != null) {
                            ((AmbientPoster) focusedPoster).requestFocusedCuratedArt();
                        } else {
                            triggerPosterLoad(focusedPoster);
                        }
                    }

                    final long t2 = tracePerf ? System.nanoTime() : 0L;

                    int queuedCount = 0;
                    long backfillDeferMs =
                            settleBackfillDeferMs(
                                    android.os.Build.VERSION.SDK_INT, heroUpdatePending);
                    if (backfillDeferMs > 0L && (scan || work != null)) {
                        cancelPosterBackfill();
                        final int deferredSerial = backfillSerial;
                        Runnable deferredBackfill =
                                () -> {
                                    pendingBackfill = null;
                                    if (deferredSerial != backfillSerial
                                            || navigationBusy
                                            || !active()
                                            || a.current == null
                                            || a.current.retainedHome != HomeScreen.this) {
                                        return;
                                    }
                                    startSettledBackfillAndDeferredWork(scan, work);
                                };
                        pendingBackfill = deferredBackfill;
                        a.ui.postDelayed(deferredBackfill, backfillDeferMs);
                    } else {
                        queuedCount = startSettledBackfillAndDeferredWork(scan, work);
                    }

                    flushPostNavigationUiTasks();
                    flushPendingLoadedPageTask();
                    resumePausedGridIfNeeded();
                    if (pendingAutoLoadMoreOnSettle) {
                        pendingAutoLoadMoreOnSettle = false;
                        int distToBottom = -1;
                        if (a.scroll != null) {
                            View scrollChild = a.scroll.getChildAt(0);
                            if (scrollChild != null) {
                                distToBottom =
                                        scrollChild.getBottom() - (a.scroll.getHeight() + sy);
                            }
                        }
                        if (shouldTriggerAutoLoadMoreOnSettle(
                                focusedLibraryRowIndex(),
                                totalWindowRows(),
                                distToBottom,
                                autoLoadMoreThresholdPx)) {
                            maybePrefetchNextPage();
                        }
                    }

                    if (tracePerf) {
                        final long t3 = System.nanoTime();
                        long relMs = a.perfHomeElapsedMs(t3);
                        android.util.Log.i(
                                "MarcoHomePerf",
                                "settle t_ms="
                                        + relMs
                                        + " sync_bg_us="
                                        + ((t1 - t0) / 1000L)
                                        + " focus_us="
                                        + ((t2 - t1) / 1000L)
                                        + " backfill_us="
                                        + ((t3 - t2) / 1000L)
                                        + " scan="
                                        + scan
                                        + " queued="
                                        + queuedCount
                                        + " remaining="
                                        + backfillQueue.size());
                    }
                }
            };

    boolean isNavigating() {
        return navigationBusy;
    }

    static int nextRapidNavKeyStreak(int repeatCount, long deltaMs, int prevStreak) {
        if (repeatCount > 0) return RAPID_NAV_KEY_STREAK_THRESHOLD;
        if (deltaMs >= 0L && deltaMs <= RAPID_NAV_KEY_INTERVAL_MS) {
            return Math.min(RAPID_NAV_KEY_STREAK_THRESHOLD, Math.max(0, prevStreak) + 1);
        }
        return 0;
    }

    static boolean isRapidNavKeyBurst(int repeatCount, int streak) {
        return repeatCount > 0 || streak >= RAPID_NAV_KEY_STREAK_THRESHOLD;
    }

    boolean isRapidKeyNavigating() {
        return navigationBusy && rapidNavBurstActive;
    }

    private void recordNavKeyDown(int repeatCount) {
        long now = android.os.SystemClock.uptimeMillis();
        long delta = lastNavKeyDownMs > 0L ? (now - lastNavKeyDownMs) : Long.MAX_VALUE;
        lastNavKeyDownMs = now;
        rapidNavKeyStreak = nextRapidNavKeyStreak(repeatCount, delta, rapidNavKeyStreak);
        rapidNavBurstActive = isRapidNavKeyBurst(repeatCount, rapidNavKeyStreak);
        if (ambient != null && a.isTvDevice()) {
            int sy = a.scroll == null ? 0 : a.scroll.getScrollY();
            if (shouldPauseAmbientForNavigation(
                    true, rapidNavBurstActive, fullBleedTvHero, sy, heroBackdropStageHeightPx)) {
                ambient.setNavigationPaused(true);
            }
        }
    }

    static boolean shouldPauseAmbientForNavigation(
            boolean tvDevice,
            boolean rapidBurst,
            boolean fullBleedHero,
            int scrollY,
            int heroStageHeightPx) {
        if (!tvDevice) return false;
        if (rapidBurst) return true;
        return !shouldAllowCardAmbientFollow(fullBleedHero, scrollY, heroStageHeightPx);
    }

    boolean isBackdropAnimating() {
        return (heroArt != null && heroArt.isCrossfading())
                || (ambient != null && ambient.isMorphing());
    }

    static boolean isHomeNavigating(MainActivity a) {
        return a != null
                && a.current != null
                && a.current.home
                && a.current.retainedHome != null
                && a.current.retainedHome.isNavigating();
    }

    void enqueuePostNavigationUi(Runnable task) {
        if (task == null) return;
        if (!navigationBusy) {
            task.run();
            return;
        }
        if (postNavigationUiTasks.size() < 64) {
            postNavigationUiTasks.add(task);
        }
    }

    private void flushPostNavigationUiTasks() {
        if (postNavigationUiTasks.isEmpty()) return;
        List<Runnable> pendingTasks = new ArrayList<>(postNavigationUiTasks);
        postNavigationUiTasks.clear();
        for (int i = 0; i < pendingTasks.size(); i++) {
            pendingTasks.get(i).run();
        }
    }

    private void flushPendingLoadedPageTask() {
        Runnable task = pendingLoadedPageTask;
        if (task == null) return;
        pendingLoadedPageTask = null;
        task.run();
    }

    private void cancelPendingLoadedPageTask(boolean clearBusy) {
        if (pendingLoadedPageTask != null) {
            pendingLoadedPageTask = null;
            request++;
            if (clearBusy) busy = false;
        }
    }

    static boolean shouldSnapHorizontalShelfScroll(
            int sdkInt, boolean reducedMotion, boolean navigating) {
        return reducedMotion || (sdkInt <= 28 && navigating);
    }

    static final long HERO_TEXT_SLIDE_DURATION_MS = 120L;
    static final long HERO_TEXT_PREVIEW_DURATION_MS = 190L;

    static boolean shouldSkipHeroPreviewTextAnimators(
            int sdkInt, boolean reducedMotion, boolean isPreview) {
        return reducedMotion || (sdkInt <= 28 && isPreview);
    }

    /**
     * On Android 9 and below (OpenGL FrameBuilder / constrained Mali GPU), starting a full-screen
     * dual-1280x720 HeroCrossfadeDrawable + HomeAmbient morph while the 120ms 60fps text
     * ViewPropertyAnimators are still running forces 60fps full-screen dual-bitmap compositing,
     * saturating SurfaceFlinger QueueBuffer (20-24ms stalls on MiTV-ASTP0). Deferring the
     * synchronous RAM-cache backdrop commit until right after the 120ms text slide finishes keeps
     * all text animations, 360ms crossfade, ambient morph, and 2-slot wide cache intact while
     * preserving the 30fps TvBackdropFramePacer GPU budget.
     */
    static long heroBackdropAfterTextDelayMs(
            int sdkInt, boolean animatingText, boolean isPreview, boolean wideInRamCache) {
        if (sdkInt > 28 || !animatingText || isPreview || !wideInRamCache) return 0L;
        return HERO_TEXT_SLIDE_DURATION_MS + 16L;
    }

    static long heroCrossfadeFrameIntervalMs(int sdkInt) {
        return sdkInt <= 28 ? 32L : 0L;
    }

    static long settleBackfillDeferMs(int sdkInt, boolean heroLoadPending) {
        return (sdkInt <= 28 && heroLoadPending) ? 180L : 0L;
    }

    static long heroLogoStaggerDelayMs(int sdkInt) {
        return sdkInt <= 28 ? 36L : 0L;
    }

    static boolean isHeroTextBlockOffscreen(
            int scrollY, int textBlockBottomPx, int emptyBottomPadPx) {
        int effectiveBottom = textBlockBottomPx - Math.max(0, emptyBottomPadPx);
        return effectiveBottom > 0 && scrollY >= effectiveBottom;
    }

    /**
     * Pure-JVM gate for {@link HeroCoverImageView}'s crossfade animator updates. Separates true
     * linear time progress ({@code linearProgress}, driven by a {@code LinearInterpolator}) from
     * visual opacity ({@code visualAlpha}, shaped by {@link
     * MotionTokens#createDecelerateInterpolator()}) so decelerate reaching {@code >= 0.999f} around
     * 333ms of 360ms never triggers an early forced terminal redraw or prematurely clears the
     * outgoing bitmap.
     */
    static boolean shouldAdvanceHeroCrossfadeFrame(
            HomeAmbient.TvBackdropFramePacer pacer,
            long nowMs,
            float visualAlpha,
            float linearProgress,
            boolean crossfadeFinished) {
        if (crossfadeFinished) return false;
        boolean atEnd = linearProgress >= 0.999f;
        if (!atEnd && visualAlpha <= 0f) return false;
        if (pacer == null) return true;
        return pacer.tryAcquire(nowMs, atEnd);
    }

    static int maxBackfillDispatchesPerFrame(int sdkInt) {
        return sdkInt <= 28 ? 2 : Integer.MAX_VALUE;
    }

    static long backfillContinuationDelayMs(int sdkInt) {
        return sdkInt <= 28 ? 32L : 0L;
    }

    static boolean shouldReleaseHeroBackdropLayer(int sdkInt, boolean navigating, boolean visible) {
        if (visible) return false;
        return sdkInt > 28 || !navigating;
    }

    /**
     * Horizontal shelves use {@code clipChildren=false} so focused posters can scale cleanly above
     * their slot. On Android 9's legacy OpenGL {@code FrameBuilder} pipeline, submitting off-screen
     * cards in {@code strip.dispatchDraw()} still forces RenderThread to walk/batch all off-screen
     * children on every frame (+0.7–1.1 ms {@code IssueDrawCommands} on MiTV-ASTP0), so viewport
     * culling stays enabled whenever a horizontal strip has children.
     */
    static boolean shouldUseHorizontalStripCulling(int childCount) {
        return childCount > 0;
    }

    static boolean shouldRunFullBeginNavigation(boolean alreadyNavigating) {
        return !alreadyNavigating;
    }

    static boolean shouldEagerLoadCuratedHistoryCard(boolean tvDevice, int index) {
        return !tvDevice || index < 8;
    }

    private void cancelHeroTextAnimations() {
        if (!heroTextAnimating) return;
        heroTextAnimating = false;
        heroTextAnimSeq++;
        View[] textViews = new View[] {heroEyebrowView, heroArtisticTitle, heroMetaRow, heroDescTv};
        for (View tv : textViews) {
            if (tv == null) continue;
            tv.animate().cancel();
            if (tv.getAlpha() != 1f) tv.setAlpha(1f);
            if (tv.getTranslationX() != 0f) tv.setTranslationX(0f);
        }
    }

    private void beginNavigation() {
        if (!a.isTvDevice() || !active()) return;
        navigationUntil = android.os.SystemClock.uptimeMillis() + NAVIGATION_QUIET_MS;
        if (!shouldRunFullBeginNavigation(navigationBusy)) return;
        navigationBusy = true;
        if (!backfillQueue.isEmpty() || pendingBackfill != null) {
            cancelPosterBackfill(true);
        }
        if (pendingHeroLoad != null) {
            a.ui.removeCallbacks(pendingHeroLoad);
            pendingHeroLoad = null;
        }
        if (pendingHeroLogoApply != null) {
            a.ui.removeCallbacks(pendingHeroLogoApply);
            pendingHeroLogoApply = null;
        }
        if (pendingHeroPrewarm != null) {
            a.ui.removeCallbacks(pendingHeroPrewarm);
            pendingHeroPrewarm = null;
        }
        cancelHeroTextAnimations();
        if (heroArt != null) {
            heroArt.setNavigationBusy(true);
            heroArt.stopCrossfade();
        }
        int navSy = a.scroll == null ? 0 : a.scroll.getScrollY();
        if (ambient != null
                && shouldPauseAmbientForNavigation(
                        a.isTvDevice(),
                        rapidNavBurstActive,
                        fullBleedTvHero,
                        navSy,
                        heroBackdropStageHeightPx)) {
            ambient.setNavigationPaused(true);
        }
        a.ui.postDelayed(settleNavigation, NAVIGATION_QUIET_MS);
    }

    private void finishFocusedWork(View owner, Runnable work) {
        if (!navigationBusy) {
            if (active() && owner.hasFocus()) work.run();
            return;
        }
        deferredFocusWork =
                () -> {
                    if (active() && owner.hasFocus() && owner.isShown()) work.run();
                };
    }

    boolean active() {
        return ticket == a.generation && !a.isFinishing();
    }

    static final class StartupCache {
        final String siteKey;
        final TvCuratedHome.Catalog curated;
        final Snapshot library;

        StartupCache(String siteKey, TvCuratedHome.Catalog curated, Snapshot library) {
            this.siteKey = siteKey;
            this.curated = curated;
            this.library = library;
        }
    }

    static StartupCache readStartupCache(MainActivity activity, String siteKey) {
        return new StartupCache(
                siteKey, TvCuratedHome.peekOrSeed(activity), readDiskSnapshot(activity, siteKey));
    }

    void show() {
        final StartupCache startupCache = a.startupHomeCache;
        // Always stamp perfHomeShowNs unconditionally (~30ns) so enabling MarcoHomePerf DEBUG
        // after startup never produces t_ms=-1.
        a.perfHomeShowNs = System.nanoTime();
        if (MainActivity.isHomePerfLogEnabled()) {
            android.util.Log.d(
                    "MarcoHomePerf", "home_show t_ms=0 site=" + (site == null ? "" : site.key));
            ensureFrameMetricsHook();
        }
        autoLoadMoreThresholdPx = a.dp(260);
        if (a.isTvDevice()) {
            PlaybackControls.resetTvSessionSpeed();
        }
        a.renderPage("", "", true);
        ambient = a.homeAmbient;
        ticket = a.generation;
        if (a.current != null) a.current.home = true;
        state = a.current == null ? null : a.current.homeState;
        if (state == null || !site.key.equals(state.site) || state.engineEpoch != a.engineEpoch) {
            state = new State(site.key);
            state.engineEpoch = a.engineEpoch;
            if (a.current != null) a.current.homeState = state;
        }
        boolean tvLeftDock = a.homeDock != null && a.homeDock.tvLeft;
        boolean tvTopBar = a.homeDock != null && a.homeDock.tvTopLabeled;
        boolean bottomDock = !tvLeftDock && a.useBottomDock();
        int rightPadDp = a.homeDock != null ? a.homeDock.sideMarginDp : 44;
        int bottomPadDp = Math.max(86, Math.round(50 * navScale) + 36);
        int leftPadDp =
                tvLeftDock
                        ? (a.homeDock != null
                                ? Math.max(
                                        64,
                                        Math.round(
                                                a.homeDock.contentLeftInsetPx()
                                                        / Math.max(
                                                                0.5f,
                                                                a.getResources()
                                                                        .getDisplayMetrics()
                                                                        .density)))
                                : Math.max(64, Math.round(46 * navScale) + 18))
                        : rightPadDp;
        int topPadDp = tvTopBar ? (a.homeDock != null ? a.homeDock.topOverlayInsetDp() : 84) : 28;
        tvHeroHiddenTopPadDp = topPadDp;
        fullBleedTvHero = a.isTvDevice() && !a.privateMode && (tvTopBar || tvLeftDock);
        tvContentLeftPadPx =
                (tvLeftDock && a.homeDock != null)
                        ? a.homeDock.contentLeftInsetPx()
                        : a.dp(leftPadDp);
        tvContentRightPadPx = a.dp(rightPadDp);
        if (bottomDock) {
            a.body.setPadding(a.dp(18), a.dp(16), a.dp(18), a.dp(bottomPadDp));
        } else if (fullBleedTvHero) {
            a.body.setPadding(0, 0, 0, a.dp(48));
        } else {
            a.body.setPadding(a.dp(leftPadDp), a.dp(topPadDp), a.dp(rightPadDp), a.dp(48));
        }
        a.body.setClipChildren(false);
        a.body.setClipToPadding(false);
        a.body.setBackground(null);
        a.scroll.setClipChildren(false);
        a.scroll.setBackground(null);
        float width = a.windowWidth() / a.getResources().getDisplayMetrics().density;
        int marginDp = bottomDock ? 36 : (leftPadDp + rightPadDp);
        posterWidth = Math.max(48, (int) ((width - marginDp - (COLUMNS - 1) * 18) / COLUMNS) - 8);
        curatedHeroHeightPx = 0;
        heroBackdropStageHeightPx = 0;
        if (tvLeftDock && !fullBleedTvHero) {
            TextView homeTitle = a.text("首页", 28, MainActivity.WHITE);
            homeTitle.setTypeface(null, Typeface.BOLD);
            a.body.addView(homeTitle);
            a.gap(a.body, 18);
        }
        TvScrollView tvScroller =
                (a.isTvDevice() && a.scroll instanceof TvScrollView)
                        ? (TvScrollView) a.scroll
                        : null;
        if (tvScroller != null) {
            tvScroller.onMotionSettled =
                    () -> {
                        if (!MainActivity.isHomePerfLogEnabled() || !active()) return;
                        logScrollSettled();
                    };
        }
        if (a.isTvDevice() && !a.privateMode) {
            curatedHost =
                    tvScroller != null
                            ? new TvScrollView.ViewportLinearLayout(a, tvScroller)
                            : a.vertical();
            curatedHost.setTag("home-curated-host");
            curatedHost.setBackground(null);
            curatedHost.setClipChildren(false);
            curatedHost.setClipToPadding(false);
            a.body.addView(curatedHost, new LinearLayout.LayoutParams(-1, -2));
            curatedCatalog =
                    startupCache != null ? startupCache.curated : TvCuratedHome.peekOrSeed(a);
            if (TvHomeSections.isSubscriptionPosterSource(a) && site != null) {
                Snapshot preloaded =
                        state.snapshot != null ? state.snapshot : a.homeData.get(site.key);
                if (preloaded == null
                        && startupCache != null
                        && site.key.equals(startupCache.siteKey)
                        && startupCache.library != null
                        && !startupCache.library.videos.isEmpty()) {
                    preloaded = startupCache.library;
                }
                if (preloaded != null) {
                    snapshot = preloaded;
                }
            }
            long curatedStart = android.os.SystemClock.elapsedRealtime();
            renderCuratedSection(curatedCatalog);
            if (!a.layoutReady) {
                a.startupCuratedBuildMs = android.os.SystemClock.elapsedRealtime() - curatedStart;
                a.startupDramaCards = curatedDramaCards.size();
            }
            final int curatedTicket = ticket;
            if (!curatedCatalog.live || curatedCatalog.stale) {
                Runnable refreshCurated =
                        () -> {
                            if (!active()
                                    || curatedTicket != ticket
                                    || a.current == null
                                    || !a.current.home
                                    || hasModalDialogOpen()) {
                                return;
                            }
                            TvCuratedHome.loadAsync(
                                    a,
                                    fresh -> {
                                        final Runnable applyFresh =
                                                new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        if (!active()
                                                                || curatedTicket != ticket
                                                                || fresh == null
                                                                || a.current == null
                                                                || !a.current.home
                                                                || hasModalDialogOpen()) {
                                                            return;
                                                        }
                                                        if ((busy
                                                                        || navigationBusy
                                                                        || a.isRecentlyInteracting(
                                                                                MainActivity
                                                                                        .TV_STARTUP_QUIET_WINDOW_MS))
                                                                && a.isTvDevice()) {
                                                            a.ui.postDelayed(this, 1200L);
                                                            return;
                                                        }
                                                        if (!fresh.live
                                                                && curatedCatalog != null
                                                                && !curatedCatalog.live) {
                                                            return;
                                                        }
                                                        if (curatedCatalog != null
                                                                && curatedCatalog.live
                                                                && (fresh == curatedCatalog
                                                                        || TvCuratedHome
                                                                                .sameCatalogVisuals(
                                                                                        curatedCatalog,
                                                                                        fresh))) {
                                                            curatedCatalog = fresh;
                                                            return;
                                                        }
                                                        View curF = a.getCurrentFocus();
                                                        String restoreCuratedTag =
                                                                (curF != null
                                                                                && curF.getTag()
                                                                                        instanceof
                                                                                        String
                                                                                && ((String)
                                                                                                curF
                                                                                                        .getTag())
                                                                                        .startsWith(
                                                                                                "home-curated-"))
                                                                        ? (String) curF.getTag()
                                                                        : null;
                                                        curatedCatalog = fresh;
                                                        renderCuratedSection(fresh);
                                                        wireNavigation();
                                                        if (restoreCuratedTag != null
                                                                && curatedHost != null) {
                                                            if (pendingSwitchAnchor == null
                                                                    || pendingSwitchAnchor.consumed
                                                                    || pendingSwitchAnchor
                                                                            .userMovedFocus) {
                                                                View match =
                                                                        curatedHost.findViewWithTag(
                                                                                restoreCuratedTag);
                                                                if (match != null
                                                                        && match.isShown()) {
                                                                    match.requestFocus();
                                                                } else {
                                                                    View fallback =
                                                                            firstVisibleCuratedFocusTarget();
                                                                    if (fallback != null
                                                                            && fallback.isShown()) {
                                                                        fallback.requestFocus();
                                                                    }
                                                                }
                                                            }
                                                        } else if (pendingSwitchAnchor != null
                                                                && pendingSwitchAnchor
                                                                        .canApplyFocus(
                                                                                ticket,
                                                                                sourceSwitchSerial,
                                                                                site == null
                                                                                        ? ""
                                                                                        : site.key,
                                                                                hasModalDialogOpen())) {
                                                            alignSwitchAnchorIfActive(false);
                                                        }
                                                    }
                                                };
                                        applyFresh.run();
                                    });
                        };
                long refreshDelay =
                        curatedCatalogRefreshDelayMs(curatedCatalog.live, curatedCatalog.stale);
                if (refreshDelay <= 0L) {
                    a.ui.post(refreshCurated);
                } else {
                    a.ui.postDelayed(refreshCurated, refreshDelay);
                }
            }
        }
        LinearLayout belowHeroWrap;
        if (fullBleedTvHero) {
            belowHeroWrap = a.vertical();
            belowHeroWrap.setBackground(null);
            belowHeroWrap.setClipChildren(false);
            belowHeroWrap.setClipToPadding(false);
            belowHeroWrap.setPadding(tvContentLeftPadPx, 0, tvContentRightPadPx, 0);
            a.body.addView(belowHeroWrap, new LinearLayout.LayoutParams(-1, -2));
        } else {
            belowHeroWrap = a.body;
        }
        historyHost = a.vertical();
        historyHost.setBackground(null);
        historyHost.setClipChildren(false);
        historyHost.setClipToPadding(false);
        belowHeroWrap.addView(historyHost, new LinearLayout.LayoutParams(-1, -2));
        historySection();
        sourceLibraryHost = a.vertical();
        sourceLibraryHost.setTag("home-source-library-host");
        sourceLibraryHost.setBackground(null);
        sourceLibraryHost.setClipChildren(false);
        sourceLibraryHost.setClipToPadding(false);
        boolean showSourceLibrary =
                !a.isTvDevice() || TvHomeSections.isVisible(a, TvHomeSections.ID_SOURCE_LIBRARY);
        sourceLibraryHost.setVisibility(showSourceLibrary ? View.VISIBLE : View.GONE);
        belowHeroWrap.addView(sourceLibraryHost, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout libraryParent = sourceLibraryHost;
        LinearLayout heading = a.row();
        heading.setBackground(null);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setClipChildren(false);
        heading.setClipToPadding(false);
        heading.setPadding(0, a.dp(6), 0, a.dp(10));
        TextView title = a.text(a.isTvDevice() ? "片库" : "发现", 22, MainActivity.WHITE);
        title.setTypeface(null, Typeface.BOLD);
        heading.addView(title, new LinearLayout.LayoutParams(-2, -2));
        source =
                pill(
                        site.name,
                        "source-switcher",
                        () -> {
                            closeHomeModules();
                            a.chooseSources();
                        });
        source.setPadding(a.dp(Math.round(14 * navScale)), 0, a.dp(Math.round(14 * navScale)), 0);
        source.setCompoundDrawablePadding(a.dp(9));
        source.setCompoundDrawables(null, null, new SourceChevron(a), null);
        source.setOnFocusChangeListener((v, f) -> styleSource(f));
        styleSource(false);
        source.setMaxWidth(a.dp(Math.round(220 * Math.max(1f, navScale))));
        source.setContentDescription("当前片源：" + site.name + "，按确认键切换");
        LinearLayout.LayoutParams sourceSize =
                new LinearLayout.LayoutParams(-2, a.dp(Math.round(34 * navScale)));
        sourceSize.leftMargin = a.dp(14);
        heading.addView(source, sourceSize);
        if (a.isTvDevice() && !a.privateMode) {
            homeModuleRevision = HomeModuleRegistry.revision(a);
            List<HomeModuleRegistry.Module> modules = HomeModuleRegistry.installed(a);
            if (!modules.isEmpty()) {
                homeModules = new HomeModules(this, a, modules);
                LinearLayout.LayoutParams buttonSize = new LinearLayout.LayoutParams(sourceSize);
                buttonSize.leftMargin = a.dp(10);
                homeModules.addButtons(heading, buttonSize);
            }
        }
        if (a.isTvDevice()) {
            filterToggle =
                    pill(
                            "筛选",
                            "home-filters",
                            () -> {
                                closeHomeModules();
                                showFilters();
                            });
            filterToggle.setPadding(
                    a.dp(Math.round(14 * navScale)), 0, a.dp(Math.round(14 * navScale)), 0);
            UiCompat.setDefaultFocusHighlightEnabled(filterToggle, false);
            filterToggle.setOnFocusChangeListener((v, f) -> styleFilterToggle(f));
            styleFilterToggle(false);
            filterToggle.setVisibility(
                    SourceController.isConfigOrNetdiskSite(site) ? View.GONE : View.VISIBLE);
            LinearLayout.LayoutParams filterSize =
                    new LinearLayout.LayoutParams(-2, a.dp(Math.round(34 * navScale)));
            filterSize.leftMargin = a.dp(10);
            heading.addView(filterToggle, filterSize);
            libraryAction = pill("打开片库", "home-open-source-library", this::openSourceLibrary);
            libraryAction.setVisibility(View.GONE);
            heading.addView(libraryAction, new LinearLayout.LayoutParams(filterSize));
        } else {
            filterToggle = null;
        }
        libraryParent.addView(heading);
        if (homeModules != null) {
            libraryParent.addView(homeModules.body, new LinearLayout.LayoutParams(-1, -2));
            libraryParent.addView(homeModules.library, new LinearLayout.LayoutParams(-1, -2));
            libraryParent = homeModules.library;
        }
        filters = new CategoryFlow(a, this::wireNavigation);
        filters.setPadding(0, a.dp(2), 0, a.dp(8));
        if (a.isTvDevice()) {
            categoryScroll = new android.widget.HorizontalScrollView(a);
            categoryScroll.setTag("home-category-scroll");
            categoryScroll.setBackground(null);
            categoryScroll.setHorizontalScrollBarEnabled(false);
            categoryScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            categoryScroll.setFocusable(false);
            categoryScroll.setClipToPadding(false);
            categoryScroll.addView(
                    filters, new android.widget.HorizontalScrollView.LayoutParams(-2, -2));
            libraryParent.addView(categoryScroll, new LinearLayout.LayoutParams(-1, -2));
        } else {
            categoryScroll = null;
            libraryParent.addView(filters);
        }
        inlineFilters = new InlineFilters(this);
        libraryParent.addView(inlineFilters, new LinearLayout.LayoutParams(-1, -2));
        status = a.text("正在整理片单…", 13, MainActivity.MUTED);
        status.setPadding(a.dp(4), a.dp(12), 0, a.dp(12));
        libraryParent.addView(status);
        panSearchWorkbench = a.vertical();
        panSearchWorkbench.setTag("tv-pan-search-workbench");
        panSearchWorkbench.setClipChildren(false);
        panSearchWorkbench.setClipToPadding(false);
        panSearchWorkbench.setVisibility(View.GONE);
        libraryParent.addView(panSearchWorkbench, new LinearLayout.LayoutParams(-1, -2));
        earlier =
                pill(
                        "查看前面的影片",
                        "home-earlier",
                        () -> showWindow(Math.max(0, state.windowStart - windowSize())));
        earlier.setVisibility(View.GONE);
        libraryParent.addView(earlier, new LinearLayout.LayoutParams(a.dp(180), a.dp(40)));
        content =
                tvScroller != null
                        ? new TvScrollView.ViewportLinearLayout(a, tvScroller)
                        : a.vertical();
        content.setBackground(null);
        content.setClipChildren(false);
        content.setClipToPadding(false);
        if (a.isTvDevice()) {
            content.setMinimumHeight(Math.max(a.dp(420), a.windowHeight() - a.dp(96)));
        }
        libraryParent.addView(content);
        more =
                pill(
                        "加载更多",
                        "home-load-more",
                        () -> {
                            if (snapshot == null
                                    || (snapshot.recommendationsPending
                                            && state.category.isEmpty())) {
                                loadHome();
                                return;
                            }
                            if (windowEnd() < state.videos.size()) {
                                showWindow(state.windowStart + windowSize());
                                return;
                            }
                            boolean reloadFirst = !state.ready || state.videos.isEmpty();
                            nextLoadExplicitWindowAdvance = !reloadFirst;
                            loadCategory(reloadFirst);
                            nextLoadExplicitWindowAdvance = false;
                        });
        LinearLayout footer = a.row();
        footer.setClipChildren(false);
        footer.setClipToPadding(false);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, a.dp(14), 0, a.dp(8));
        footer.addView(more, new LinearLayout.LayoutParams(a.dp(180), a.dp(40)));
        libraryParent.addView(footer);
        more.setVisibility(View.GONE);
        final int[] lastHomeScrollY = {Integer.MIN_VALUE};
        final android.view.ViewTreeObserver.OnScrollChangedListener homeScrollListener =
                () -> {
                    if (!active() || a.scroll == null) return;
                    int sy = a.scroll.getScrollY();
                    // Window-wide notifications include every horizontal shelf animation.
                    if (sy == lastHomeScrollY[0]) return;
                    boolean scrolling = lastHomeScrollY[0] != Integer.MIN_VALUE;
                    lastHomeScrollY[0] = sy;
                    if (scrolling) beginNavigation();
                    if (a.homeDock != null) a.homeDock.onScrollY(sy);
                    syncBackdropScrollState(sy);
                    if (ambient != null && !isRapidKeyNavigating()) {
                        if (shouldAllowCardAmbientFollow(
                                fullBleedTvHero, sy, heroBackdropStageHeightPx)) {
                            ambient.clearDeferredColors();
                            View focused = a.getCurrentFocus();
                            ImageView focusedPoster =
                                    (focused != null && focused.isAttachedToWindow())
                                            ? TvV17PosterCard.findPosterView(focused)
                                            : null;
                            if (focusedPoster instanceof AmbientPoster
                                    && ambient.wanted != focusedPoster) {
                                ambient.follow(focusedPoster);
                            }
                            ambient.setNavigationPaused(false);
                        } else {
                            // Entering/scrolling inside Hero zone on TV: pause ambient first so
                            // any active dual-bitmap morph snaps before scrollReveal reduces alpha
                            // (avoiding an 8.3 MB HWUI saveLayer FBO and Hero pacer collisions).
                            if (a.isTvDevice() && navigationBusy) {
                                ambient.setNavigationPaused(true);
                            }
                            if (fullBleedTvHero
                                    && lastHeroAmbientC0 != 0
                                    && ambient.wanted != null) {
                                ambient.followHeroColors(lastHeroAmbientC0, lastHeroAmbientC1);
                            }
                        }
                        ambient.setScrollReveal(
                                HomeAmbient.computeScrollReveal(sy, curatedHeroHeightPx));
                    }
                    if ((curatedHost != null || a.isTvDevice()) && scrolling) {
                        backfillState.markViewportChanged();
                        viewportPostersDeferred = true;
                    }
                    if (sy <= 0) return;
                    if (pendingAutoOpenLibrary != null) {
                        triggerAutoOpenSourceLibraryNow();
                    }
                    View child = a.scroll.getChildAt(0);
                    if (child == null) return;
                    int diff = child.getBottom() - (a.scroll.getHeight() + sy);
                    if (diff <= autoLoadMoreThresholdPx) {
                        int focusedRow = focusedLibraryRowIndex();
                        if (!a.isTvDevice()) {
                            maybeAutoLoadMore();
                        } else if (shouldProactivelyPrefetchNextPage(
                                true,
                                focusedRow,
                                totalWindowRows(),
                                diff,
                                autoLoadMoreThresholdPx)) {
                            maybePrefetchNextPage();
                            if ((navigationBusy || busy)) {
                                pendingAutoLoadMoreOnSettle = true;
                            }
                        }
                    }
                };
        wireNavigation();
        final android.view.ViewTreeObserver.OnGlobalFocusChangeListener homeFocusListener =
                a.root == null
                        ? null
                        : (oldFocus, newFocus) -> {
                            if (!active()
                                    || pendingSwitchAnchor == null
                                    || pendingSwitchAnchor.consumed) {
                                return;
                            }
                            if (hasModalDialogOpen()) return;
                            if (newFocus != null && newFocus != source && newFocus != a.root) {
                                pendingSwitchAnchor.markUserMovedFocus();
                            }
                        };
        a.scroll.addOnAttachStateChangeListener(
                new View.OnAttachStateChangeListener() {
                    @Override
                    public void onViewAttachedToWindow(View v) {
                        android.view.ViewTreeObserver scrollVto = v.getViewTreeObserver();
                        if (scrollVto != null && scrollVto.isAlive()) {
                            scrollVto.removeOnScrollChangedListener(homeScrollListener);
                            scrollVto.addOnScrollChangedListener(homeScrollListener);
                        }
                        if (homeFocusListener != null && a.root != null) {
                            android.view.ViewTreeObserver rootVto = a.root.getViewTreeObserver();
                            if (rootVto != null && rootVto.isAlive()) {
                                rootVto.removeOnGlobalFocusChangeListener(homeFocusListener);
                                rootVto.addOnGlobalFocusChangeListener(homeFocusListener);
                            }
                        }
                    }

                    @Override
                    public void onViewDetachedFromWindow(View v) {
                        a.ui.removeCallbacks(settleNavigation);
                        if (pendingSilentRefresh != null) {
                            a.ui.removeCallbacks(pendingSilentRefresh);
                            pendingSilentRefresh = null;
                        }
                        if (pendingAutoOpenLibrary != null) {
                            a.ui.removeCallbacks(pendingAutoOpenLibrary);
                            pendingAutoOpenLibrary = null;
                        }
                        cancelCategoryPrefetch(null);
                        if (v instanceof TvScrollView) {
                            ((TvScrollView) v).onMotionSettled = null;
                        }
                        detachFrameMetricsHook();
                        postNavigationUiTasks.clear();
                        cancelPendingLoadedPageTask(true);
                        cancelPosterBackfill(false);
                        backfillState.reset();
                        deferredFocusWork = null;
                        navigationBusy = viewportPostersDeferred = false;
                        rapidNavBurstActive = false;
                        rapidNavKeyStreak = 0;
                        lastNavKeyDownMs = 0L;
                        if (ambient != null) ambient.setNavigationPaused(false);
                        lastHomeScrollY[0] = Integer.MIN_VALUE;
                        android.view.ViewTreeObserver scrollVto = v.getViewTreeObserver();
                        if (scrollVto != null && scrollVto.isAlive()) {
                            scrollVto.removeOnScrollChangedListener(homeScrollListener);
                        }
                        if (homeFocusListener != null && a.root != null) {
                            android.view.ViewTreeObserver rootVto = a.root.getViewTreeObserver();
                            if (rootVto != null && rootVto.isAlive()) {
                                rootVto.removeOnGlobalFocusChangeListener(homeFocusListener);
                            }
                        }
                        detachPendingAnchorLayoutListener();
                        cancelHeroPreview();
                        if (pendingHeroLoad != null) {
                            a.ui.removeCallbacks(pendingHeroLoad);
                            pendingHeroLoad = null;
                        }
                        if (pendingHeroPrewarm != null) {
                            a.ui.removeCallbacks(pendingHeroPrewarm);
                            pendingHeroPrewarm = null;
                        }
                    }
                });
        try {
            android.view.ViewTreeObserver initScrollVto = a.scroll.getViewTreeObserver();
            if (initScrollVto != null && initScrollVto.isAlive()) {
                initScrollVto.addOnScrollChangedListener(homeScrollListener);
            }
        } catch (Throwable ignored) {
        }
        if (homeFocusListener != null && a.root != null) {
            try {
                android.view.ViewTreeObserver initRootVto = a.root.getViewTreeObserver();
                if (initRootVto != null && initRootVto.isAlive()) {
                    initRootVto.addOnGlobalFocusChangeListener(homeFocusListener);
                }
            } catch (Throwable ignored) {
            }
        }
        retainedRoot = a.root;
        retainedBody = a.body;
        retainedScroll = a.scroll;
        retainedDock = a.homeDock;
        retainedWidth = a.windowWidth();
        retainedHeight = a.windowHeight();
        retainedFontScale = a.getResources().getConfiguration().fontScale;
        retainedEngineEpoch = a.engineEpoch;
        retainedAppearance = appearance();
        if (a.current != null) a.current.retainedHome = this;
        if (a.isTvDevice()) {
            SourcePicker.prewarmForHomeIdle(a);
            CatalogScreen.prewarmTvHistoryOnIdle(a);
        }
        boolean explicitSelection =
                a.current != null && site.key.equals(a.current.explicitlySelectedHomeSite);
        if (a.current != null) a.current.explicitlySelectedHomeSite = null;
        if (explicitSelection && site.key.equals(a.crashRecoveredDeferredSite)) {
            a.crashRecoveredDeferredSite = "";
        }
        boolean pluginDeferred = deferPluginLibrary(curatedHost != null, explicitSelection, site);
        boolean deferred = !showSourceLibrary || pluginDeferred;
        boolean autoExpand =
                pluginDeferred
                        && shouldAutoExpandDeferredLibrary(
                                showSourceLibrary, site.key, a.crashRecoveredDeferredSite);
        Snapshot saved = state.snapshot != null ? state.snapshot : a.homeData.get(site.key);
        if (saved != null
                && (state.snapshot != null || System.currentTimeMillis() - saved.time < 300000)) {
            snapshot = saved;
            renderSnapshot(!deferred);
            if (showSourceLibrary
                    && pendingAutoOpenLibrary == null
                    && needsLibraryRefresh(saved, true)) {
                if (autoExpand) scheduleSilentHomeRefresh();
                else if (deferred) offerSourceLibrary();
            }
            return;
        }
        if ((!a.reduced || deferred) && (site.api == null || !site.api.contains("fixture.test"))) {
            Snapshot disk =
                    startupCache != null && site.key.equals(startupCache.siteKey)
                            ? startupCache.library
                            : null;
            if (disk != null && !disk.videos.isEmpty()) {
                snapshot = disk;
                a.homeData.put(site.key, disk);
                renderSnapshot(!deferred);
                if (showSourceLibrary
                        && pendingAutoOpenLibrary == null
                        && needsLibraryRefresh(disk, a.isTvDevice())) {
                    if (autoExpand) scheduleSilentHomeRefresh();
                    else if (deferred) offerSourceLibrary();
                    else if (a.isTvDevice()) scheduleSilentHomeRefresh();
                    else refreshHomeSilently();
                }
                return;
            }
        }
        boolean needHeroFromSub =
                shouldAutoLoadSourceForSubscriptionHero(
                        a.isTvDevice(),
                        a.privateMode,
                        TvHomeSections.isVisible(a, TvHomeSections.ID_HERO),
                        TvHomeSections.posterSource(a));
        if (!showSourceLibrary) {
            status.setVisibility(View.GONE);
            if (filterToggle != null) filterToggle.setVisibility(View.GONE);
            if (libraryAction != null) libraryAction.setVisibility(View.GONE);
            if (needHeroFromSub && snapshot == null) {
                loadHome();
            }
        } else if (autoExpand) {
            scheduleAutoOpenSourceLibrary();
        } else if (deferred) {
            if (needHeroFromSub && snapshot == null) {
                loadHome();
            } else {
                offerSourceLibrary();
            }
        } else {
            loadHome();
        }
    }

    // The public TV shelves are independent of heavy native/JS/Node/Python spider runtimes;
    // deferring them during passive boot prevents cold WebView/Node/JAR init stalls on startup.
    static boolean deferPluginLibrary(
            boolean publicTvHome, boolean explicitSelection, Cms.Site site) {
        if (!publicTvHome || explicitSelection || site == null) return false;
        return CspEngine.eligible(site)
                || JsEngine.eligible(site)
                || DrpyEngine.eligible(site)
                || NativePythonEngine.eligible(site)
                || CatPawEngine.eligible(site);
    }

    /**
     * Whether a deferred TV home source library should automatically expand after first-frame
     * paint instead of waiting behind a manual "打开片库" button.
     */
    static boolean shouldAutoExpandDeferredLibrary(
            boolean showSourceLibrary, String siteKey, String crashRecoveredSiteKey) {
        if (!showSourceLibrary) return false;
        if (siteKey != null && !siteKey.isEmpty() && siteKey.equals(crashRecoveredSiteKey)) {
            return false;
        }
        return true;
    }

    private boolean isSourceLibrarySectionVisible() {
        return sourceLibraryHost == null || sourceLibraryHost.getVisibility() == View.VISIBLE;
    }

    private static boolean isViewInside(View child, View ancestor) {
        if (child == null || ancestor == null) return false;
        android.view.ViewParent p = child.getParent();
        if (child == ancestor) return true;
        while (p instanceof View) {
            if (p == ancestor) return true;
            p = p.getParent();
        }
        return false;
    }

    private boolean shouldAutoExpandCurrentLibrary() {
        return site != null
                && shouldAutoExpandDeferredLibrary(
                        isSourceLibrarySectionVisible(), site.key, a.crashRecoveredDeferredSite);
    }

    private void cancelPendingAutoOpenSourceLibrary() {
        if (pendingAutoOpenLibrary != null) {
            a.ui.removeCallbacks(pendingAutoOpenLibrary);
            pendingAutoOpenLibrary = null;
        }
    }

    private void scheduleAutoOpenSourceLibrary() {
        cancelPendingAutoOpenSourceLibrary();
        if (!active() || !isSourceLibrarySectionVisible() || site == null) return;
        if (libraryAction != null) libraryAction.setVisibility(View.GONE);
        if (snapshot == null) {
            status.setText("正在加载片单…");
            status.setVisibility(View.VISIBLE);
            if (a.current != null && a.current.focus == null) {
                View initial = firstVisibleCuratedFocusTarget();
                if (initial != null && initial.getTag() != null) {
                    a.current.focus = String.valueOf(initial.getTag());
                    restoreFocus();
                }
            }
        }
        wireNavigation();
        final int scheduledTicket = ticket;
        final int scheduledRequest = request;
        final Cms.Site scheduledSite = site;
        final Runnable task =
                new Runnable() {
                    private int deferCount;

                    @Override
                    public void run() {
                        if (!active()
                                || scheduledTicket != ticket
                                || scheduledRequest != request
                                || scheduledSite != site) {
                            if (pendingAutoOpenLibrary == this) pendingAutoOpenLibrary = null;
                            return;
                        }
                        if (busy || (snapshot != null && state.ready)) {
                            if (pendingAutoOpenLibrary == this) pendingAutoOpenLibrary = null;
                            return;
                        }
                        if (hasModalDialogOpen()) {
                            deferCount++;
                            a.ui.postDelayed(this, 600L);
                            return;
                        }
                        if (navigationBusy && deferCount < 4) {
                            deferCount++;
                            a.ui.postDelayed(this, 350L);
                            return;
                        }
                        if (pendingAutoOpenLibrary == this) pendingAutoOpenLibrary = null;
                        performOpenSourceLibrary();
                    }
                };
        pendingAutoOpenLibrary = task;
        a.ui.postDelayed(task, 450L);
    }

    private void triggerAutoOpenSourceLibraryNow() {
        if (pendingAutoOpenLibrary == null) return;
        cancelPendingAutoOpenSourceLibrary();
        if (!active() || busy || !isSourceLibrarySectionVisible()) return;
        if (snapshot != null && state.ready) return;
        performOpenSourceLibrary();
    }

    private void performOpenSourceLibrary() {
        if (!active() || busy) return;
        if (libraryAction != null) {
            if (libraryAction.hasFocus()) source.requestFocus();
            libraryAction.setVisibility(View.GONE);
        }
        if (filterToggle != null) {
            filterToggle.setVisibility(
                    SourceController.isConfigOrNetdiskSite(site) ? View.GONE : View.VISIBLE);
        }
        wireNavigation();
        if (snapshot == null || snapshot.recommendationsPending) loadHome();
        else if (!state.ready && !state.category.isEmpty()) loadCategory(true);
        else refreshHomeSilently();
    }

    static boolean canRestoreDeferredLibrary(
            boolean publicTvHome, Cms.Config config, String selected, String interrupted) {
        if (config == null
                || selected == null
                || selected.isEmpty()
                || !selected.equals(interrupted)) return false;
        for (Cms.Site candidate : config.sites) {
            if (candidate != null && selected.equals(candidate.key))
                return deferPluginLibrary(publicTvHome, false, candidate);
        }
        return false;
    }

    static boolean needsLibraryRefresh(Snapshot cached, boolean tv) {
        return System.currentTimeMillis() - cached.time >= (tv ? 1800000L : 300000L)
                || ((cached.filterSchema == null || cached.filterSchema.trim().length() <= 2)
                        && !cached.categories.isEmpty());
    }

    private void offerSourceLibrary() {
        if (snapshot == null) {
            status.setVisibility(View.GONE);
            filterToggle.setVisibility(View.GONE);
            if (a.current != null && a.current.focus == null) {
                View initial = firstVisibleCuratedFocusTarget();
                if (initial != null && initial.getTag() != null) {
                    a.current.focus = String.valueOf(initial.getTag());
                    restoreFocus();
                }
            }
        }
        libraryAction.setText(snapshot == null || !state.ready ? "打开片库" : "刷新片库");
        libraryAction.setVisibility(View.VISIBLE);
        wireNavigation();
    }

    private void openSourceLibrary() {
        if (!active()
                || busy
                || libraryAction == null
                || libraryAction.getVisibility() != View.VISIBLE) return;
        cancelPendingAutoOpenSourceLibrary();
        if (site != null && site.key.equals(a.crashRecoveredDeferredSite)) {
            a.crashRecoveredDeferredSite = "";
        }
        performOpenSourceLibrary();
    }

    private boolean hasModalDialogOpen() {
        return (a.sourceDialog != null && a.sourceDialog.isShowing())
                || (a.appDialog != null && a.appDialog.isShowing())
                || (a.accountDialog != null && a.accountDialog.isShowing());
    }

    int viewTopInScrollContent(View target) {
        if (target == null || a.scroll == null || a.scroll.getChildCount() == 0) return 0;
        View scrollChild = a.scroll.getChildAt(0);
        int top = 0;
        View cur = target;
        while (cur != null && cur != scrollChild) {
            top += cur.getTop();
            android.view.ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        return top;
    }

    int measureAnchorRelTopPx(View target) {
        if (target == null || a.scroll == null) return 0;
        int[] tLoc = new int[2];
        int[] sLoc = new int[2];
        target.getLocationOnScreen(tLoc);
        a.scroll.getLocationOnScreen(sLoc);
        return tLoc[1] - sLoc[1];
    }

    private android.view.ViewTreeObserver.OnGlobalLayoutListener pendingAnchorLayoutListener;
    private View pendingAnchorLayoutHost;

    private void detachPendingAnchorLayoutListener() {
        if (pendingAnchorLayoutListener != null && pendingAnchorLayoutHost != null) {
            try {
                pendingAnchorLayoutHost
                        .getViewTreeObserver()
                        .removeOnGlobalLayoutListener(pendingAnchorLayoutListener);
            } catch (Throwable ignored) {
            }
        }
        pendingAnchorLayoutListener = null;
        pendingAnchorLayoutHost = null;
    }

    private boolean applySwitchAnchorStep(HomeSourceSwitchAnchor anchor, boolean consumeNow) {
        if (!active() || pendingSwitchAnchor != anchor) return false;
        if (!anchor.canApplyFocus(
                ticket, sourceSwitchSerial, site == null ? "" : site.key, hasModalDialogOpen())) {
            return false;
        }
        boolean layoutMeasured = false;
        if (a.scroll != null && a.scroll.getChildCount() > 0 && source != null) {
            View scrollChild = a.scroll.getChildAt(0);
            int contentH = scrollChild.getHeight();
            int viewportH = a.scroll.getHeight();
            layoutMeasured = contentH > 0 && viewportH > 0 && source.getHeight() > 0;
            int desiredY =
                    layoutMeasured
                            ? HomeSourceSwitchAnchor.computeAlignedScrollY(
                                    viewTopInScrollContent(source),
                                    anchor.anchorRelTopPx,
                                    contentH,
                                    viewportH)
                            : anchor.fallbackScrollY;
            if (a.scroll instanceof TvScrollView) {
                ((TvScrollView) a.scroll).suppressNextReveal = true;
            }
            a.scroll.scrollTo(0, desiredY);
            if (a.homeDock != null) a.homeDock.syncScrollYImmediate(desiredY);
            syncBackdropScrollState(desiredY);
            if (ambient != null) {
                ambient.setScrollReveal(
                        HomeAmbient.computeScrollReveal(desiredY, curatedHeroHeightPx));
            }
            if (a.current != null) a.current.scroll = desiredY;
        }
        if (source != null && source.isShown() && source.isFocusable()) {
            if (a.scroll instanceof TvScrollView) {
                ((TvScrollView) a.scroll).suppressNextReveal = true;
            }
            source.requestFocus();
            a.autoFocus = source;
            if (a.current != null) a.current.focus = "source-switcher";
        }
        if (consumeNow && layoutMeasured) {
            anchor.consume();
        }
        return layoutMeasured;
    }

    void alignSwitchAnchorIfActive(final boolean consumeAfterAlign) {
        final HomeSourceSwitchAnchor anchor = pendingSwitchAnchor;
        if (anchor == null) return;
        final String curKey = site == null ? "" : site.key;
        if (!anchor.canApplyFocus(ticket, sourceSwitchSerial, curKey, hasModalDialogOpen())) {
            detachPendingAnchorLayoutListener();
            return;
        }
        // Apply immediate best-effort alignment without consuming so the post-layout pass
        // still runs after the newly bound catalog list finishes real measurement/layout.
        applySwitchAnchorStep(anchor, false);
        detachPendingAnchorLayoutListener();
        final View host = a.scroll != null ? a.scroll : a.body;
        if (host == null) {
            if (consumeAfterAlign) anchor.consume();
            return;
        }
        final boolean[] settled = {false};
        final Runnable finalizeAlign =
                () -> {
                    if (settled[0]) return;
                    settled[0] = true;
                    detachPendingAnchorLayoutListener();
                    applySwitchAnchorStep(anchor, consumeAfterAlign);
                    if (consumeAfterAlign && !anchor.consumed && pendingSwitchAnchor == anchor) {
                        anchor.consume();
                    }
                };
        android.view.ViewTreeObserver.OnGlobalLayoutListener l =
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        if (settled[0]) {
                            detachPendingAnchorLayoutListener();
                            return;
                        }
                        if (!active() || pendingSwitchAnchor != anchor) {
                            settled[0] = true;
                            detachPendingAnchorLayoutListener();
                            return;
                        }
                        if (!anchor.canApplyFocus(
                                ticket,
                                sourceSwitchSerial,
                                site == null ? "" : site.key,
                                hasModalDialogOpen())) {
                            settled[0] = true;
                            detachPendingAnchorLayoutListener();
                            return;
                        }
                        finalizeAlign.run();
                    }
                };
        pendingAnchorLayoutListener = l;
        pendingAnchorLayoutHost = host;
        try {
            host.getViewTreeObserver().addOnGlobalLayoutListener(l);
        } catch (Throwable ignored) {
            pendingAnchorLayoutListener = null;
            pendingAnchorLayoutHost = null;
        }
        // Post-frame fallback in case layout dimensions did not trigger another global layout pass.
        host.post(finalizeAlign);
    }

    /**
     * Switches the active catalog site in-place without destroying HomeScreen, jumping to
     * scrollY=0, clearing the back stack, or letting stale requests from previous sites overwrite
     * UI/focus.
     */
    void switchSiteInPlace(Cms.Site nextSite, int anchorRelTopPx, int fallbackScrollY) {
        if (!active() || nextSite == null) return;
        cancelPendingAutoOpenSourceLibrary();
        cancelCategoryPrefetch(null);
        categoryCacheEpoch++;
        categoryPrefetchFailed.clear();
        categoryPrefetchedIds.clear();
        pendingSwrRevalidateCategories.clear();
        if (nextSite.key.equals(a.crashRecoveredDeferredSite)) {
            a.crashRecoveredDeferredSite = "";
        }
        cancelPosterBackfill();
        if (libraryAction != null) libraryAction.setVisibility(View.GONE);
        detachPendingAnchorLayoutListener();
        cancelGrid();
        if (pendingTabSwitch != null) {
            a.ui.removeCallbacks(pendingTabSwitch);
            pendingTabSwitch = null;
        }
        a.cancelPageRequests();
        a.cancelDetailPrefetch();
        replaceLoadWatchdog(null);
        request++;
        gridEpoch++;
        sourceSwitchSerial++;
        busy = false;
        pendingFocus = null;

        this.site = nextSite;
        this.snapshot = null;
        if (activeHeroFromSubscription) {
            this.curatedHeroIndex = 0;
        }
        this.state = new State(nextSite.key);
        this.state.engineEpoch = a.engineEpoch;
        if (a.current != null) {
            a.current.homeState = this.state;
            a.current.focus = "source-switcher";
        }
        this.pendingSwitchAnchor =
                new HomeSourceSwitchAnchor(
                        ticket,
                        sourceSwitchSerial,
                        nextSite.key,
                        "source-switcher",
                        anchorRelTopPx,
                        fallbackScrollY);

        if (source != null) {
            source.setText(nextSite.name);
            source.setContentDescription("当前片源：" + nextSite.name + "，按确认键切换");
        }
        if (filterToggle != null) {
            filterToggle.setVisibility(
                    SourceController.isConfigOrNetdiskSite(nextSite) ? View.GONE : View.VISIBLE);
            updateFilterToggle();
        }
        if (filters != null) filters.removeAllViews();
        tabs.clear();
        tabIds.clear();
        if (inlineFilters != null) {
            inlineFilters.clearViews();
            inlineFilters.mode = "none";
            inlineFilters.schema = "";
            inlineFilters.setVisibility(View.GONE);
        }
        clearGrid();
        if (earlier != null) earlier.setVisibility(View.GONE);
        if (more != null) more.setVisibility(View.GONE);
        if (status != null) {
            status.setText("正在加载 " + nextSite.name + "…");
            status.setVisibility(View.VISIBLE);
        }
        wireNavigation();
        alignSwitchAnchorIfActive(false);

        Snapshot saved = a.homeData.get(nextSite.key);
        if (saved != null && System.currentTimeMillis() - saved.time < 300000) {
            snapshot = saved;
            renderSnapshot();
            return;
        }
        if (!a.reduced && (nextSite.api == null || !nextSite.api.contains("fixture.test"))) {
            Snapshot disk = readDiskSnapshot(a, nextSite.key);
            if (disk != null && !disk.videos.isEmpty()) {
                snapshot = disk;
                a.homeData.put(nextSite.key, disk);
                renderSnapshot();
                if (needsLibraryRefresh(disk, a.isTvDevice())) {
                    refreshHomeSilently();
                }
                return;
            }
        }
        loadHome();
    }

    static Cms.Listing parseHomeListing(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new Cms.Listing();
        try {
            String trimmed = raw.trim();
            if (trimmed.startsWith("<")) {
                return Cms.listing(raw);
            }
            if (new JSONObject(raw).has("list")) {
                return Cms.listing(raw);
            }
        } catch (Throwable ignored) {
        }
        return new Cms.Listing();
    }

    private void scheduleSilentHomeRefresh() {
        if (pendingSilentRefresh != null) {
            a.ui.removeCallbacks(pendingSilentRefresh);
            pendingSilentRefresh = null;
        }
        final int scheduledTicket = ticket;
        final int scheduledRequest = request;
        final Cms.Site scheduledSite = site;
        final Runnable task =
                new Runnable() {
                    private int deferCount;

                    @Override
                    public void run() {
                        if (!active()
                                || scheduledTicket != ticket
                                || scheduledRequest != request
                                || scheduledSite != site) {
                            if (pendingSilentRefresh == this) pendingSilentRefresh = null;
                            return;
                        }
                        boolean localBusy = hasModalDialogOpen() || busy;
                        if (localBusy
                                || !a.tryClaimColdStartupTaskSlot(
                                        "silent_refresh", 3500L, deferCount)) {
                            if (localBusy) a.logHomePerfBg("silent_refresh", "defer", -1L);
                            deferCount++;
                            a.ui.postDelayed(this, a.nextColdStartupRetryDelayMs(4500L));
                            return;
                        }
                        if (pendingSilentRefresh == this) pendingSilentRefresh = null;
                        refreshHomeSilently();
                    }
                };
        pendingSilentRefresh = task;
        a.ui.postDelayed(task, 6000L);
    }

    void refreshHomeSilently() {
        final int token = request;
        final Cms.Site reqSite = site;
        if (reqSite == null) return;
        final long silentStartNs = a.beginColdStartupTask("silent_refresh");
        RequestScope.submit(
                a.worker,
                () -> {
                    RequestScope.configureSearchBudget(LIBRARY_SILENT_REFRESH_BUDGET_MS, true);
                    commitLoadingSite(a, reqSite.key);
                    try {
                        SourceEngine engine = libraryEngine(reqSite);
                        String raw = libraryHome(engine);
                        RequestScope.checkCurrent();
                        List<Cms.Category> categories = Cms.categories(raw);
                        Cms.Listing list = parseHomeListing(raw);
                        clean(list.videos);
                        if (list.videos.isEmpty()
                                && (categories.isEmpty()
                                        || RequestScope.remainingBudgetMs() > 4_000L)) {
                            long outerRemaining = RequestScope.remainingBudgetMs();
                            if (!categories.isEmpty() && outerRemaining < Long.MAX_VALUE) {
                                RequestScope.configureSearchBudget(
                                        Math.min(
                                                LIBRARY_HOME_VIDEOS_PROBE_MS,
                                                Math.max(1_500L, outerRemaining - 3_500L)),
                                        true);
                            }
                            try {
                                traceSourcePhase("recommendations_begin");
                                list = Cms.listing(engine.homeVideos());
                                traceSourcePhase("recommendations_ready");
                                clean(list.videos);
                            } catch (Throwable ignored) {
                            } finally {
                                if (!categories.isEmpty() && outerRemaining < Long.MAX_VALUE) {
                                    RequestScope.configureSearchBudget(
                                            Math.max(2_500L, outerRemaining - 1_500L), true);
                                }
                            }
                        }
                        RequestScope.checkCurrent();
                        String skip = "";
                        if (list.videos.isEmpty() && !categories.isEmpty()) {
                            skip = categories.get(0).id;
                            traceSourcePhase("category_begin");
                            list = Cms.listing(engine.category(skip, 1));
                            traceSourcePhase("category_ready");
                            clean(list.videos);
                        }
                        if (list.videos.isEmpty() && categories.isEmpty()) return;
                        RequestScope.checkCurrent();
                        int freshPages =
                                skip.isEmpty()
                                        ? list.pageCount
                                        : resolveEffectivePageCount(
                                                1,
                                                list.pageCount,
                                                list.pageCountExplicit,
                                                list.videos.size(),
                                                MIN_IMPLICIT_PAGE_PROBE_ITEMS);
                        final Snapshot fresh =
                                new Snapshot(list.videos, categories, skip, freshPages);
                        fresh.filterSchema = raw;
                        writeDiskSnapshot(a, reqSite.key, fresh);
                        a.ui.post(
                                () -> {
                                    final Runnable applySilentRefresh =
                                            new Runnable() {
                                                private int deferCount;

                                                @Override
                                                public void run() {
                                                    if (!active()
                                                            || snapshot == null
                                                            || reqSite != site) {
                                                        a.homeData.put(reqSite.key, fresh);
                                                        return;
                                                    }
                                                    if (a.isTvDevice()
                                                            && deferCount < 12
                                                            && (navigationBusy
                                                                    || a.isRecentlyInteracting(
                                                                            MainActivity
                                                                                    .TV_STARTUP_QUIET_WINDOW_MS))) {
                                                        deferCount++;
                                                        a.ui.postDelayed(this, 2000L);
                                                        return;
                                                    }
                                                    a.homeData.put(reqSite.key, fresh);
                                                    boolean onDefaultTab =
                                                            !busy
                                                                    && token == request
                                                                    && state != null
                                                                    && (state.category == null
                                                                            || state.category
                                                                                    .isEmpty())
                                                                    && state.page == 1;
                                                    if (onDefaultTab) {
                                                        boolean changed =
                                                                !sameSnapshotContent(
                                                                        snapshot, fresh);
                                                        snapshot = fresh;
                                                        state.snapshot = fresh;
                                                        if (changed) {
                                                            View curF = a.getCurrentFocus();
                                                            if (curF != null
                                                                    && curF.getTag()
                                                                            instanceof String
                                                                    && ((String) curF.getTag())
                                                                            .startsWith(
                                                                                    "home-video:")
                                                                    && a.current != null) {
                                                                a.current.focus =
                                                                        (String) curF.getTag();
                                                            }
                                                            state.ready = false;
                                                            renderSnapshot();
                                                        } else if (inlineFilters != null) {
                                                            inlineFilters.render();
                                                            updateFilterToggle();
                                                            wireNavigation();
                                                        }
                                                    } else {
                                                        snapshot.filterSchema = fresh.filterSchema;
                                                        if (inlineFilters != null) {
                                                            inlineFilters.render();
                                                            updateFilterToggle();
                                                            wireNavigation();
                                                        }
                                                    }
                                                }
                                            };
                                    if (a.isTvDevice() && navigationBusy) {
                                        enqueuePostNavigationUi(applySilentRefresh);
                                    } else {
                                        applySilentRefresh.run();
                                    }
                                });
                    } catch (Throwable ignored) {
                    } finally {
                        commitLoadingSite(a, "");
                        a.endColdStartupTask("silent_refresh", silentStartNs, 0L);
                    }
                });
    }

    /** Compare every displayed or actionable value, including later cards and category metadata. */
    static boolean sameSnapshotContent(Snapshot old, Snapshot fresh) {
        if (old == fresh) return true;
        if (old == null
                || fresh == null
                || old.pages != fresh.pages
                || !Objects.equals(old.skip, fresh.skip)
                || !Objects.equals(old.filterSchema, fresh.filterSchema)
                || old.recommendationsPending != fresh.recommendationsPending
                || old.categories.size() != fresh.categories.size()
                || old.videos.size() != fresh.videos.size()) return false;
        for (int i = 0; i < old.categories.size(); i++) {
            Cms.Category left = old.categories.get(i), right = fresh.categories.get(i);
            if (!Objects.equals(left.id, right.id) || !Objects.equals(left.name, right.name))
                return false;
        }
        for (int i = 0; i < old.videos.size(); i++) {
            Cms.Video left = old.videos.get(i), right = fresh.videos.get(i);
            if (!Arrays.asList(
                                    left.id,
                                    left.title,
                                    left.poster,
                                    left.remarks,
                                    left.year,
                                    left.area,
                                    left.genre,
                                    left.actor,
                                    left.director,
                                    left.description,
                                    left.action,
                                    left.tag,
                                    left.doubanScore)
                            .equals(
                                    Arrays.asList(
                                            right.id,
                                            right.title,
                                            right.poster,
                                            right.remarks,
                                            right.year,
                                            right.area,
                                            right.genre,
                                            right.actor,
                                            right.director,
                                            right.description,
                                            right.action,
                                            right.tag,
                                            right.doubanScore))
                    || left.lines.size() != right.lines.size()) return false;
            for (int l = 0; l < left.lines.size(); l++) {
                Cms.Line a = left.lines.get(l), b = right.lines.get(l);
                if (!Objects.equals(a.name, b.name) || a.episodes.size() != b.episodes.size())
                    return false;
                for (int e = 0; e < a.episodes.size(); e++) {
                    Cms.Episode x = a.episodes.get(e), y = b.episodes.get(e);
                    if (!Objects.equals(x.name, y.name)
                            || !Objects.equals(x.url, y.url)
                            || !x.headers.equals(y.headers)
                            || !String.valueOf(x.media).equals(String.valueOf(y.media)))
                        return false;
                }
            }
        }
        return true;
    }

    Map<String, Object> appearance() {
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, ?> prefs = a.prefs.getAll();
        for (String key :
                new String[] {
                    Prefs.HOME_COLUMNS,
                    Prefs.HOME_ROWS,
                    Prefs.HOME_SECTIONS,
                    Prefs.HOME_AMBIENT,
                    Prefs.WALLPAPER_ENABLED,
                    Prefs.WALLPAPER_DIM,
                    Prefs.REDUCED,
                    Prefs.REDUCED_TRANSPARENCY,
                    Prefs.UI_SCALE_PERCENT,
                    Prefs.NAV_SCALE_PERCENT,
                    Prefs.TV_HOME_CARD_TITLE_SIZE_SP,
                    Prefs.TV_HOME_CARD_TITLE_WEIGHT,
                    Prefs.TV_DOCK_POSITION,
                    Prefs.TV_NAVIGATION_MODE,
                    Prefs.TV_AMBIENT_PERCENT,
                    Prefs.TV_BG_MODE,
                    Prefs.TV_GLOW_PRESET,
                    Prefs.TV_GLOW_COLOR_LEFT,
                    Prefs.TV_GLOW_COLOR_RIGHT
                }) values.put(key, prefs.get(key));
        values.put("tv_nav_custom", TvNavConfig.signature(a));
        values.put("tv_home_sections", TvHomeSections.signature(a));
        if (a.isTvDevice()) {
            // A retained homepage may contain cards built under the previous filter.
            values.put(
                    TvHomeRecommendationPolicy.CATEGORY_KEY,
                    a.prefs.getInt(
                            TvHomeRecommendationPolicy.CATEGORY_KEY,
                            TvHomeRecommendationPolicy.ALL));
            values.put(TvHomeRecommendationPolicy.GREEN_KEY, greenHomeRecommendations());
        }
        return values;
    }

    /** Reattach the exact home tree after detail/playback, without a catalogue request. */
    boolean resume() {
        if (retainedRoot == null
                || state == null
                || (!state.ready
                        && !(snapshot == null
                                && libraryAction != null
                                && libraryAction.getVisibility() == View.VISIBLE))
                || busy
                || retainedWidth != a.windowWidth()
                || retainedHeight != a.windowHeight()
                || retainedFontScale != a.getResources().getConfiguration().fontScale
                || retainedEngineEpoch != a.engineEpoch
                || (a.isTvDevice()
                        && !a.privateMode
                        && homeModuleRevision != HomeModuleRegistry.revision(a))
                || !appearance().equals(retainedAppearance)
                || !site.key.equals(a.prefs.getString(Prefs.SELECTED_SITE, ""))) return false;
        if (a.isTvDevice()) {
            PlaybackControls.resetTvSessionSpeed();
        }
        a.preparePage(true);
        replaceLoadWatchdog(null);
        cancelPendingLoadedPageTask(true);
        ticket = a.generation;
        request++;
        cancelGrid();
        a.root = retainedRoot;
        a.body = retainedBody;
        a.scroll = retainedScroll;
        a.homeDock = retainedDock;
        a.homeAmbient = ambient;
        if (ambient != null) {
            ambient.setStagePaused(false);
            if (!navigationBusy) ambient.setNavigationPaused(false);
        }
        boolean alreadyAttached = retainedRoot.isAttachedToWindow();
        a.presentRoot(retainedRoot, false);
        ImageLoader.refreshAtmosphere(retainedRoot);
        completeColdMovieShelf();
        historySection();
        boolean curatedFirstShelfRebuilt = false;
        if (a.isTvDevice()
                && !a.privateMode
                && curatedFirstShelfHost != null
                && curatedCatalog != null) {
            boolean showHistory = TvHomeSections.isVisible(a, TvHomeSections.ID_CONTINUE_WATCHING);
            boolean showDramas = TvHomeSections.isVisible(a, TvHomeSections.ID_HOT_DRAMAS);
            boolean hasDramas =
                    showDramas
                            && !selectCuratedDramas(curatedCatalog, greenHomeRecommendations())
                                    .isEmpty();
            boolean expandFullRow =
                    TvHomeSections.shouldExpandContinueWatchingFullRow(
                            showHistory, showDramas, hasDramas);
            int maxHistoryCards = TvHomeSections.maxContinueWatchingCards(expandFullRow);
            List<WatchHistory.Entry> recentEntries =
                    showHistory
                            ? selectCuratedRecentHistory(
                                    a.displayWatchHistory(), a.privateMode, maxHistoryCards)
                            : java.util.Collections.emptyList();
            String nextSig =
                    (expandFullRow ? "F:" : "S:") + buildCuratedHistorySignature(recentEntries);
            if (!Objects.equals(nextSig, lastCuratedHistorySig)) {
                renderCuratedFirstShelfRow(curatedCatalog);
                curatedFirstShelfRebuilt = true;
            }
            if (TvCuratedHome.isMemoryCatalogStale()) {
                final int resumeCuratedTicket = ticket;
                TvCuratedHome.loadAsync(
                        a,
                        fresh -> {
                            final Runnable applyResumeFresh =
                                    new Runnable() {
                                        @Override
                                        public void run() {
                                            if (!active()
                                                    || resumeCuratedTicket != ticket
                                                    || fresh == null
                                                    || !fresh.live
                                                    || a.current == null
                                                    || !a.current.home
                                                    || hasModalDialogOpen()) {
                                                return;
                                            }
                                            if (a.isTvDevice()
                                                    && (busy
                                                            || navigationBusy
                                                            || a.isRecentlyInteracting(
                                                                    MainActivity
                                                                            .TV_STARTUP_QUIET_WINDOW_MS))) {
                                                a.ui.postDelayed(this, 1200L);
                                                return;
                                            }
                                            if (curatedCatalog != null
                                                    && curatedCatalog.live
                                                    && TvCuratedHome.sameCatalogVisuals(
                                                            curatedCatalog, fresh)) {
                                                curatedCatalog = fresh;
                                                return;
                                            }
                                            View curF = a.getCurrentFocus();
                                            String restoreTag =
                                                    (curF != null
                                                                    && curF.getTag()
                                                                            instanceof String
                                                                    && ((String) curF.getTag())
                                                                            .startsWith(
                                                                                    "home-curated-"))
                                                            ? (String) curF.getTag()
                                                            : null;
                                            curatedCatalog = fresh;
                                            renderCuratedSection(fresh);
                                            wireNavigation();
                                            if (restoreTag != null && curatedHost != null) {
                                                View match =
                                                        curatedHost.findViewWithTag(restoreTag);
                                                if (match != null && match.isShown())
                                                    match.requestFocus();
                                            }
                                        }
                                    };
                            applyResumeFresh.run();
                        });
            }
        }
        int drawn = state.windowStart;
        for (List<View> row : rows) drawn += row.size();
        boolean appended = drawn < windowEnd();
        if (appended) {
            if (alreadyAttached && rows.size() >= 2 && retainedRoot != null) {
                final int resumeDrawn = drawn;
                final int resumeEpoch = gridEpoch;
                retainedRoot.postOnAnimation(
                        () -> {
                            if (active() && resumeEpoch == gridEpoch) {
                                appendCards(resumeDrawn, resumeEpoch, true);
                            }
                        });
            } else {
                appendCards(drawn, gridEpoch, true);
            }
        }
        if (!alreadyAttached || backfillState.consumeForResume() || viewportPostersDeferred) {
            viewportPostersDeferred = false;
            resumeVisibleMissingPosters(retainedRoot);
        }
        final int resumeTicket = ticket;
        if (retainedRoot != null) {
            retainedRoot.postDelayed(
                    () -> {
                        if (active() && resumeTicket == ticket) {
                            resumeMissingPosters(retainedRoot);
                        }
                    },
                    alreadyAttached ? 850L : 16L);
        }
        updateMore();
        updateFilterContinueButton();
        if (curatedFirstShelfRebuilt
                || (appended && !(alreadyAttached && rows.size() >= 2))
                || !a.isTvDevice()) {
            wireNavigation();
        }
        if (shouldAutoExpandCurrentLibrary()
                && !busy
                && (snapshot == null
                        || (!state.ready && !canRenderCachedCategory(state, snapshot)))) {
            scheduleAutoOpenSourceLibrary();
        }
        if (snapshot != null && !snapshot.categories.isEmpty()) {
            hydrateCategoryDiskCachesAsync();
            if (canPrefetchSourceLibraryCategories()) {
                scheduleCategoryPrefetch(1100L);
            }
        }
        if (a.scroll != null) {
            int sy = a.scroll.getScrollY();
            if (a.homeDock != null) {
                a.homeDock.syncScrollYImmediate(sy);
            }
            syncBackdropScrollState(sy);
            if (ambient != null) {
                ambient.setScrollReveal(HomeAmbient.computeScrollReveal(sy, curatedHeroHeightPx));
            }
        }
        if (alreadyAttached && a.isTvDevice() && a.current != null) {
            if (a.scroll != null && a.scroll.getScrollY() != a.current.scroll) {
                a.scroll.scrollTo(0, a.current.scroll);
                if (a.homeDock != null) {
                    a.homeDock.syncScrollYImmediate(a.current.scroll);
                }
                syncBackdropScrollState(a.current.scroll);
                if (ambient != null) {
                    ambient.setScrollReveal(
                            HomeAmbient.computeScrollReveal(a.current.scroll, curatedHeroHeightPx));
                }
            }
            if (a.current.focus != null) {
                View target = retainedRoot.findViewWithTag(a.current.focus);
                if (target != null
                        && (!target.isShown() || !target.isFocusable() || !target.isEnabled())) {
                    target = MainActivity.findVisibleFocusableByTag(retainedRoot, a.current.focus);
                }
                if (target != null) {
                    if (!target.hasFocus()) target.requestFocus();
                    a.autoFocus = target;
                    ImageView targetPoster = TvV17PosterCard.findPosterView(target);
                    if (targetPoster instanceof AmbientPoster) {
                        maybeFollowCardAmbient(targetPoster);
                    }
                }
            }
        }
        return true;
    }

    private void resumeVisibleMissingPosters(View rootView) {
        if (rootView == null) return;
        if (navigationBusy) {
            backfillState.markViewportChanged();
            viewportPostersDeferred = true;
            return;
        }
        if (rootView == curatedHost || rootView == retainedRoot) {
            cancelPosterBackfill(false);
            final int serial = backfillSerial;
            collectVisibleRegisteredShelfPosters();
            if (rootView == retainedRoot) {
                collectVisibleLibraryGridPosters();
            }
            if (!backfillQueue.isEmpty()) {
                pumpBackfillQueue(serial, false);
            }
            return;
        }
        for (int i = 0; i < registeredShelves.size(); i++) {
            RegisteredShelf shelf = registeredShelves.get(i);
            if (shelf != null && shelf.strip == rootView) {
                int serial = backfillSerial;
                if (shelf.viewport != null && shelf.viewport.getWidth() > 0) {
                    int sx = shelf.viewport.getScrollX();
                    int vw = shelf.viewport.getWidth();
                    if (shelf.layoutDirty || shelf.range[0] == Integer.MIN_VALUE) {
                        int[] computed =
                                computeStripVisibleRange(
                                        shelf.strip,
                                        sx - shelf.overscanPx,
                                        sx + vw + shelf.overscanPx);
                        shelf.range[0] = computed[0];
                        shelf.range[1] = computed[1];
                        shelf.layoutDirty = false;
                    }
                    if (shelf.range[0] >= 0 && shelf.range[1] >= shelf.range[0]) {
                        enqueueShelfRange(shelf.strip, shelf.range[0], shelf.range[1]);
                    }
                } else {
                    enqueueShelfRange(shelf.strip, 0, shelf.strip.getChildCount() - 1);
                }
                if (!backfillQueue.isEmpty() && pendingBackfill == null) {
                    pumpBackfillQueue(serial, false);
                }
                return;
            }
        }
        android.graphics.Rect vis = new android.graphics.Rect();
        resumeVisibleMissingPostersWalk(rootView, vis);
    }

    private void resumeVisibleMissingPostersWalk(View view, android.graphics.Rect vis) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;
        if (view instanceof ImageView) {
            if (view instanceof AmbientPoster && ((AmbientPoster) view).curatedItem != null) {
                AmbientPoster poster = (AmbientPoster) view;
                if (poster.needsCuratedArt() && view.getGlobalVisibleRect(vis))
                    poster.requestCuratedArt();
                return;
            }
            if (((ImageView) view).getDrawable() == null
                    && view.getTag() instanceof String
                    && view.getGlobalVisibleRect(vis)) {
                a.poster((String) view.getTag(), (ImageView) view);
            }
            return;
        }
        if (view instanceof android.view.ViewGroup) {
            if (!view.getGlobalVisibleRect(vis)) return;
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                resumeVisibleMissingPostersWalk(group.getChildAt(i), vis);
            }
        }
    }

    void resumeMissingPosters(View view) {
        if (view instanceof ImageView
                && ((ImageView) view).getDrawable() == null
                && view.getTag() instanceof String) {
            a.poster((String) view.getTag(), (ImageView) view);
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++)
                resumeMissingPosters(group.getChildAt(i));
        }
    }

    private static void commitLoadingSite(MainActivity a, String siteKey) {
        if (a == null || a.prefs == null) return;
        a.prefs.edit().putString(Prefs.LOADING_SITE, siteKey == null ? "" : siteKey).commit();
    }

    void loadHome() {
        if (busy) return;
        final Cms.Site reqSite = site;
        if (reqSite == null) return;
        busy = true;
        if (panSearchWorkbench != null) panSearchWorkbench.setVisibility(View.GONE);
        status.setVisibility(View.VISIBLE);
        status.setText("正在整理片单…");
        more.setVisibility(View.GONE);
        final int reqGeneration = ticket;
        final int token = ++request;
        a.loadingGuard.claim(reqSite.key, reqGeneration, token);
        if (a.prefs != null) {
            a.prefs.edit().putString(Prefs.LOADING_SITE, site.key == null ? "" : site.key).apply();
        }
        final java.util.concurrent.atomic.AtomicBoolean settled =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<Thread> workerThread =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>>
                submittedFuture = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<?>>
                wedgeCheckRef = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.ScheduledFuture<?> watchdog =
                LIBRARY_WATCHDOG.schedule(
                        () -> {
                            if (!settled.compareAndSet(false, true)) return;
                            java.util.concurrent.Future<?> pending = submittedFuture.get();
                            if (pending != null) pending.cancel(true);
                            final Thread timedOutWorker = workerThread.get();
                            if (timedOutWorker != null) {
                                wedgeCheckRef.set(
                                        LIBRARY_WATCHDOG.schedule(
                                                () -> {
                                                    if (workerThread.get() == timedOutWorker) {
                                                        SourceGate.markWedged(timedOutWorker);
                                                    }
                                                },
                                                400L,
                                                java.util.concurrent.TimeUnit.MILLISECONDS));
                            }
                            AppLog.w(
                                    "HomeScreen",
                                    "loadHome watchdog timed out for " + reqSite.key,
                                    null);
                            a.ui.post(
                                    () -> {
                                        if (a.loadingGuard.releaseIfOwner(
                                                reqSite.key, reqGeneration, token)) {
                                            a.prefs
                                                    .edit()
                                                    .putString(Prefs.LOADING_SITE, "")
                                                    .apply();
                                        }
                                        if (!active() || token != request || reqSite != site)
                                            return;
                                        busy = false;
                                        status.setVisibility(View.VISIBLE);
                                        status.setText("线路响应超时，请重试或切换其他线路");
                                        more.setText("重新加载");
                                        more.setVisibility(View.VISIBLE);
                                        wireNavigation();
                                        if (pendingSwitchAnchor != null
                                                && pendingSwitchAnchor.canApplyFocus(
                                                        ticket,
                                                        sourceSwitchSerial,
                                                        site == null ? "" : site.key,
                                                        hasModalDialogOpen())) {
                                            alignSwitchAnchorIfActive(true);
                                        } else if (source != null
                                                && source.isShown()
                                                && (pendingSwitchAnchor == null
                                                        || !pendingSwitchAnchor.userMovedFocus)) {
                                            source.requestFocus();
                                        }
                                    });
                        },
                        LIBRARY_HOME_BUDGET_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
        replaceLoadWatchdog(watchdog);
        java.util.concurrent.Future<?> future =
                a.submitPage(
                        () -> {
                            workerThread.set(Thread.currentThread());
                            RequestScope.configureSearchBudget(LIBRARY_HOME_BUDGET_MS, true);
                            if (a.loadingGuard.isOwner(reqSite.key, reqGeneration, token)) {
                                commitLoadingSite(a, reqSite.key);
                            }
                            try {
                                SourceEngine engine = libraryEngine(reqSite);
                                String raw = libraryHome(engine);
                                RequestScope.checkCurrent();
                                List<Cms.Category> categories = Cms.categories(raw);
                                Cms.Listing list = parseHomeListing(raw);
                                clean(list.videos);
                                if (list.videos.isEmpty()
                                        && !categories.isEmpty()
                                        && !SourceController.isConfigOrNetdiskSite(reqSite)) {
                                    Snapshot navigation =
                                            new Snapshot(new ArrayList<>(), categories, "", 1);
                                    navigation.filterSchema = raw;
                                    navigation.recommendationsPending = true;
                                    a.ui.post(
                                            () -> {
                                                if (!active()
                                                        || token != request
                                                        || reqSite != site
                                                        || settled.get()) return;
                                                snapshot = navigation;
                                                renderSnapshot();
                                                status.setText("正在读取推荐…");
                                            });
                                }
                                if (list.videos.isEmpty()
                                        && (categories.isEmpty()
                                                || RequestScope.remainingBudgetMs() > 5_000L)) {
                                    long outerDeadlineMs = RequestScope.remainingBudgetMs();
                                    long probeStartMs = android.os.SystemClock.elapsedRealtime();
                                    if (!categories.isEmpty() && outerDeadlineMs < Long.MAX_VALUE) {
                                        RequestScope.configureSearchBudget(
                                                Math.min(
                                                        LIBRARY_HOME_VIDEOS_PROBE_MS,
                                                        Math.max(1_500L, outerDeadlineMs - 4_500L)),
                                                true);
                                    }
                                    try {
                                        traceSourcePhase("recommendations_begin");
                                        list = Cms.listing(engine.homeVideos());
                                        traceSourcePhase("recommendations_ready");
                                        clean(list.videos);
                                    } catch (Throwable ignored) {
                                    } finally {
                                        if (!categories.isEmpty()
                                                && outerDeadlineMs < Long.MAX_VALUE) {
                                            long elapsedProbe =
                                                    Math.max(
                                                            0L,
                                                            android.os.SystemClock.elapsedRealtime()
                                                                    - probeStartMs);
                                            RequestScope.configureSearchBudget(
                                                    Math.max(
                                                            3_000L, outerDeadlineMs - elapsedProbe),
                                                    true);
                                        }
                                    }
                                }
                                RequestScope.checkCurrent();
                                String skip = "";
                                if (list.videos.isEmpty() && !categories.isEmpty()) {
                                    skip = categories.get(0).id;
                                    boolean placeholderCats =
                                            PanSearchSupport.areAllPlaceholderCategories(
                                                    categories);
                                    try {
                                        traceSourcePhase("category_begin");
                                        list = Cms.listing(engine.category(skip, 1));
                                        traceSourcePhase("category_ready");
                                        clean(list.videos);
                                    } catch (Throwable catErr) {
                                        if (!placeholderCats) throw catErr;
                                        list = new Cms.Listing();
                                    }
                                }
                                int resultPages =
                                        skip.isEmpty()
                                                ? list.pageCount
                                                : resolveEffectivePageCount(
                                                        1,
                                                        list.pageCount,
                                                        list.pageCountExplicit,
                                                        list.videos.size(),
                                                        MIN_IMPLICIT_PAGE_PROBE_ITEMS);
                                Snapshot result =
                                        new Snapshot(list.videos, categories, skip, resultPages);
                                RequestScope.checkCurrent();
                                result.filterSchema = raw;
                                if ((!a.reduced
                                                || deferPluginLibrary(
                                                        a.isTvDevice() && !a.privateMode,
                                                        false,
                                                        reqSite))
                                        && (reqSite.api == null
                                                || !reqSite.api.contains("fixture.test"))) {
                                    a.worker.execute(
                                            () -> writeDiskSnapshot(a, reqSite.key, result));
                                }
                                watchdog.cancel(false);
                                if (!settled.compareAndSet(false, true)) return;
                                a.ui.post(
                                        () -> {
                                            if (a.loadingGuard.releaseIfOwner(
                                                    reqSite.key, reqGeneration, token)) {
                                                a.prefs
                                                        .edit()
                                                        .putString(Prefs.LOADING_SITE, "")
                                                        .apply();
                                            }
                                            if (!active() || token != request || reqSite != site)
                                                return;
                                            busy = false;
                                            snapshot = result;
                                            a.homeData.put(reqSite.key, result);
                                            renderSnapshot();
                                        });
                            } catch (Throwable e) {
                                watchdog.cancel(false);
                                if (!settled.compareAndSet(false, true)) return;
                                AppLog.w("HomeScreen", "loadHome failed for " + reqSite.key, e);
                                a.ui.post(
                                        () -> {
                                            if (a.loadingGuard.releaseIfOwner(
                                                    reqSite.key, reqGeneration, token)) {
                                                a.prefs
                                                        .edit()
                                                        .putString(Prefs.LOADING_SITE, "")
                                                        .apply();
                                            }
                                            if (!active() || token != request || reqSite != site)
                                                return;
                                            busy = false;
                                            status.setText(a.message(e));
                                            refreshSubscriptionHeroIfNeeded();
                                            more.setText("重新加载");
                                            more.setVisibility(View.VISIBLE);
                                            wireNavigation();
                                            if (pendingSwitchAnchor != null
                                                    && pendingSwitchAnchor.canApplyFocus(
                                                            ticket,
                                                            sourceSwitchSerial,
                                                            site == null ? "" : site.key,
                                                            hasModalDialogOpen())) {
                                                alignSwitchAnchorIfActive(true);
                                            } else if (source != null
                                                    && source.isShown()
                                                    && (pendingSwitchAnchor == null
                                                            || !pendingSwitchAnchor
                                                                    .userMovedFocus)) {
                                                View curFocus = a.getCurrentFocus();
                                                boolean focusInLibrary =
                                                        curFocus == null
                                                                || curFocus == a.root
                                                                || sourceLibraryHost == null
                                                                || isViewInside(
                                                                        curFocus,
                                                                        sourceLibraryHost);
                                                if (focusInLibrary) {
                                                    source.requestFocus();
                                                }
                                            }
                                        });
                            } finally {
                                watchdog.cancel(false);
                                workerThread.set(null);
                                java.util.concurrent.ScheduledFuture<?> wc =
                                        wedgeCheckRef.getAndSet(null);
                                if (wc != null) wc.cancel(false);
                            }
                        });
        submittedFuture.set(future);
    }

    private static void traceSourcePhase(String phase) {
        if (android.util.Log.isLoggable("MarcoSourceBoot", android.util.Log.DEBUG)) {
            android.util.Log.d("MarcoSourceBoot", phase);
        }
    }

    private SourceEngine libraryEngine(Cms.Site selected) throws Exception {
        traceSourcePhase("engine_begin");
        SourceEngine engine = a.engine(selected);
        traceSourcePhase("engine_ready");
        return engine;
    }

    private String libraryHome(SourceEngine engine) throws Exception {
        traceSourcePhase("home_begin");
        String result = engine.home();
        traceSourcePhase("home_ready");
        return result;
    }

    private static java.io.File snapshotCacheFile(MainActivity a, String siteKey) {
        try {
            java.io.File dir = new java.io.File(a.getCacheDir(), "home_snap_v1");
            if (!dir.exists()) dir.mkdirs();
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest =
                    md.digest(
                            (siteKey == null ? "" : siteKey)
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(32);
            for (int i = 0; i < 16 && i < digest.length; i++) {
                hex.append(String.format(java.util.Locale.US, "%02x", digest[i] & 0xff));
            }
            return new java.io.File(dir, hex + ".json");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeDiskSnapshot(MainActivity a, String siteKey, Snapshot snap) {
        if (a == null || snap == null || (snap.videos.isEmpty() && snap.categories.isEmpty()))
            return;
        java.io.File file = snapshotCacheFile(a, siteKey);
        if (file == null) return;
        try {
            JSONObject root = new JSONObject();
            root.put("skip", snap.skip == null ? "" : snap.skip);
            root.put("pages", snap.pages);
            root.put("filterSchema", snap.filterSchema == null ? "{}" : snap.filterSchema);
            org.json.JSONArray cats = new org.json.JSONArray();
            for (Cms.Category c : snap.categories) {
                JSONObject cj = new JSONObject();
                cj.put("id", c.id);
                cj.put("name", c.name);
                cats.put(cj);
            }
            root.put("categories", cats);
            org.json.JSONArray vids = new org.json.JSONArray();
            int limit = Math.min(40, snap.videos.size());
            for (int i = 0; i < limit; i++) {
                Cms.Video v = snap.videos.get(i);
                JSONObject vj = new JSONObject();
                vj.put("id", v.id == null ? "" : v.id);
                vj.put("title", v.title == null ? "" : v.title);
                vj.put("poster", v.poster == null ? "" : v.poster);
                vj.put("remarks", v.remarks == null ? "" : v.remarks);
                vj.put("year", v.year == null ? "" : v.year);
                vj.put("area", v.area == null ? "" : v.area);
                vj.put("genre", v.genre == null ? "" : v.genre);
                vj.put("actor", v.actor == null ? "" : v.actor);
                vj.put("director", v.director == null ? "" : v.director);
                vj.put("description", v.description == null ? "" : v.description);
                vj.put("tag", v.tag == null ? "" : v.tag);
                vj.put("action", v.action == null ? "" : v.action);
                vj.put("doubanScore", v.doubanScore == null ? "" : v.doubanScore);
                vj.put("doubanId", v.doubanId == null ? "" : v.doubanId);
                vids.put(vj);
            }
            root.put("videos", vids);
            byte[] bytes = root.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
                out.write(bytes);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Snapshot readDiskSnapshot(MainActivity a, String siteKey) {
        java.io.File file = snapshotCacheFile(a, siteKey);
        if (file == null || !file.exists() || file.length() <= 0 || file.length() > 512 * 1024)
            return null;
        // Expire disk snapshot after 3 days
        if (System.currentTimeMillis() - file.lastModified() > 3L * 24 * 3600 * 1000) return null;
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            JSONObject root = new JSONObject(Cms.read(in, 512 * 1024));
            String skip = root.optString("skip", "");
            int pages = Math.max(1, root.optInt("pages", 1));
            List<Cms.Category> categories = new ArrayList<>();
            org.json.JSONArray cats = root.optJSONArray("categories");
            if (cats != null) {
                for (int i = 0; i < cats.length(); i++) {
                    JSONObject cj = cats.optJSONObject(i);
                    if (cj != null) {
                        String id = cj.optString("id", "");
                        String name = cj.optString("name", "");
                        if (!id.isEmpty() && !name.isEmpty()) {
                            categories.add(new Cms.Category(id, name));
                        }
                    }
                }
            }
            List<Cms.Video> videos = new ArrayList<>();
            org.json.JSONArray vids = root.optJSONArray("videos");
            if (vids != null) {
                for (int i = 0; i < vids.length(); i++) {
                    JSONObject vj = vids.optJSONObject(i);
                    if (vj != null) {
                        Cms.Video v = new Cms.Video();
                        v.id = vj.optString("id", "");
                        v.title = vj.optString("title", "");
                        v.poster = vj.optString("poster", "");
                        v.remarks = vj.optString("remarks", "");
                        v.year = vj.optString("year", "");
                        v.area = vj.optString("area", "");
                        v.genre = vj.optString("genre", vj.optString("tag", ""));
                        v.actor = vj.optString("actor", "");
                        v.director = vj.optString("director", "");
                        v.description = vj.optString("description", "");
                        v.tag = vj.optString("tag", "");
                        v.action = vj.optString("action", "");
                        v.doubanScore = vj.optString("doubanScore", "");
                        v.doubanId = vj.optString("doubanId", "");
                        if (!v.id.isEmpty() && !v.title.isEmpty()) {
                            videos.add(v);
                        }
                    }
                }
            }
            if (videos.isEmpty()) return null;
            Snapshot snap = new Snapshot(videos, categories, skip, pages);
            snap.time = file.lastModified();
            snap.filterSchema = root.optString("filterSchema", "{}");
            return snap;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final int MAX_DISK_CATEGORY_FILES = 64;

    static java.io.File categoryCacheFile(
            java.io.File cacheDir, String siteKey, String categoryId) {
        return categoryCacheFile(cacheDir, siteKey, categoryId, true);
    }

    private static java.io.File categoryCacheFile(
            java.io.File cacheDir, String siteKey, String categoryId, boolean createDir) {
        if (cacheDir == null
                || siteKey == null
                || siteKey.isEmpty()
                || categoryId == null
                || categoryId.isEmpty()) {
            return null;
        }
        try {
            java.io.File dir = new java.io.File(cacheDir, "home_snap_v1");
            if (createDir && !dir.exists()) dir.mkdirs();
            return new java.io.File(
                    dir,
                    "cat_" + shortSha256Hex(siteKey) + "_" + shortSha256Hex(categoryId) + ".json");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String shortSha256Hex(String value) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] digest =
                md.digest(
                        (value == null ? "" : value)
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(16);
        for (int i = 0; i < 8 && i < digest.length; i++) {
            hex.append(String.format(java.util.Locale.US, "%02x", digest[i] & 0xff));
        }
        return hex.toString();
    }

    static void writeDiskCategoryCache(
            java.io.File cacheDir, String siteKey, String categoryId, Cms.Listing listing) {
        if (cacheDir == null || listing == null || listing.videos.isEmpty()) return;
        java.io.File file = categoryCacheFile(cacheDir, siteKey, categoryId, true);
        if (file == null) return;
        java.io.File tmp =
                new java.io.File(
                        file.getParentFile(),
                        file.getName()
                                + "."
                                + Thread.currentThread().getId()
                                + "."
                                + System.nanoTime()
                                + ".tmp");
        try {
            JSONObject root = new JSONObject();
            root.put("pageCount", Math.max(1, listing.pageCount));
            root.put("pageCountExplicit", listing.pageCountExplicit);
            root.put("savedAt", System.currentTimeMillis());
            org.json.JSONArray vids = new org.json.JSONArray();
            int limit = Math.min(40, listing.videos.size());
            for (int i = 0; i < limit; i++) {
                Cms.Video v = listing.videos.get(i);
                if (v == null || v.id == null || v.id.isEmpty()) continue;
                JSONObject vj = new JSONObject();
                vj.put("id", v.id);
                vj.put("title", v.title == null ? "" : v.title);
                vj.put("poster", v.poster == null ? "" : v.poster);
                vj.put("remarks", v.remarks == null ? "" : v.remarks);
                vj.put("year", v.year == null ? "" : v.year);
                vj.put("area", v.area == null ? "" : v.area);
                vj.put("genre", v.genre == null ? "" : v.genre);
                vj.put("actor", v.actor == null ? "" : v.actor);
                vj.put("director", v.director == null ? "" : v.director);
                vj.put("description", v.description == null ? "" : v.description);
                vj.put("tag", v.tag == null ? "" : v.tag);
                vj.put("action", v.action == null ? "" : v.action);
                vj.put("doubanScore", v.doubanScore == null ? "" : v.doubanScore);
                vj.put("doubanId", v.doubanId == null ? "" : v.doubanId);
                vids.put(vj);
            }
            if (vids.length() == 0) return;
            root.put("videos", vids);
            byte[] bytes = root.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(bytes);
            }
            if (!tmp.renameTo(file)) {
                if (file.exists()) file.delete();
                if (!tmp.renameTo(file)) {
                    tmp.delete();
                    return;
                }
            }
            pruneDiskCategoryCacheDir(file.getParentFile(), System.currentTimeMillis());
        } catch (Throwable ignored) {
            try {
                tmp.delete();
            } catch (Throwable ignoredDel) {
            }
        }
    }

    private static void pruneDiskCategoryCacheDir(java.io.File dir, long nowMs) {
        if (dir == null || !dir.isDirectory()) return;
        java.io.File[] all = dir.listFiles();
        if (all == null || all.length == 0) return;
        List<java.io.File> catFiles = new ArrayList<>();
        for (java.io.File f : all) {
            if (f == null || !f.isFile()) continue;
            String name = f.getName();
            if (name.startsWith("cat_") && name.endsWith(".tmp")) {
                if (nowMs - f.lastModified() > 5L * 60L * 1000L) f.delete();
            } else if (name.startsWith("cat_") && name.endsWith(".json")) {
                if (nowMs - f.lastModified() > CATEGORY_DISK_CACHE_MAX_AGE_MS) {
                    f.delete();
                } else {
                    catFiles.add(f);
                }
            }
        }
        if (catFiles.size() <= MAX_DISK_CATEGORY_FILES) return;
        java.util.Collections.sort(
                catFiles,
                (aFile, bFile) -> Long.compare(aFile.lastModified(), bFile.lastModified()));
        int toRemove = catFiles.size() - MAX_DISK_CATEGORY_FILES;
        for (int i = 0; i < toRemove; i++) {
            catFiles.get(i).delete();
        }
    }

    static DiskCategoryEntry readDiskCategoryCache(
            java.io.File cacheDir, String siteKey, String categoryId, long nowMs) {
        java.io.File file = categoryCacheFile(cacheDir, siteKey, categoryId, false);
        if (file == null || !file.exists() || file.length() <= 0 || file.length() > 256 * 1024) {
            return null;
        }
        long fileMod = file.lastModified();
        if (fileMod > 0L && nowMs - fileMod > CATEGORY_DISK_CACHE_MAX_AGE_MS) {
            try {
                file.delete();
            } catch (Throwable ignored) {
            }
            return null;
        }
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            JSONObject root = new JSONObject(Cms.read(in, 256 * 1024));
            long savedAt = root.optLong("savedAt", fileMod);
            if (savedAt > 0L && nowMs - savedAt > CATEGORY_DISK_CACHE_MAX_AGE_MS) {
                try {
                    file.delete();
                } catch (Throwable ignored) {
                }
                return null;
            }
            org.json.JSONArray vids = root.optJSONArray("videos");
            if (vids == null || vids.length() == 0) return null;
            Cms.Listing listing = new Cms.Listing();
            listing.pageCount = Math.max(1, root.optInt("pageCount", 1));
            listing.pageCountExplicit = root.optBoolean("pageCountExplicit", false);
            for (int i = 0; i < vids.length(); i++) {
                JSONObject vj = vids.optJSONObject(i);
                if (vj == null) continue;
                Cms.Video v = new Cms.Video();
                v.id = vj.optString("id", "");
                v.title = vj.optString("title", "");
                v.poster = vj.optString("poster", "");
                v.remarks = vj.optString("remarks", "");
                v.year = vj.optString("year", "");
                v.area = vj.optString("area", "");
                v.genre = vj.optString("genre", vj.optString("tag", ""));
                v.actor = vj.optString("actor", "");
                v.director = vj.optString("director", "");
                v.description = vj.optString("description", "");
                v.tag = vj.optString("tag", "");
                v.action = vj.optString("action", "");
                v.doubanScore = vj.optString("doubanScore", "");
                v.doubanId = vj.optString("doubanId", "");
                if (!v.id.isEmpty() && !v.title.isEmpty()) {
                    listing.videos.add(v);
                }
            }
            if (listing.videos.isEmpty()) return null;
            return new DiskCategoryEntry(listing, savedAt > 0L ? savedAt : nowMs);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isPriorityLibraryCategoryName(String name) {
        if (name == null || name.isEmpty()) return false;
        return name.contains("电影")
                || name.contains("剧集")
                || name.contains("电视剧")
                || name.contains("连续剧")
                || name.contains("美剧")
                || name.contains("韩剧")
                || name.contains("日剧")
                || name.contains("国剧")
                || name.contains("动漫")
                || name.contains("番剧")
                || name.contains("综艺")
                || name.contains("短剧");
    }

    /**
     * Pure-JVM background prefetch planner for TV library categories: prioritizes adjacent tabs
     * around the active tab and high-frequency movie/drama/anime/variety categories so switching
     * tabs hits RAM immediately (0 ms network wait) without flooding spiders.
     */
    static List<String> selectCategoryPrefetchOrder(
            List<Cms.Category> categories,
            String activeCategory,
            Set<String> freshIds,
            Set<String> failedIds,
            int limit) {
        List<String> out = new ArrayList<>();
        if (categories == null || categories.isEmpty() || limit <= 0) return out;
        String activeId = activeCategory == null ? "" : activeCategory;
        int activeIdx = -1;
        if (!activeId.isEmpty()) {
            for (int i = 0; i < categories.size(); i++) {
                Cms.Category c = categories.get(i);
                if (c != null && activeId.equals(c.id)) {
                    activeIdx = i;
                    break;
                }
            }
        }
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        int[] neighborIndices =
                activeIdx < 0
                        ? new int[] {0, 1, 2}
                        : new int[] {activeIdx + 1, activeIdx - 1, activeIdx + 2};
        for (int idx : neighborIndices) {
            if (idx < 0 || idx >= categories.size()) continue;
            addPrefetchCandidate(
                    categories.get(idx), activeId, freshIds, failedIds, seen, out, limit);
            if (out.size() >= limit) return out;
        }
        for (int i = 0; i < categories.size() && out.size() < limit; i++) {
            Cms.Category c = categories.get(i);
            if (c != null && isPriorityLibraryCategoryName(c.name)) {
                addPrefetchCandidate(c, activeId, freshIds, failedIds, seen, out, limit);
            }
        }
        for (int i = 0; i < categories.size() && out.size() < limit; i++) {
            addPrefetchCandidate(
                    categories.get(i), activeId, freshIds, failedIds, seen, out, limit);
        }
        return out;
    }

    private static void addPrefetchCandidate(
            Cms.Category c,
            String activeId,
            Set<String> freshIds,
            Set<String> failedIds,
            Set<String> seen,
            List<String> out,
            int limit) {
        if (c == null || c.id == null || c.id.isEmpty() || out.size() >= limit) return;
        if (c.id.equals(activeId)) return;
        if (freshIds != null && freshIds.contains(c.id)) return;
        if (failedIds != null && failedIds.contains(c.id)) return;
        if (seen.add(c.id)) out.add(c.id);
    }

    static boolean sameListingContent(Cms.Listing left, Cms.Listing right) {
        if (left == right) return true;
        if (left == null || right == null) return false;
        if (left.videos.size() != right.videos.size()) return false;
        int n = Math.min(left.videos.size(), 40);
        for (int i = 0; i < n; i++) {
            Cms.Video a = left.videos.get(i);
            Cms.Video b = right.videos.get(i);
            if (a == b) continue;
            if (a == null || b == null) return false;
            if (!Objects.equals(a.id, b.id)
                    || !Objects.equals(a.title, b.title)
                    || !Objects.equals(a.poster, b.poster)
                    || !Objects.equals(a.remarks, b.remarks)
                    || !Objects.equals(a.doubanScore, b.doubanScore)) {
                return false;
            }
        }
        return true;
    }

    static int remainingCategoryPrefetchBudget(int usedCount) {
        return Math.max(0, CATEGORY_PREFETCH_BUDGET_PER_SITE - Math.max(0, usedCount));
    }

    private boolean canPrefetchSourceLibraryCategories() {
        return active()
                && a.isTvDevice()
                && !a.privateMode
                && a.foreground
                && site != null
                && snapshot != null
                && state != null
                && !snapshot.categories.isEmpty()
                && isSourceLibrarySectionVisible()
                && (libraryAction == null || libraryAction.getVisibility() != View.VISIBLE)
                && !site.key.equals(a.crashRecoveredDeferredSite)
                && !SourceController.isConfigOrNetdiskSite(site)
                && (site.api == null || !site.api.contains("fixture.test"));
    }

    private void cancelPrefetchFlight(CategoryPrefetchFlight flight, boolean markWedgedIfStuck) {
        if (flight == null) return;
        flight.cancelled = true;
        if (activeCategoryPrefetch == flight) {
            activeCategoryPrefetch = null;
        }
        java.util.concurrent.ScheduledFuture<?> wd = flight.watchdog;
        flight.watchdog = null;
        if (wd != null) wd.cancel(false);
        java.util.concurrent.Future<?> f = flight.future;
        if (f != null && !f.isDone()) f.cancel(true);
        flight.done.countDown();
        if (markWedgedIfStuck) {
            final Thread stuckWorker = flight.workerThread;
            if (stuckWorker != null) {
                flight.wedgeCheck =
                        LIBRARY_WATCHDOG.schedule(
                                () -> {
                                    if (flight.workerThread == stuckWorker) {
                                        SourceGate.markWedged(stuckWorker);
                                    }
                                },
                                400L,
                                java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
    }

    private void cancelCategoryPrefetch(String keepCategoryId) {
        if (pendingCategoryPrefetch != null) {
            a.ui.removeCallbacks(pendingCategoryPrefetch);
            pendingCategoryPrefetch = null;
        }
        if (keepCategoryId == null || keepCategoryId.isEmpty()) {
            ImageLoader.cancelScope(a, categoryPrefetchImageScope);
            categoryPrefetchImageScope = ImageLoader.newScope();
        }
        CategoryPrefetchFlight flight = activeCategoryPrefetch;
        if (flight != null) {
            if (keepCategoryId != null
                    && !keepCategoryId.isEmpty()
                    && site != null
                    && site.key.equals(flight.siteKey)
                    && keepCategoryId.equals(flight.categoryId)) {
                return;
            }
            cancelPrefetchFlight(flight, true);
        }
    }

    private void hydrateCategoryDiskCachesAsync() {
        if (!active()
                || a.privateMode
                || site == null
                || snapshot == null
                || state == null
                || snapshot.categories.isEmpty()
                || SourceController.isConfigOrNetdiskSite(site)) {
            return;
        }
        final Cms.Site reqSite = site;
        final State reqState = state;
        final int reqTicket = ticket;
        final int reqCacheEpoch = categoryCacheEpoch;
        final java.io.File cacheDir = a.getCacheDir();
        final List<String> candidates = new ArrayList<>();
        final Set<String> seen = new java.util.LinkedHashSet<>();
        int maxScan = Math.min(8, snapshot.categories.size());
        for (int i = 0; i < maxScan; i++) {
            Cms.Category c = snapshot.categories.get(i);
            if (c != null && !c.id.isEmpty() && !reqState.categoryCache.containsKey(c.id)) {
                if (seen.add(c.id)) candidates.add(c.id);
            }
        }
        for (Cms.Category c : snapshot.categories) {
            if (candidates.size() >= 10) break;
            if (c != null
                    && !c.id.isEmpty()
                    && isPriorityLibraryCategoryName(c.name)
                    && !reqState.categoryCache.containsKey(c.id)) {
                if (seen.add(c.id)) candidates.add(c.id);
            }
        }
        if (candidates.isEmpty()) return;
        final int cardWPx = a.dp(Math.max(48, posterWidth));
        final int cardHPx = a.dp(Math.max(48, posterWidth) * 1.5f);
        try {
            RequestScope.submit(
                    a.worker,
                    () -> {
                        long now = System.currentTimeMillis();
                        final Map<String, DiskCategoryEntry> loaded = new LinkedHashMap<>();
                        for (String catId : candidates) {
                            if (reqTicket != ticket || a.isFinishing()) return;
                            DiskCategoryEntry entry =
                                    readDiskCategoryCache(cacheDir, reqSite.key, catId, now);
                            if (entry != null && !entry.listing.videos.isEmpty()) {
                                loaded.put(catId, entry);
                            }
                        }
                        if (loaded.isEmpty()) return;
                        a.ui.post(
                                () -> {
                                    if (!active()
                                            || reqTicket != ticket
                                            || reqCacheEpoch != categoryCacheEpoch
                                            || reqSite != site
                                            || reqState != state) {
                                        return;
                                    }
                                    int warmedCats = 0;
                                    for (Map.Entry<String, DiskCategoryEntry> e :
                                            loaded.entrySet()) {
                                        if (!state.categoryCache.containsKey(e.getKey())) {
                                            state.categoryCache.put(
                                                    e.getKey(), e.getValue().listing);
                                            state.categoryCacheTimes.put(
                                                    e.getKey(), e.getValue().savedAtMs);
                                            if (a.isTvDevice()
                                                    && !a.isLowRamTv()
                                                    && warmedCats < 2) {
                                                warmedCats++;
                                                List<Cms.Video> vids = e.getValue().listing.videos;
                                                int n = Math.min(COLUMNS, vids.size());
                                                for (int i = 0; i < n; i++) {
                                                    ImageLoader.preloadDiskCachedPoster(
                                                            a,
                                                            vids.get(i).poster,
                                                            cardWPx,
                                                            cardHPx);
                                                }
                                            }
                                        }
                                    }
                                });
                    });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void scheduleCategoryPrefetch(long delayMs) {
        if (!canPrefetchSourceLibraryCategories()) {
            return;
        }
        if (pendingCategoryPrefetch != null) {
            a.ui.removeCallbacks(pendingCategoryPrefetch);
            pendingCategoryPrefetch = null;
        }
        final int scheduledTicket = ticket;
        final Cms.Site scheduledSite = site;
        final State scheduledState = state;
        final Runnable task =
                new Runnable() {
                    private int deferCount;

                    @Override
                    public void run() {
                        if (pendingCategoryPrefetch == this) pendingCategoryPrefetch = null;
                        if (!canPrefetchSourceLibraryCategories()
                                || scheduledTicket != ticket
                                || scheduledSite != site
                                || scheduledState != state) {
                            return;
                        }
                        if (busy
                                || navigationBusy
                                || hasModalDialogOpen()
                                || activeCategoryPrefetch != null) {
                            if (deferCount++ < 12) {
                                pendingCategoryPrefetch = this;
                                a.ui.postDelayed(this, 900L);
                            }
                            return;
                        }
                        startNextCategoryPrefetch();
                    }
                };
        pendingCategoryPrefetch = task;
        a.ui.postDelayed(task, Math.max(0L, delayMs));
    }

    private void startNextCategoryPrefetch() {
        if (!canPrefetchSourceLibraryCategories()
                || busy
                || navigationBusy
                || hasModalDialogOpen()
                || activeCategoryPrefetch != null) {
            return;
        }
        long now = System.currentTimeMillis();
        String nextCatId = null;
        boolean isSwrRevalidate = false;
        while (!pendingSwrRevalidateCategories.isEmpty()) {
            String swr = pendingSwrRevalidateCategories.pollFirst();
            if (swr == null || swr.isEmpty() || categoryPrefetchFailed.contains(swr)) continue;
            Long ts = state.categoryCacheTimes.get(swr);
            if (ts == null || now - ts >= CATEGORY_PREFETCH_FRESH_MS) {
                nextCatId = swr;
                isSwrRevalidate = true;
                break;
            }
        }
        if (nextCatId == null) {
            int remainingBudget = remainingCategoryPrefetchBudget(categoryPrefetchedIds.size());
            if (remainingBudget <= 0) return;
            Set<String> freshIds = new HashSet<>();
            for (Map.Entry<String, Cms.Listing> e : state.categoryCache.entrySet()) {
                Long ts = state.categoryCacheTimes.get(e.getKey());
                if (e.getValue() != null
                        && !e.getValue().videos.isEmpty()
                        && ts != null
                        && now - ts < CATEGORY_PREFETCH_FRESH_MS) {
                    freshIds.add(e.getKey());
                }
            }
            List<String> order =
                    selectCategoryPrefetchOrder(
                            snapshot.categories,
                            state.category,
                            freshIds,
                            categoryPrefetchFailed,
                            remainingBudget);
            if (order.isEmpty()) return;
            nextCatId = order.get(0);
        }
        final String targetCatId = nextCatId;
        final boolean swrMode = isSwrRevalidate;
        final Cms.Site reqSite = site;
        final State reqState = state;
        final int reqTicket = ticket;
        final int reqImageScope = categoryPrefetchImageScope;
        final java.io.File cacheDir = a.getCacheDir();
        final CategoryPrefetchFlight flight = new CategoryPrefetchFlight(reqSite.key, targetCatId);
        activeCategoryPrefetch = flight;
        final int cardWPx = a.dp(Math.max(48, posterWidth));
        final int cardHPx = a.dp(Math.max(48, posterWidth) * 1.5f);
        flight.watchdog =
                LIBRARY_WATCHDOG.schedule(
                        () -> {
                            flight.failed = true;
                            cancelPrefetchFlight(flight, true);
                        },
                        10_000L,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            flight.future =
                    RequestScope.submit(
                            a.worker,
                            () -> {
                                flight.started = true;
                                flight.workerThread = Thread.currentThread();
                                RequestScope.configureSearchBudget(10_000L, true);
                                try {
                                    if (flight.cancelled
                                            || reqTicket != ticket
                                            || a.isFinishing()) {
                                        return;
                                    }
                                    SourceEngine engine = a.engine(reqSite);
                                    RequestScope.checkCurrent();
                                    String raw = engine.categoryPrefetch(targetCatId, 1);
                                    RequestScope.checkCurrent();
                                    Cms.Listing list = Cms.listing(raw);
                                    clean(list.videos);
                                    if (shouldRetrySilentEmptyCategory(
                                            true,
                                            false,
                                            list.videos.size(),
                                            RequestScope.remainingBudgetMs())) {
                                        Thread.sleep(220L);
                                        RequestScope.checkCurrent();
                                        Cms.Listing retryList =
                                                Cms.listing(
                                                        engine.categoryPrefetch(targetCatId, 1));
                                        clean(retryList.videos);
                                        if (!retryList.videos.isEmpty()) list = retryList;
                                    }
                                    if (list.videos.isEmpty()) {
                                        flight.failed = true;
                                        return;
                                    }
                                    list.pageCount =
                                            resolveEffectivePageCount(
                                                    1,
                                                    list.pageCount,
                                                    list.pageCountExplicit,
                                                    list.videos.size(),
                                                    MIN_IMPLICIT_PAGE_PROBE_ITEMS);
                                    if (!a.privateMode && !flight.cancelled) {
                                        writeDiskCategoryCache(
                                                cacheDir, reqSite.key, targetCatId, list);
                                    }
                                    flight.listing = list;
                                } catch (Throwable ignored) {
                                    flight.failed = true;
                                } finally {
                                    flight.workerThread = null;
                                    java.util.concurrent.ScheduledFuture<?> wd = flight.watchdog;
                                    flight.watchdog = null;
                                    if (wd != null) wd.cancel(false);
                                    java.util.concurrent.ScheduledFuture<?> wc = flight.wedgeCheck;
                                    flight.wedgeCheck = null;
                                    if (wc != null) wc.cancel(false);
                                    flight.done.countDown();
                                    a.ui.post(
                                            () -> {
                                                if (activeCategoryPrefetch == flight) {
                                                    activeCategoryPrefetch = null;
                                                }
                                                if (!active()
                                                        || reqTicket != ticket
                                                        || reqSite != site
                                                        || reqState != state) {
                                                    return;
                                                }
                                                if (flight.listing != null
                                                        && !flight.listing.videos.isEmpty()) {
                                                    if (!swrMode) {
                                                        categoryPrefetchedIds.add(targetCatId);
                                                    }
                                                    Cms.Listing previous =
                                                            state.categoryCache.get(targetCatId);
                                                    state.categoryCache.put(
                                                            targetCatId, flight.listing);
                                                    state.categoryCacheTimes.put(
                                                            targetCatId,
                                                            System.currentTimeMillis());
                                                    if (a.isTvDevice()
                                                            && !a.isLowRamTv()
                                                            && a.foreground
                                                            && !busy
                                                            && !navigationBusy
                                                            && reqImageScope
                                                                    == categoryPrefetchImageScope) {
                                                        int warmCount =
                                                                Math.min(
                                                                        COLUMNS,
                                                                        flight.listing.videos
                                                                                .size());
                                                        for (int i = 0; i < warmCount; i++) {
                                                            ImageLoader.loadPosterBitmap(
                                                                    a,
                                                                    flight.listing.videos.get(i)
                                                                            .poster,
                                                                    cardWPx,
                                                                    cardHPx,
                                                                    reqTicket,
                                                                    reqImageScope,
                                                                    null,
                                                                    bmp -> {});
                                                        }
                                                    }
                                                    if (swrMode
                                                            && targetCatId.equals(state.category)
                                                            && state.selectedFilters.isEmpty()
                                                            && state.page == 1
                                                            && state.windowStart == 0
                                                            && !busy
                                                            && !navigationBusy
                                                            && focusedLibraryRowIndex() < 0
                                                            && !sameListingContent(
                                                                    previous, flight.listing)) {
                                                        state.videos.clear();
                                                        state.videos.addAll(flight.listing.videos);
                                                        state.pages =
                                                                Math.max(
                                                                        1,
                                                                        flight.listing.pageCount);
                                                        state.ready = true;
                                                        drawGrid(false);
                                                    }
                                                } else if (flight.failed && !flight.cancelled) {
                                                    categoryPrefetchFailed.add(targetCatId);
                                                }
                                                if (!flight.cancelled
                                                        && !busy
                                                        && canPrefetchSourceLibraryCategories()) {
                                                    scheduleCategoryPrefetch(450L);
                                                }
                                            });
                                }
                            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            cancelPrefetchFlight(flight, false);
        }
    }

    boolean closeHomeModules() {
        return homeModules != null && homeModules.close();
    }

    View modulePoster(Cms.Video video, int index) {
        return card(video, index, true);
    }

    private void openCuratedCard(Cms.Video item) {
        TvEpisodeFirstPaint.fromClick(
                () -> {
                    ImmersivePoster.ArtworkBundle art =
                            ImmersivePoster.primePendingDetailArtwork(a, item);
                    TvDetailHost.openCurated(
                            a,
                            item,
                            art != null ? art.backdropUrl : null,
                            art != null ? art.logoUrl : null);
                });
    }

    private void openHeroCard(Cms.Video item) {
        if (item == null) return;
        if (activeHeroFromSubscription
                && site != null
                && item.id != null
                && !item.id.trim().isEmpty()) {
            TvEpisodeFirstPaint.fromClick(
                    () -> {
                        ImmersivePoster.primePendingDetailArtwork(a, item);
                        a.openListing(site, item);
                    });
            return;
        }
        openCuratedCard(item);
    }

    private String heroEyebrowForItem(Cms.Video item) {
        if (activeHeroFromSubscription) {
            return buildSubscriptionHeroEyebrow(site, item);
        }
        return TvCuratedHome.heroEyebrowFor(item);
    }

    static boolean shouldAutoLoadSourceForSubscriptionHero(
            boolean tvDevice, boolean privateMode, boolean showHero, int posterSource) {
        return tvDevice
                && !privateMode
                && showHero
                && TvHomeSections.normalizePosterSource(posterSource)
                        == TvHomeSections.POSTER_SOURCE_SUBSCRIPTION;
    }

    static String buildSubscriptionHeroEyebrow(Cms.Site site, Cms.Video item) {
        String siteName =
                site != null && site.name != null && !site.name.trim().isEmpty()
                        ? site.name.trim()
                        : "当前订阅源";
        StringBuilder sb = new StringBuilder("订阅源推荐 · ").append(siteName);
        if (item != null && item.remarks != null) {
            String rem = item.remarks.trim();
            if (!rem.isEmpty() && rem.length() <= 18) {
                sb.append(" · ").append(rem);
            }
        }
        return sb.toString();
    }

    static List<Cms.Video> selectSubscriptionHero(
            List<Cms.Video> primaryVideos,
            List<Cms.Video> fallbackVideos,
            boolean greenMode,
            int limit) {
        int cap = Math.max(1, limit);
        List<Cms.Video> result = new ArrayList<>(cap);
        Set<String> seen = new java.util.LinkedHashSet<>();
        appendSubscriptionHeroPass(result, seen, primaryVideos, greenMode, true, cap);
        appendSubscriptionHeroPass(result, seen, fallbackVideos, greenMode, true, cap);
        if (result.size() < cap) {
            appendSubscriptionHeroPass(result, seen, primaryVideos, greenMode, false, cap);
            appendSubscriptionHeroPass(result, seen, fallbackVideos, greenMode, false, cap);
        }
        return result;
    }

    private static void appendSubscriptionHeroPass(
            List<Cms.Video> out,
            Set<String> seenKeys,
            List<Cms.Video> source,
            boolean greenMode,
            boolean requirePoster,
            int limit) {
        if (source == null || out.size() >= limit) return;
        for (Cms.Video item : source) {
            if (item == null || item.title == null || item.title.trim().isEmpty()) continue;
            if (item.action != null && !item.action.trim().isEmpty()) continue;
            if (greenMode
                    && TvHomeRecommendationPolicy.assess(item.title, item.genre, item.description)
                            == TvHomeRecommendationPolicy.Assessment.RISK) {
                continue;
            }
            boolean hasPoster = item.poster != null && !item.poster.trim().isEmpty();
            if (requirePoster && !hasPoster) continue;
            String key = TvCuratedHome.normalizeTitleForMatch(item.title);
            if (key.isEmpty()) key = item.title.trim();
            if (seenKeys.add(key)) {
                out.add(item);
                if (out.size() >= limit) return;
            }
        }
    }

    private List<Cms.Video> filterSubscriptionHeroCandidates(List<Cms.Video> raw) {
        if (raw == null || raw.isEmpty()) return java.util.Collections.emptyList();
        List<Cms.Video> filtered = new ArrayList<>(raw.size());
        for (Cms.Video v : raw) {
            if (v == null) continue;
            if (SourceController.isConfigOrNetdiskActionCard(site, v)) continue;
            filtered.add(v);
        }
        return filtered;
    }

    private List<Cms.Video> selectCurrentSubscriptionHero() {
        List<Cms.Video> snapList =
                snapshot != null ? filterSubscriptionHeroCandidates(snapshot.videos) : null;
        List<Cms.Video> stateList =
                state != null ? filterSubscriptionHeroCandidates(state.videos) : null;
        return selectSubscriptionHero(
                snapList, stateList, greenHomeRecommendations(), TARGET_CURATED_HERO_COUNT);
    }

    private static String buildSubscriptionHeroSignature(
            Cms.Site site, List<Cms.Video> items, boolean hasSnapshot, boolean isLoading) {
        StringBuilder sb = new StringBuilder();
        sb.append(site != null && site.key != null ? site.key : "")
                .append('|')
                .append(hasSnapshot ? '1' : '0')
                .append(isLoading ? '1' : '0')
                .append('|');
        if (items != null) {
            for (Cms.Video v : items) {
                if (v == null) continue;
                sb.append(v.id == null ? "" : v.id)
                        .append(':')
                        .append(v.title == null ? "" : v.title)
                        .append(':')
                        .append(v.poster == null ? "" : v.poster)
                        .append(';');
            }
        }
        return sb.toString();
    }

    private void refreshSubscriptionHeroIfNeeded() {
        if (!active()
                || !a.isTvDevice()
                || a.privateMode
                || curatedHost == null
                || curatedCatalog == null
                || !TvHomeSections.isSubscriptionPosterSource(a)
                || !TvHomeSections.isVisible(a, TvHomeSections.ID_HERO)) {
            return;
        }
        List<Cms.Video> nextHero = selectCurrentSubscriptionHero();
        String nextSig = buildSubscriptionHeroSignature(site, nextHero, snapshot != null, busy);
        if (Objects.equals(nextSig, lastSubscriptionHeroSig)) return;
        View curF = a.getCurrentFocus();
        String restoreTag =
                (curF != null
                                && curF.getTag() instanceof String
                                && ((String) curF.getTag()).startsWith("home-curated-"))
                        ? (String) curF.getTag()
                        : null;
        renderCuratedSection(curatedCatalog);
        wireNavigation();
        if (restoreTag != null && curatedHost != null) {
            View match = curatedHost.findViewWithTag(restoreTag);
            if (match != null && match.isShown()) {
                match.requestFocus();
            } else {
                View fallback = firstVisibleCuratedFocusTarget();
                if (fallback != null && fallback.isShown()) {
                    fallback.requestFocus();
                }
            }
        }
    }

    int moduleColumns() {
        return COLUMNS;
    }

    void refreshModuleNavigation() {
        wireNavigation();
    }

    private void renderCuratedSection(final TvCuratedHome.Catalog catalog) {
        if (curatedHost == null || catalog == null) return;
        cancelPosterBackfill();
        registeredShelves.clear();
        cancelHeroPreview();
        cancelHeroTextAnimations();
        pendingColdMovieShelf = null;
        curatedHost.removeAllViews();
        curatedHeroBtn = null;
        curatedHeroHeightPx = 0;
        heroEyebrowView = null;
        heroArtisticTitle = null;
        heroMetaRow = null;
        heroMetaTv = null;
        heroScorePill = null;
        heroDescTv = null;
        heroDotsRow = null;
        heroSwipeHint = null;
        heroSyncLeftEdge = null;
        activeHeroList = null;
        activeHeroDisplayKey = "";
        heroPreviewActive = false;
        pendingOffscreenHeroTextItem = null;
        pendingOffscreenHeroTextLabel = "";
        pendingOffscreenHeroLogoUrl = "";
        if (pendingHeroLogoApply != null) {
            a.ui.removeCallbacks(pendingHeroLogoApply);
            pendingHeroLogoApply = null;
        }
        curatedHistoryCards.clear();
        curatedDramaCards.clear();
        curatedMovieCards.clear();
        curatedAnimeCards.clear();
        curatedVarietyCards.clear();
        curatedFirstShelfHost = null;

        boolean showHero = TvHomeSections.isVisible(a, TvHomeSections.ID_HERO);
        boolean showMovies = TvHomeSections.isVisible(a, TvHomeSections.ID_HOT_MOVIES);
        boolean showAnime = TvHomeSections.isVisible(a, TvHomeSections.ID_HOT_ANIME);
        boolean showVariety = TvHomeSections.isVisible(a, TvHomeSections.ID_HOT_VARIETY);

        final int heroCategory =
                a.isTvDevice()
                        ? a.prefs.getInt(TvHomeRecommendationPolicy.CATEGORY_KEY, 0)
                        : TvHomeRecommendationPolicy.ALL;
        final boolean subPosterMode =
                a.isTvDevice() && !a.privateMode && TvHomeSections.isSubscriptionPosterSource(a);
        final List<Cms.Video> hero;
        if (subPosterMode) {
            activeHeroFromSubscription = true;
            hero = selectCurrentSubscriptionHero();
            lastSubscriptionHeroSig =
                    buildSubscriptionHeroSignature(site, hero, snapshot != null, busy);
        } else {
            activeHeroFromSubscription = false;
            lastSubscriptionHeroSig = "";
            hero = recommendationHero(catalog, heroCategory);
        }
        final List<Cms.Video> movies =
                selectCuratedShelf(
                        catalog.hotMovies,
                        TvHomeRecommendationPolicy.MOVIE,
                        greenHomeRecommendations());
        final List<Cms.Video> anime =
                selectCuratedShelf(
                        catalog.hotAnime,
                        TvHomeRecommendationPolicy.ANIME,
                        greenHomeRecommendations());
        final List<Cms.Video> variety =
                selectCuratedShelf(
                        catalog.hotVariety,
                        TvHomeRecommendationPolicy.VARIETY,
                        greenHomeRecommendations());

        if (showHero && !hero.isEmpty()) {
            if (curatedHeroIndex < 0 || curatedHeroIndex >= hero.size()) {
                curatedHeroIndex = 0;
            }
            View heroView = buildCuratedHeroCard(hero);
            int heroH = heroItemHeightPx();
            curatedHost.addView(heroView, new LinearLayout.LayoutParams(-1, heroH));
            a.gap(curatedHost, fullBleedTvHero ? 4 : 20);
        } else {
            detachBackdropStageFromRoot();
            if (fullBleedTvHero && tvHeroHiddenTopPadDp > 0) {
                a.gap(curatedHost, tvHeroHiddenTopPadDp);
            }
            if (showHero && subPosterMode) {
                boolean waiting = snapshot == null || busy || snapshot.recommendationsPending;
                String hintText =
                        waiting
                                ? "正在从当前订阅源拉取首页海报…"
                                : "当前订阅源暂无可展示的首页海报，可切换其他线路或在「设置 → 外观与遥控 → 首页海报来源」改回自动拉取。";
                TextView empty = a.text(hintText, 14, 0xffd1d1d6);
                empty.setPadding(a.dp(20), a.dp(12), a.dp(20), a.dp(12));
                curatedHost.addView(empty, new LinearLayout.LayoutParams(-1, -2));
            } else if (showHero
                    && (greenHomeRecommendations()
                            || heroCategory != TvHomeRecommendationPolicy.ALL)) {
                TextView empty = a.text("暂无符合条件的沉浸推荐，可在「设置 → 外观与遥控」调整。搜索不受影响。", 14, 0xffd1d1d6);
                empty.setPadding(a.dp(20), a.dp(12), a.dp(20), a.dp(12));
                curatedHost.addView(empty, new LinearLayout.LayoutParams(-1, -2));
            }
        }
        boolean firstShelfRendered = false;
        for (String secId : TvHomeSections.loadOrder(a)) {
            if ((TvHomeSections.ID_CONTINUE_WATCHING.equals(secId)
                            || TvHomeSections.ID_HOT_DRAMAS.equals(secId))
                    && !firstShelfRendered) {
                firstShelfRendered = true;
                curatedFirstShelfHost = a.vertical();
                curatedFirstShelfHost.setTag("home-curated-first-shelf-host");
                curatedFirstShelfHost.setBackground(null);
                curatedFirstShelfHost.setClipChildren(false);
                curatedFirstShelfHost.setClipToPadding(false);
                curatedHost.addView(curatedFirstShelfHost, new LinearLayout.LayoutParams(-1, -2));
                renderCuratedFirstShelfRow(catalog);
                if (curatedFirstShelfHost.getChildCount() > 0) {
                    a.gap(curatedHost, 18);
                }
            } else if (TvHomeSections.ID_HOT_MOVIES.equals(secId)
                    && showMovies
                    && !movies.isEmpty()) {
                int minAbovePx =
                        (showHero ? heroItemHeightPx() : 0)
                                + a.dp(Math.max(122, Math.min(156, posterWidth)) * 1.46f);
                boolean defer =
                        firstShelfRendered
                                && deferStartupMovieShelf(
                                        a.startupContentAt == 0 && !a.layoutReady,
                                        curatedHeroBtn != null && !curatedDramaCards.isEmpty(),
                                        minAbovePx,
                                        a.windowHeight(),
                                        a.current == null ? null : a.current.focus);
                if (defer) {
                    LinearLayout slot = a.vertical();
                    slot.setClipChildren(false);
                    slot.setClipToPadding(false);
                    slot.setMinimumHeight(
                            a.dp(Math.max(122, Math.min(156, posterWidth)) * 1.46f + 84));
                    curatedHost.addView(slot, new LinearLayout.LayoutParams(-1, -2));
                    Runnable fill =
                            () -> {
                                slot.setMinimumHeight(0);
                                buildCuratedShelf(
                                        slot,
                                        "热门电影",
                                        "home-curated-movie",
                                        movies,
                                        curatedMovieCards,
                                        false);
                                wireNavigation();
                            };
                    pendingColdMovieShelf = fill;
                    afterFirstDraw(
                            slot,
                            () -> {
                                if (pendingColdMovieShelf == fill) completeColdMovieShelf();
                            });
                } else {
                    buildCuratedShelf(
                            curatedHost,
                            "热门电影",
                            "home-curated-movie",
                            movies,
                            curatedMovieCards,
                            false);
                }
                a.gap(curatedHost, 22);
            } else if (TvHomeSections.ID_HOT_ANIME.equals(secId) && showAnime && !anime.isEmpty()) {
                buildCuratedShelf(
                        curatedHost, "热门动漫", "home-curated-anime", anime, curatedAnimeCards, false);
                a.gap(curatedHost, 22);
            } else if (TvHomeSections.ID_HOT_VARIETY.equals(secId)
                    && showVariety
                    && !variety.isEmpty()) {
                buildCuratedShelf(
                        curatedHost,
                        "热门综艺",
                        "home-curated-variety",
                        variety,
                        curatedVarietyCards,
                        false);
                a.gap(curatedHost, 22);
            }
        }
        if (!firstShelfRendered) {
            curatedFirstShelfHost = a.vertical();
            curatedFirstShelfHost.setTag("home-curated-first-shelf-host");
            curatedFirstShelfHost.setBackground(null);
            curatedFirstShelfHost.setClipChildren(false);
            curatedFirstShelfHost.setClipToPadding(false);
            curatedHost.addView(curatedFirstShelfHost, new LinearLayout.LayoutParams(-1, -2));
            renderCuratedFirstShelfRow(catalog);
            if (curatedFirstShelfHost.getChildCount() > 0) {
                a.gap(curatedHost, 18);
            }
        }
        int sy = a.scroll != null ? a.scroll.getScrollY() : 0;
        syncBackdropScrollState(sy);
        if (ambient != null) {
            ambient.setScrollReveal(HomeAmbient.computeScrollReveal(sy, curatedHeroHeightPx));
        }
    }

    private void afterFirstDraw(View host, Runnable task) {
        host.getViewTreeObserver()
                .addOnDrawListener(
                        new android.view.ViewTreeObserver.OnDrawListener() {
                            boolean posted;

                            @Override
                            public void onDraw() {
                                if (posted) return;
                                posted = true;
                                android.view.ViewTreeObserver tree = host.getViewTreeObserver();
                                a.ui.post(
                                        () -> {
                                            if (tree.isAlive()) tree.removeOnDrawListener(this);
                                            task.run();
                                        });
                            }
                        });
    }

    static int initialDramaCards(int count, boolean initialHero, int viewportWidth, int cardWidth) {
        if (!initialHero || viewportWidth <= 0 || cardWidth <= 0) return count;
        // The full display width overestimates a split shelf; artwork alone underestimates
        // its card pitch. One extra real card keeps even a partially exposed edge populated.
        int visible = (viewportWidth + cardWidth - 1) / cardWidth;
        return Math.min(count, visible + 1);
    }

    private interface ShelfCardBuilder {
        void append(int index);
    }

    static boolean deferStartupMovieShelf(
            boolean cold,
            boolean firstRowPresent,
            int abovePx,
            int viewportHeight,
            String savedFocus) {
        return cold
                && firstRowPresent
                && viewportHeight > 0
                && abovePx >= viewportHeight
                && (savedFocus == null || savedFocus.equals("home-curated-hero-play"));
    }

    private int heroItemHeightPx() {
        return curatedHeroHeightPx > 0 ? curatedHeroHeightPx : a.dp(256);
    }

    private void completeColdMovieShelf() {
        if (pendingColdMovieShelf == null
                || !active()
                || a.current == null
                || a.current.retainedHome != this
                || !a.current.home) return;
        Runnable fill = pendingColdMovieShelf;
        pendingColdMovieShelf = null;
        fill.run();
    }

    static List<WatchHistory.Entry> selectCuratedRecentHistory(
            List<WatchHistory.Entry> all, boolean privateMode) {
        return selectCuratedRecentHistory(all, privateMode, 2);
    }

    static List<WatchHistory.Entry> selectCuratedRecentHistory(
            List<WatchHistory.Entry> all, boolean privateMode, int maxCount) {
        if (privateMode || all == null || all.isEmpty() || maxCount <= 0) {
            return java.util.Collections.emptyList();
        }
        int cap = Math.min(TvHomeSections.FULL_ROW_CONTINUE_WATCHING_LIMIT, maxCount);
        List<WatchHistory.Entry> picked = new ArrayList<>(Math.min(cap, all.size()));
        for (WatchHistory.Entry e : all) {
            if (e == null || e.title == null || e.title.trim().isEmpty()) continue;
            picked.add(e);
            if (picked.size() >= cap) break;
        }
        return picked;
    }

    static String formatCuratedHistoryBadge(WatchHistory.Entry e) {
        if (e == null) return "";
        String ep = e.episode == null ? "" : e.episode.trim();
        if (!ep.isEmpty() && !ep.equalsIgnoreCase(e.title == null ? "" : e.title.trim())) {
            if (ep.length() > 10) {
                int epNum = TvSeriesScraper.extractEpisodeNumber(ep);
                if (epNum > 0) {
                    return "▶ 第" + (epNum < 10 ? "0" + epNum : String.valueOf(epNum)) + "集";
                }
            }
            return "▶ " + ep;
        }
        if (e.complete()) return "▶ 已看完";
        if (e.position > 0) return "▶ " + PlaybackController.formatTime(e.position);
        return "▶ 续播";
    }

    static String buildCuratedHistorySignature(List<WatchHistory.Entry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(TvHomeSections.FULL_ROW_CONTINUE_WATCHING_LIMIT, entries.size());
        for (int i = 0; i < limit; i++) {
            WatchHistory.Entry e = entries.get(i);
            if (e == null) continue;
            sb.append(e.site == null ? "" : e.site)
                    .append('|')
                    .append(e.id == null ? "" : e.id)
                    .append('|')
                    .append(e.episode == null ? "" : e.episode)
                    .append('|')
                    .append(e.position)
                    .append('|')
                    .append(e.duration)
                    .append('|')
                    .append(e.poster == null ? "" : e.poster)
                    .append(';');
        }
        return sb.toString();
    }

    static final int MIN_CURATED_HOME_COUNT = 6;
    static final int TARGET_CURATED_HERO_COUNT = 8;

    private boolean greenHomeRecommendations() {
        return a.isTvDevice() && a.prefs.getBoolean(TvHomeRecommendationPolicy.GREEN_KEY, false);
    }

    private static boolean eligibleHomeRecommendation(Cms.Video item) {
        return item != null
                && TvHomeRecommendationPolicy.assess(item.title, item.genre, item.description)
                        == TvHomeRecommendationPolicy.Assessment.ELIGIBLE;
    }

    private static void appendUniqueRecommendations(
            List<Cms.Video> out,
            Set<String> seenKeys,
            List<Cms.Video> source,
            boolean greenMode,
            int categoryFilter,
            int limit) {
        if (source == null || out.size() >= limit) return;
        for (Cms.Video item : source) {
            if (item == null || item.title == null || item.title.trim().isEmpty()) continue;
            if (greenMode && !eligibleHomeRecommendation(item)) continue;
            if (categoryFilter != TvHomeRecommendationPolicy.ALL
                    && !TvHomeRecommendationPolicy.matchesCategory(categoryFilter, item.tag)) {
                continue;
            }
            String key = TvCuratedHome.normalizeTitleForMatch(item.title);
            if (key.isEmpty()) key = item.title.trim();
            if (seenKeys.add(key)) {
                out.add(item);
                if (out.size() >= limit) return;
            }
        }
    }

    /**
     * Selects Home Hero big posters ensuring at least {@link #MIN_CURATED_HOME_COUNT} (6) items
     * regardless of whether Green Mode is enabled. Under Green Mode every single item strictly
     * passes {@link TvHomeRecommendationPolicy#assess}; missing slots automatically backfill from
     * live qualified shelves and curated Green-eligible seeds.
     */
    static List<Cms.Video> selectRecommendationHero(
            TvCuratedHome.Catalog catalog, int category, boolean greenMode) {
        List<Cms.Video> result = new ArrayList<>(TARGET_CURATED_HERO_COUNT);
        Set<String> seen = new java.util.LinkedHashSet<>();
        if (catalog != null) {
            switch (category) {
                case TvHomeRecommendationPolicy.MOVIE:
                    appendUniqueRecommendations(
                            result,
                            seen,
                            catalog.hotMovies,
                            greenMode,
                            category,
                            TARGET_CURATED_HERO_COUNT);
                    break;
                case TvHomeRecommendationPolicy.DRAMA:
                    appendUniqueRecommendations(
                            result,
                            seen,
                            catalog.hotDramas,
                            greenMode,
                            category,
                            TARGET_CURATED_HERO_COUNT);
                    break;
                case TvHomeRecommendationPolicy.VARIETY:
                    appendUniqueRecommendations(
                            result,
                            seen,
                            catalog.hotVariety,
                            greenMode,
                            category,
                            TARGET_CURATED_HERO_COUNT);
                    break;
                case TvHomeRecommendationPolicy.ANIME:
                    appendUniqueRecommendations(
                            result,
                            seen,
                            catalog.hotAnime,
                            greenMode,
                            category,
                            TARGET_CURATED_HERO_COUNT);
                    break;
                default:
                    appendUniqueRecommendations(
                            result,
                            seen,
                            catalog.hero,
                            greenMode,
                            TvHomeRecommendationPolicy.ALL,
                            TARGET_CURATED_HERO_COUNT);
                    if (result.size() < TARGET_CURATED_HERO_COUNT) {
                        List<Cms.Video> interleavedLive =
                                TvCuratedHome.interleaveVideoLists(
                                        java.util.Arrays.asList(
                                                catalog.hotDramas,
                                                catalog.hotMovies,
                                                catalog.hotVariety,
                                                catalog.hotAnime),
                                        Integer.MAX_VALUE);
                        appendUniqueRecommendations(
                                result,
                                seen,
                                interleavedLive,
                                greenMode,
                                TvHomeRecommendationPolicy.ALL,
                                TARGET_CURATED_HERO_COUNT);
                    }
                    break;
            }
            if (category != TvHomeRecommendationPolicy.ALL
                    && result.size() < MIN_CURATED_HOME_COUNT) {
                appendUniqueRecommendations(
                        result, seen, catalog.hero, greenMode, category, TARGET_CURATED_HERO_COUNT);
            }
        }
        if (result.size() < MIN_CURATED_HOME_COUNT) {
            appendUniqueRecommendations(
                    result,
                    seen,
                    TvCuratedHome.greenSeedForCategory(category),
                    greenMode,
                    category,
                    MIN_CURATED_HOME_COUNT);
        }
        return result;
    }

    /**
     * Selects Hot Dramas ensuring at least {@link #MIN_CURATED_HOME_COUNT} (6) dramas whether
     * Green Mode is ON or OFF. Under Green Mode every title is strictly Green-eligible.
     */
    static List<Cms.Video> selectCuratedDramas(TvCuratedHome.Catalog catalog, boolean greenMode) {
        List<Cms.Video> result = new ArrayList<>();
        Set<String> seen = new java.util.LinkedHashSet<>();
        if (catalog != null) {
            appendUniqueRecommendations(
                    result, seen, catalog.hotDramas, greenMode, TvHomeRecommendationPolicy.ALL, 24);
            if (result.size() < MIN_CURATED_HOME_COUNT) {
                appendUniqueRecommendations(
                        result,
                        seen,
                        catalog.hero,
                        greenMode,
                        TvHomeRecommendationPolicy.DRAMA,
                        MIN_CURATED_HOME_COUNT);
            }
        }
        if (result.size() < MIN_CURATED_HOME_COUNT) {
            appendUniqueRecommendations(
                    result,
                    seen,
                    TvCuratedHome.greenSeedDramas(),
                    greenMode,
                    TvHomeRecommendationPolicy.DRAMA,
                    MIN_CURATED_HOME_COUNT);
        }
        return result;
    }

    static List<Cms.Video> selectCuratedShelf(
            List<Cms.Video> items, int category, boolean greenMode) {
        List<Cms.Video> result = new ArrayList<>();
        Set<String> seen = new java.util.LinkedHashSet<>();
        appendUniqueRecommendations(
                result, seen, items, greenMode, TvHomeRecommendationPolicy.ALL, 24);
        if (greenMode && result.size() < MIN_CURATED_HOME_COUNT) {
            appendUniqueRecommendations(
                    result,
                    seen,
                    TvCuratedHome.greenSeedForCategory(category),
                    true,
                    category,
                    MIN_CURATED_HOME_COUNT);
        }
        return result;
    }

    private List<Cms.Video> recommendationHero(TvCuratedHome.Catalog catalog, int category) {
        return selectRecommendationHero(catalog, category, greenHomeRecommendations());
    }

    boolean hasPendingVideoFocus(String tag) {
        return tag != null
                && tag.startsWith("home-video:")
                && (tag.equals(pendingFocus) || pendingGrid != null);
    }

    /**
     * In-place history/curated-first-shelf refresh used by passive background syncs so Home never
     * tears down its root view, scroll offset, or active card focus when nothing visible changed.
     */
    void refreshCuratedHistoryInPlaceIfIdle() {
        if (!active() || a.privateMode) return;
        if (a.isTvDevice() && navigationBusy) {
            enqueuePostNavigationUi(this::refreshCuratedHistoryInPlaceIfIdle);
            return;
        }
        historySection();
        if (!a.isTvDevice() || curatedFirstShelfHost == null || curatedCatalog == null) return;
        boolean showHistory = TvHomeSections.isVisible(a, TvHomeSections.ID_CONTINUE_WATCHING);
        boolean showDramas = TvHomeSections.isVisible(a, TvHomeSections.ID_HOT_DRAMAS);
        boolean hasDramas =
                showDramas
                        && !selectCuratedDramas(curatedCatalog, greenHomeRecommendations())
                                .isEmpty();
        boolean expandFullRow =
                TvHomeSections.shouldExpandContinueWatchingFullRow(
                        showHistory, showDramas, hasDramas);
        int maxHistoryCards = TvHomeSections.maxContinueWatchingCards(expandFullRow);
        List<WatchHistory.Entry> recentEntries =
                showHistory
                        ? selectCuratedRecentHistory(
                                a.displayWatchHistory(), a.privateMode, maxHistoryCards)
                        : java.util.Collections.emptyList();
        String nextSig =
                (expandFullRow ? "F:" : "S:") + buildCuratedHistorySignature(recentEntries);
        if (Objects.equals(nextSig, lastCuratedHistorySig)) return;
        View curF = a.getCurrentFocus();
        String restoreTag =
                (curF != null && curF.getTag() instanceof String) ? (String) curF.getTag() : null;
        renderCuratedFirstShelfRow(curatedCatalog);
        wireNavigation();
        if (restoreTag != null && a.root != null) {
            View match = a.root.findViewWithTag(restoreTag);
            if (match != null && match.isShown()) match.requestFocus();
        }
    }

    private void renderCuratedFirstShelfRow(TvCuratedHome.Catalog catalog) {
        final List<Cms.Video> eligibleDramas =
                selectCuratedDramas(catalog, greenHomeRecommendations());

        if (curatedFirstShelfHost == null) return;
        cancelPosterBackfill();
        for (int i = registeredShelves.size() - 1; i >= 0; i--) {
            RegisteredShelf s = registeredShelves.get(i);
            if (s == null || s.firstShelf || s.strip == null || !s.strip.isAttachedToWindow()) {
                registeredShelves.remove(i);
            }
        }
        curatedFirstShelfHost.removeAllViews();
        curatedHistoryCards.clear();
        curatedDramaCards.clear();

        boolean showHistory = TvHomeSections.isVisible(a, TvHomeSections.ID_CONTINUE_WATCHING);
        boolean showDramas = TvHomeSections.isVisible(a, TvHomeSections.ID_HOT_DRAMAS);
        boolean hasDramas = showDramas && !eligibleDramas.isEmpty();
        boolean expandHistoryFullRow =
                TvHomeSections.shouldExpandContinueWatchingFullRow(
                        showHistory, showDramas, hasDramas);
        int maxHistoryCards = TvHomeSections.maxContinueWatchingCards(expandHistoryFullRow);
        List<WatchHistory.Entry> recent =
                showHistory
                        ? selectCuratedRecentHistory(
                                a.displayWatchHistory(), a.privateMode, maxHistoryCards)
                        : java.util.Collections.emptyList();
        lastCuratedHistorySig =
                (expandHistoryFullRow ? "F:" : "S:") + buildCuratedHistorySignature(recent);

        if (recent.isEmpty()) {
            if (hasDramas) {
                buildCuratedShelf(
                        curatedFirstShelfHost,
                        "近期热剧",
                        "home-curated-drama",
                        eligibleDramas,
                        curatedDramaCards,
                        true,
                        false);
            }
            return;
        }

        if (!hasDramas) {
            buildCuratedHistoryShelfBlock(curatedFirstShelfHost, recent, true);
            return;
        }

        LinearLayout splitRow = a.row();
        splitRow.setTag("home-curated-first-split");
        splitRow.setClipChildren(false);
        splitRow.setClipToPadding(false);
        splitRow.setGravity(Gravity.TOP);

        LinearLayout historyCol = a.vertical();
        historyCol.setClipChildren(false);
        historyCol.setClipToPadding(false);
        buildCuratedHistoryShelfBlock(historyCol, recent, false);
        splitRow.addView(historyCol, new LinearLayout.LayoutParams(-2, -2));

        int cardW = Math.max(122, Math.min(156, posterWidth));
        LinearLayout dividerCol = a.vertical();
        dividerCol.setGravity(Gravity.CENTER_HORIZONTAL);
        View dividerLine = new View(a);
        dividerLine.setBackgroundColor(0x26ffffff);
        LinearLayout.LayoutParams divLp =
                new LinearLayout.LayoutParams(
                        Math.max(1, a.dp(1)), a.dp(Math.round(cardW * 1.46f * 0.72f)));
        divLp.topMargin = a.dp(50);
        divLp.leftMargin = a.dp(8);
        divLp.rightMargin = a.dp(10);
        dividerCol.addView(dividerLine, divLp);
        splitRow.addView(dividerCol, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout dramaCol = a.vertical();
        dramaCol.setClipChildren(true);
        dramaCol.setClipToPadding(true);
        buildCuratedShelf(
                dramaCol,
                "近期热剧",
                "home-curated-drama",
                eligibleDramas,
                curatedDramaCards,
                true,
                true);
        splitRow.addView(dramaCol, new LinearLayout.LayoutParams(0, -2, 1f));

        curatedFirstShelfHost.addView(splitRow, new LinearLayout.LayoutParams(-1, -2));
    }

    private void buildCuratedHistoryShelfBlock(
            LinearLayout parent, List<WatchHistory.Entry> entries, boolean standalone) {
        if (entries == null || entries.isEmpty()) return;
        LinearLayout header = a.row();
        header.setMinimumHeight(a.dp(26));
        header.setGravity(Gravity.CENTER_VERTICAL);
        if (fullBleedTvHero) {
            header.setPadding(tvContentLeftPadPx, 0, standalone ? tvContentRightPadPx : a.dp(6), 0);
        }
        TextView h = a.text(CURATED_HISTORY_SHELF_TITLE, 18.5f, MainActivity.WHITE);
        h.setTypeface(null, Typeface.BOLD);
        single(h);
        header.addView(h);
        if (entries.size() >= 2 || standalone) {
            TextView sub = a.text("  ·  直达上次进度", 12f, 0x99ebebf5);
            single(sub);
            header.addView(sub);
        }
        parent.addView(header, new LinearLayout.LayoutParams(-2, -2));
        a.gap(parent, 10);

        final int leftPad = fullBleedTvHero ? tvContentLeftPadPx : a.dp(2);
        int rightPad = standalone ? (fullBleedTvHero ? tvContentRightPadPx : a.dp(12)) : a.dp(10);
        final int histOverscanPx = a.dp(48);
        final int[] histRange = new int[] {Integer.MIN_VALUE, Integer.MIN_VALUE};
        final LinearLayout[] histStripRef = new LinearLayout[1];
        final RegisteredShelf[] histRecordRef = new RegisteredShelf[1];
        final CuratedShelfViewport fullRowHsv;
        final int[] plannedScrollX = new int[] {0};
        final MotionSpring shelfScrollSpring = new MotionSpring(0f, 18.5f, 0.35f);
        final MotionLoop.Step[] shelfScrollStep = new MotionLoop.Step[1];
        final LinearLayout strip;
        if (standalone) {
            fullRowHsv =
                    new CuratedShelfViewport(a) {
                        @Override
                        protected int computeScrollDeltaToGetChildRectOnScreen(Rect rect) {
                            return 0;
                        }

                        @Override
                        protected void onScrollChanged(int l, int t, int oldl, int oldt) {
                            super.onScrollChanged(l, t, oldl, oldt);
                            LinearLayout s = histStripRef[0];
                            if (l == oldl || s == null || getWidth() <= 0) return;
                            beginNavigation();
                            int oldFirst = histRange[0];
                            int oldLast = histRange[1];
                            int[] computed =
                                    computeStripVisibleRange(
                                            s, l - histOverscanPx, l + getWidth() + histOverscanPx);
                            int first = computed[0];
                            int last = computed[1];
                            if (first != oldFirst || last != oldLast) {
                                histRange[0] = first;
                                histRange[1] = last;
                                if (histRecordRef[0] != null) histRecordRef[0].layoutDirty = false;
                                if (shouldUseHorizontalStripCulling(s.getChildCount())) {
                                    s.invalidate();
                                }
                                if (navigationBusy) {
                                    backfillState.markViewportChanged();
                                    viewportPostersDeferred = true;
                                } else {
                                    int[] delta =
                                            newlyVisibleIndices(oldFirst, oldLast, first, last);
                                    if (delta.length > 0) {
                                        enqueueShelfIndices(s, delta);
                                        if (!backfillQueue.isEmpty() && pendingBackfill == null) {
                                            pumpBackfillQueue(backfillSerial, false);
                                        }
                                    }
                                }
                            }
                        }
                    };
            fullRowHsv.setTag("home-curated-history-fullrow-scroll");
            fullRowHsv.setHorizontalScrollBarEnabled(false);
            fullRowHsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            fullRowHsv.setClipChildren(false);
            fullRowHsv.setClipToPadding(false);
            fullRowHsv.setFocusable(false);
            strip =
                    new LinearLayout(a) {
                        @Override
                        protected void onLayout(boolean changed, int l, int t, int r, int b) {
                            super.onLayout(changed, l, t, r, b);
                            histRange[0] = Integer.MIN_VALUE;
                            histRange[1] = Integer.MIN_VALUE;
                            if (histRecordRef[0] != null) histRecordRef[0].layoutDirty = true;
                        }

                        @Override
                        protected void dispatchDraw(android.graphics.Canvas canvas) {
                            int vw = fullRowHsv.getWidth();
                            if (vw <= 0 || !shouldUseHorizontalStripCulling(getChildCount())) {
                                super.dispatchDraw(canvas);
                                return;
                            }
                            int sx = fullRowHsv.getScrollX();
                            int visLeft = sx - histOverscanPx;
                            int visRight = sx + vw + histOverscanPx;
                            long drawTime = getDrawingTime();
                            int first = -1, last = -1;
                            for (int i = 0, n = getChildCount(); i < n; i++) {
                                View c = getChildAt(i);
                                if (c.getVisibility() == View.GONE) continue;
                                if (c.getRight() < visLeft || c.getLeft() > visRight) continue;
                                if (first < 0) first = i;
                                last = i;
                                drawChild(canvas, c, drawTime);
                            }
                            histRange[0] = first;
                            histRange[1] = last;
                        }
                    };
            strip.setOrientation(LinearLayout.HORIZONTAL);
            histStripRef[0] = strip;
            strip.setClipChildren(false);
            strip.setClipToPadding(false);
            strip.setPadding(leftPad, a.dp(8), rightPad, a.dp(10));
            fullRowHsv.holdPosition =
                    () -> {
                        if (shelfScrollStep[0] != null) {
                            MotionLoop.remove(shelfScrollStep[0]);
                            shelfScrollStep[0] = null;
                        }
                        plannedScrollX[0] = fullRowHsv.getScrollX();
                        shelfScrollSpring.snap(plannedScrollX[0]);
                    };
            strip.addOnAttachStateChangeListener(
                    new View.OnAttachStateChangeListener() {
                        @Override
                        public void onViewAttachedToWindow(View v) {}

                        @Override
                        public void onViewDetachedFromWindow(View v) {
                            if (shelfScrollStep[0] != null) {
                                MotionLoop.remove(shelfScrollStep[0]);
                                shelfScrollStep[0] = null;
                            }
                        }
                    });
            fullRowHsv.addView(strip, new android.widget.HorizontalScrollView.LayoutParams(-2, -2));
            parent.addView(fullRowHsv, new LinearLayout.LayoutParams(-1, -2));
            RegisteredShelf histRecord =
                    new RegisteredShelf(fullRowHsv, strip, histRange, histOverscanPx, true);
            histRecordRef[0] = histRecord;
            registeredShelves.add(histRecord);
        } else {
            strip = a.row();
            strip.setClipChildren(false);
            strip.setClipToPadding(false);
            strip.setPadding(leftPad, a.dp(8), rightPad, a.dp(10));
            fullRowHsv = null;
            parent.addView(strip, new LinearLayout.LayoutParams(-2, -2));
            registeredShelves.add(
                    new RegisteredShelf(null, strip, new int[] {0, Integer.MAX_VALUE}, 0, true));
        }

        int cardW = Math.max(122, Math.min(156, posterWidth));
        int cardH = a.dp(cardW * 1.46f);
        int radiusPx = a.dp(12);
        int count =
                standalone
                        ? Math.min(TvHomeSections.FULL_ROW_CONTINUE_WATCHING_LIMIT, entries.size())
                        : Math.min(2, entries.size());
        for (int i = 0; i < count; i++) {
            final WatchHistory.Entry entry = entries.get(i);
            LinearLayout card = a.vertical();
            TvV17PosterCard.padHomePoster(a, card, a.dp(cardW), cardH);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setClipChildren(false);
            card.setClipToPadding(false);

            FrameLayout artWrap = new FrameLayout(a);
            artWrap.setBackground(
                    TvV17Surface.rounded(
                            0xff252c35, radiusPx, android.graphics.Color.TRANSPARENT, 0));
            artWrap.setClipToOutline(true);

            ImageView art = new AmbientPoster();
            TvV17PosterCard.artwork(a, art);
            artWrap.addView(art, new FrameLayout.LayoutParams(a.dp(cardW), cardH));
            TvV17PosterCard.bindArtworkContainer(artWrap, art);
            if (shouldEagerLoadCuratedHistoryCard(a.isTvDevice(), i)) {
                a.poster(entry.poster, art);
            } else if (entry.poster != null && !entry.poster.trim().isEmpty()) {
                art.setTag(entry.poster);
            }

            // Subtle dark bottom scrim + sleek episode / timestamp pill + 3dp resume progress bar
            View bottomScrim = new View(a);
            GradientDrawable scrimBg =
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {0x000b0e14, 0x940b0e14, 0xde0b0e14});
            bottomScrim.setBackground(scrimBg);
            FrameLayout.LayoutParams scrimLp =
                    new FrameLayout.LayoutParams(-1, a.dp(56), Gravity.BOTTOM);
            artWrap.addView(bottomScrim, scrimLp);

            String histBadgeDisplay = TvUiIcon.stripSymbolGlyphs(formatCuratedHistoryBadge(entry));
            TextView badge = a.text(histBadgeDisplay, 10.5f, 0xfff5f5f7);
            badge.setTypeface(null, Typeface.BOLD);
            TvUiIcon.attach(a, badge, TvUiIcon.Kind.PLAY, 9, 4);
            single(badge);
            badge.setIncludeFontPadding(false);
            badge.setPadding(a.dp(7), a.dp(3), a.dp(7), a.dp(3));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(0xb810141c);
            badgeBg.setCornerRadius(a.dp(6));
            badgeBg.setStroke(Math.max(1, a.dp(0.8f)), 0x38ffffff);
            badge.setBackground(badgeBg);
            FrameLayout.LayoutParams badgeLp =
                    new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
            badgeLp.leftMargin = a.dp(8);
            badgeLp.rightMargin = a.dp(8);
            badgeLp.bottomMargin = a.dp(10);
            artWrap.addView(badge, badgeLp);

            float progressRatio =
                    entry.complete()
                            ? 1f
                            : (entry.duration > 0
                                    ? Math.max(
                                            0.06f,
                                            Math.min(1f, entry.position / (float) entry.duration))
                                    : (entry.position > 0 ? 0.25f : 0f));
            if (progressRatio > 0f) {
                FrameLayout track = new FrameLayout(a);
                track.setBackgroundColor(0x40ffffff);
                View fill = new View(a);
                fill.setBackgroundColor(0xfff5f5f7);
                int fillWidth = Math.max(a.dp(8), Math.round(a.dp(cardW) * progressRatio));
                track.addView(fill, new FrameLayout.LayoutParams(fillWidth, -1));
                FrameLayout.LayoutParams trackLp =
                        new FrameLayout.LayoutParams(-1, Math.max(2, a.dp(3)), Gravity.BOTTOM);
                artWrap.addView(track, trackLp);
            }

            card.addView(artWrap, new LinearLayout.LayoutParams(a.dp(cardW), cardH));

            TextView name = a.text(entry.title == null ? "" : entry.title, 13f, 0xffd0d4df);
            int nameHeightPx = TvV17PosterCard.applyHomeCardTitleStyle(a, name);
            single(name);
            name.setPadding(a.dp(2), a.dp(7), a.dp(2), 0);
            card.addView(name, new LinearLayout.LayoutParams(-1, nameHeightPx));

            focusable(card, "home-curated-history:" + i);
            TvV17PosterCard.focus(a, card, name, false);
            card.setContentDescription(
                    (entry.title == null ? "" : entry.title)
                            + " · "
                            + formatCuratedHistoryBadge(entry));
            card.setOnClickListener(v -> a.resumeHistory(entry));
            final Runnable[] pendingPrefetch = new Runnable[1];
            final Runnable[] pendingEngineWarm = new Runnable[1];
            card.setOnFocusChangeListener(
                    (v, f) -> {
                        TvV17PosterCard.focus(a, card, name, f);
                        if (pendingPrefetch[0] != null) {
                            v.removeCallbacks(pendingPrefetch[0]);
                            pendingPrefetch[0] = null;
                        }
                        if (pendingEngineWarm[0] != null) {
                            v.removeCallbacks(pendingEngineWarm[0]);
                            pendingEngineWarm[0] = null;
                        }
                        if (f) {
                            triggerFocusedPosterOnFocus(v, art);
                            maybeFollowCardAmbient(art);
                        } else if (heroPreviewAnchorView == v) {
                            cancelHeroPreview();
                        }
                        if (f && entry.title != null && !entry.title.trim().isEmpty()) {
                            Cms.Video histStub = buildCuratedHistoryHeroStub(entry);
                            String histBadge = formatCuratedHistoryBadge(entry);
                            String histEyebrow =
                                    histBadge.isEmpty()
                                            ? CURATED_HISTORY_SHELF_TITLE
                                            : (CURATED_HISTORY_SHELF_TITLE
                                                    + " · "
                                                    + histBadge.replace("▶ ", ""));
                            scheduleHeroPreview(v, histStub, histEyebrow, false);
                        }
                        if (f && fullRowHsv != null && crossShelfTarget != v) {
                            int stepPx =
                                    strip.getChildCount() >= 2
                                                    && strip.getChildAt(1).getLeft()
                                                            > strip.getChildAt(0).getLeft()
                                            ? (strip.getChildAt(1).getLeft()
                                                    - strip.getChildAt(0).getLeft())
                                            : (v.getWidth() + a.dp(12));
                            int maxScroll = Math.max(0, strip.getWidth() - fullRowHsv.getWidth());
                            int refScroll =
                                    maxScroll == 0 ? 0 : Math.min(plannedScrollX[0], maxScroll);
                            int targetX =
                                    computeShelfScrollX(
                                            refScroll, v.getLeft(), stepPx, leftPad, maxScroll);
                            if (targetX != plannedScrollX[0] || shelfScrollStep[0] != null) {
                                plannedScrollX[0] = targetX;
                                if (shouldSnapHorizontalShelfScroll(
                                        android.os.Build.VERSION.SDK_INT,
                                        a.reduced,
                                        navigationBusy)) {
                                    if (shelfScrollStep[0] != null) {
                                        MotionLoop.remove(shelfScrollStep[0]);
                                        shelfScrollStep[0] = null;
                                    }
                                    shelfScrollSpring.snap(targetX);
                                    fullRowHsv.scrollTo(targetX, 0);
                                } else {
                                    if (shelfScrollStep[0] == null) {
                                        shelfScrollSpring.snap(fullRowHsv.getScrollX());
                                    }
                                    shelfScrollSpring.target(targetX);
                                    if (shelfScrollStep[0] == null && shelfScrollSpring.step(0f)) {
                                        shelfScrollStep[0] =
                                                dt -> {
                                                    if (!fullRowHsv.isAttachedToWindow()) {
                                                        shelfScrollStep[0] = null;
                                                        return false;
                                                    }
                                                    boolean moving = shelfScrollSpring.step(dt);
                                                    fullRowHsv.scrollTo(
                                                            Math.max(
                                                                    0,
                                                                    Math.min(
                                                                            Math.max(
                                                                                    0,
                                                                                    strip.getWidth()
                                                                                            - fullRowHsv
                                                                                                    .getWidth()),
                                                                            Math.round(
                                                                                    shelfScrollSpring
                                                                                            .value))),
                                                            0);
                                                    if (!moving) shelfScrollStep[0] = null;
                                                    return moving;
                                                };
                                        MotionLoop.add(shelfScrollStep[0]);
                                    }
                                }
                            }
                        }
                        if (f && !a.reduced) {
                            Runnable task =
                                    () -> {
                                        pendingPrefetch[0] = null;
                                        if (v.hasFocus() && active() && !navigationBusy) {
                                            CatalogScreen.prefetchHistoryEntry(a, entry);
                                        }
                                    };
                            if (navigationBusy) {
                                finishFocusedWork(v, task);
                            } else {
                                pendingPrefetch[0] = task;
                                v.postDelayed(task, 200L);
                            }
                            if (!a.privateMode) {
                                Runnable warmTask =
                                        () -> {
                                            pendingEngineWarm[0] = null;
                                            if (v.hasFocus()
                                                    && active()
                                                    && !navigationBusy
                                                    && !a.isRecentlyInteracting(600L)) {
                                                CatalogScreen.warmHistoryEntryEngineIfIdle(
                                                        a, entry);
                                            }
                                        };
                                pendingEngineWarm[0] = warmTask;
                                v.postDelayed(warmTask, 750L);
                            }
                        }
                    });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            if (i + 1 < count) lp.rightMargin = a.dp(12);
            strip.addView(card, lp);
            curatedHistoryCards.add(card);
        }
    }

    static int computeCuratedHeroHeightDp(int winHDp, boolean fullBleedTvHero, boolean tvTopBar) {
        if (!fullBleedTvHero) return 256;
        int minFloor = tvTopBar ? 334 : 316;
        return Math.max(minFloor, Math.min(460, Math.round(winHDp * 0.72f)));
    }

    /**
     * Computes the independent full-bleed immersive backdrop stage height (clamped strictly to
     * 88%..92% of viewport height, targeting 92% e.g. 497dp on a 540dp 1080p TV viewport) so the
     * lowered top shelf floats seamlessly over the melting lower half of the 16:9 still.
     */
    static int computeImmersiveBackdropStageHeightDp(int winHDp) {
        if (winHDp <= 0) return 0;
        int minH = (int) Math.ceil(winHDp * 0.88f);
        int maxH = (int) Math.floor(winHDp * 0.92f);
        int targetH = Math.round(winHDp * 0.915f);
        return Math.max(minH, Math.min(maxH, targetH));
    }

    static float computeBottomFeatherAlpha(float yNorm) {
        return HeroBackdropStageView.computeBottomFeatherAlpha(yNorm);
    }

    /**
     * Enforces single-source-of-color-truth: card poster ambient sampling is ONLY allowed when the
     * full-bleed hero stage is disabled or has scrolled completely offscreen (>= 72% stage height).
     */
    static boolean shouldAllowCardAmbientFollow(
            boolean fullBleedTvHero, int scrollY, int stageHeightPx) {
        if (!fullBleedTvHero || stageHeightPx <= 0) return true;
        return scrollY >= Math.round(stageHeightPx * 0.72f);
    }

    static boolean shouldSyncFocusedPosterAmbientOnSettle(
            boolean fullBleedTvHero, int scrollY, int stageHeightPx, boolean hasFocusedPoster) {
        return hasFocusedPoster
                && shouldAllowCardAmbientFollow(fullBleedTvHero, scrollY, stageHeightPx);
    }

    /** Smoothly eases backdrop stage alpha from 1.0 to 0.0 across scrollY in [0, 0.72 * stageH]. */
    static float computeBackdropScrollAlpha(int scrollY, int stageHeightPx) {
        if (stageHeightPx <= 0) return 0f;
        if (scrollY <= 0) return 1f;
        float fadeSpan = stageHeightPx * 0.72f;
        if (scrollY >= fadeSpan) return 0f;
        float t = scrollY / fadeSpan;
        float smooth = t * t * (3f - 2f * t);
        return Math.max(0f, Math.min(1f, 1f - smooth));
    }

    /** Computes damped 0.35x upward parallax offset for the decoupled backdrop stage. */
    static float computeBackdropParallaxY(int scrollY, int stageHeightPx) {
        if (stageHeightPx <= 0 || scrollY <= 0) return 0f;
        return -Math.max(0, scrollY) * 0.35f;
    }

    static int estimateCuratedHeroMaxInfoHeightDp(int winHDp, boolean fullBleedTvHero) {
        boolean compactHero = fullBleedTvHero && winHDp <= 470;
        int logoMaxH = fullBleedTvHero ? (compactHero ? 54 : 96) : 54;
        int textMaxH = fullBleedTvHero ? (compactHero ? 64 : 96) : 64;
        int titleMaxH =
                TvArtisticTitleView.estimateMaxTitleHeightDp(logoMaxH, textMaxH, compactHero);
        // eyebrow(17) + gap(4) + titleMaxH + gap(5) + metaRow(23) + gap(6) + desc(40) + gap(12) +
        // playBtn(44)
        return 17 + 4 + titleMaxH + 5 + 23 + 6 + 40 + 12 + 44;
    }

    static boolean heroVisibleForArtwork(int scrollY, int height, boolean topLibraryRow) {
        return computeBackdropScrollAlpha(scrollY, height) > 0.005f
                && (!topLibraryRow || scrollY < height * 0.55f);
    }

    private boolean heroVisibleForArtwork(boolean topLibraryRow) {
        int scrollY = a.scroll == null ? 0 : a.scroll.getScrollY();
        return !fullBleedTvHero
                || heroVisibleForArtwork(scrollY, heroBackdropStageHeightPx, topLibraryRow);
    }

    private int heroTextBlockBottomInScroll() {
        if (heroDescTv == null || a.scroll == null || heroDescTv.getHeight() <= 0) return 0;
        int top = 0;
        View cur = heroDescTv;
        while (cur != null && cur != a.scroll) {
            top += cur.getTop();
            android.view.ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        return cur == a.scroll ? (top + heroDescTv.getHeight()) : 0;
    }

    private void applyHeroTextViews(
            Cms.Video item,
            String label,
            ImmersivePoster.ArtworkBundle cachedArt,
            String overrideLogoUrl) {
        if (item == null || heroArtisticTitle == null) return;
        String heroSub = TvArtisticTitleView.extractEnglishSubtitle(item);
        String logoUrl =
                (overrideLogoUrl != null && !overrideLogoUrl.isEmpty())
                        ? overrideLogoUrl
                        : (cachedArt != null ? cachedArt.logoUrl : "");
        if (heroEyebrowView != null && !TextUtils.equals(heroEyebrowView.getText(), label)) {
            heroEyebrowView.setText(label);
            if (heroEyebrowView instanceof FixedBoundsTextView) {
                ((FixedBoundsTextView) heroEyebrowView).flushLocalRelayout();
            }
        }
        heroArtisticTitle.setTitleContent(item.title, heroSub, item.year, logoUrl);
        if (heroMetaTv != null) {
            String meta = formatCuratedHeroMeta(item);
            if (meta.isEmpty() && item.remarks != null && !item.remarks.trim().isEmpty()) {
                meta = item.remarks.trim();
            }
            if (!TextUtils.equals(heroMetaTv.getText(), meta)) {
                heroMetaTv.setText(meta);
            }
        }
        if (heroScorePill != null) {
            if (item.doubanScore != null && !item.doubanScore.isEmpty()) {
                String scoreText = "评分 " + item.doubanScore;
                if (!TextUtils.equals(heroScorePill.getText(), scoreText)) {
                    heroScorePill.setText(scoreText);
                }
                if (heroScorePill.getVisibility() != View.VISIBLE) {
                    heroScorePill.setVisibility(View.VISIBLE);
                }
            } else if (heroScorePill.getVisibility() != View.INVISIBLE) {
                heroScorePill.setVisibility(View.INVISIBLE);
            }
        }
        if (heroMetaRow instanceof FixedBoundsLinearLayout) {
            ((FixedBoundsLinearLayout) heroMetaRow).flushLocalRelayout();
        }
        if (heroDescTv != null) {
            String summary = formatCuratedHeroSummary(item);
            if (!TextUtils.equals(heroDescTv.getText(), summary)) {
                heroDescTv.setText(summary);
                if (heroDescTv instanceof FixedBoundsTextView) {
                    ((FixedBoundsTextView) heroDescTv).flushLocalRelayout();
                }
            }
        }
    }

    private void flushPendingOffscreenHeroTextIfVisible(int scrollY) {
        if (pendingOffscreenHeroTextItem == null) return;
        if (isHeroTextBlockOffscreen(scrollY, heroTextBlockBottomInScroll(), a.dp(6))) return;
        Cms.Video pendingItem = pendingOffscreenHeroTextItem;
        String pendingLabel = pendingOffscreenHeroTextLabel;
        String pendingLogo = pendingOffscreenHeroLogoUrl;
        pendingOffscreenHeroTextItem = null;
        pendingOffscreenHeroTextLabel = "";
        pendingOffscreenHeroLogoUrl = "";
        applyHeroTextViews(
                pendingItem,
                pendingLabel,
                ImmersivePoster.peekMemoryArtwork(pendingItem),
                pendingLogo);
    }

    private void syncBackdropScrollState(int scrollY) {
        flushPendingOffscreenHeroTextIfVisible(scrollY);
        if (heroBackdropStage == null) return;
        if (heroBackdropStageHeightPx > 0
                && scrollY >= heroBackdropStageHeightPx
                && heroBackdropStage.getVisibility() == View.INVISIBLE
                && heroBackdropStage.getAlpha() == 0f) {
            return;
        }
        float alpha = computeBackdropScrollAlpha(scrollY, heroBackdropStageHeightPx);
        float parallaxY = computeBackdropParallaxY(scrollY, heroBackdropStageHeightPx);
        // Group alpha on the large layered hero allocates a full offscreen target on older HWUI.
        // During travel draw its normal opaque composition or cull it; restore exact art on idle.
        if (navigationBusy && android.os.Build.VERSION.SDK_INT <= 28) {
            alpha = alpha >= 0.5f ? 1f : 0f;
            parallaxY = 0f;
        }
        if (alpha > 0.005f && heroBackdropStage.getTranslationY() != parallaxY)
            heroBackdropStage.setTranslationY(parallaxY);
        if (heroBackdropStage.getAlpha() != alpha) heroBackdropStage.setAlpha(alpha);
        int desiredVis = alpha <= 0.005f ? View.INVISIBLE : View.VISIBLE;
        if (desiredVis == View.VISIBLE) {
            heroBackdropStage.setOffscreenLayerActive(true);
        }
        if (heroBackdropStage.getVisibility() != desiredVis) {
            heroBackdropStage.setVisibility(desiredVis);
        }
        if (desiredVis == View.INVISIBLE
                && shouldReleaseHeroBackdropLayer(
                        android.os.Build.VERSION.SDK_INT, navigationBusy, false)) {
            heroBackdropStage.setOffscreenLayerActive(false);
        }
        if (deferredHeroDisplay != null
                && !navigationBusy
                && desiredVis == View.VISIBLE
                && active()
                && a.current != null
                && a.current.home) {
            Runnable display = deferredHeroDisplay;
            deferredHeroDisplay = null;
            display.run();
        }
    }

    private void maybeFollowCardAmbient(ImageView art) {
        if (ambient == null || art == null) return;
        int sy = a.scroll != null ? a.scroll.getScrollY() : 0;
        if (shouldAllowCardAmbientFollow(fullBleedTvHero, sy, heroBackdropStageHeightPx)) {
            if (!isRapidKeyNavigating()) {
                ambient.setNavigationPaused(false);
            }
            if (ambient.wanted == art) {
                ambient.posterReady(art);
            } else {
                ambient.follow(art);
            }
        }
    }

    private Cms.Video buildCuratedHistoryHeroStub(WatchHistory.Entry entry) {
        Cms.Video stub = new Cms.Video();
        stub.id = entry.id == null ? "" : entry.id;
        stub.title = entry.title == null ? "" : entry.title;
        stub.poster = entry.poster == null ? "" : entry.poster;
        String badge = formatCuratedHistoryBadge(entry);
        stub.remarks = badge;
        StringBuilder desc = new StringBuilder();
        if (!badge.isEmpty()) {
            desc.append("上次观看至 ").append(badge.replace("▶ ", ""));
        }
        if (entry.duration > 0 && entry.position > 0 && !entry.complete()) {
            if (desc.length() > 0) desc.append(" · ");
            desc.append(PlaybackController.formatTime(entry.position))
                    .append(" / ")
                    .append(PlaybackController.formatTime(entry.duration));
        }
        if (entry.line != null && !entry.line.trim().isEmpty()) {
            if (desc.length() > 0) desc.append(" · ");
            desc.append(entry.line.trim());
        }
        stub.description = desc.length() > 0 ? desc.toString() : "点击卡片即可直接从上次观看进度继续播放";
        return stub;
    }

    private void detachBackdropStageFromRoot() {
        if (heroBackdropStage != null) {
            android.view.ViewParent p = heroBackdropStage.getParent();
            if (p instanceof android.view.ViewGroup) {
                ((android.view.ViewGroup) p).removeView(heroBackdropStage);
            }
            heroBackdropStage = null;
        }
        if (a.root != null) {
            View stale = a.root.findViewWithTag("home-immersive-backdrop-stage");
            while (stale != null) {
                a.root.removeView(stale);
                stale = a.root.findViewWithTag("home-immersive-backdrop-stage");
            }
        }
        heroBackdropStageHeightPx = 0;
        heroAmbientPlaceholder = null;
        heroArt = null;
        heroFeatherScrim = null;
    }

    private void mountOrReuseFullBleedBackdropStage(int stageHeightPx) {
        heroBackdropStageHeightPx = Math.max(0, stageHeightPx);
        if (a.root == null) return;
        if (heroBackdropStage != null && heroBackdropStage.getParent() == a.root) {
            android.view.ViewGroup.LayoutParams lp = heroBackdropStage.getLayoutParams();
            if (lp instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) lp;
                if (flp.width != FrameLayout.LayoutParams.MATCH_PARENT
                        || flp.height != stageHeightPx
                        || flp.gravity != Gravity.TOP) {
                    flp.width = FrameLayout.LayoutParams.MATCH_PARENT;
                    flp.height = stageHeightPx;
                    flp.gravity = Gravity.TOP;
                    heroBackdropStage.setLayoutParams(flp);
                }
            }
            int scrollIdx = a.scroll != null ? a.root.indexOfChild(a.scroll) : -1;
            int stageIdx = a.root.indexOfChild(heroBackdropStage);
            if (scrollIdx >= 0 && stageIdx > scrollIdx) {
                a.root.removeView(heroBackdropStage);
                a.root.addView(
                        heroBackdropStage,
                        Math.max(0, a.root.indexOfChild(a.scroll)),
                        new FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT, stageHeightPx, Gravity.TOP));
            }
            if (heroArt != null) {
                heroArt.setBackdropFramePacer(ambient != null ? ambient.backdropFramePacer : null);
                if (heroArt.currentBitmap() != null) {
                    fadeOutHeroPlaceholder();
                }
            }
            return;
        }
        detachBackdropStageFromRoot();
        heroBackdropStageHeightPx = Math.max(0, stageHeightPx);
        HeroBackdropStageView stage = new HeroBackdropStageView(a, true);
        stage.setTag("home-immersive-backdrop-stage");

        HeroAmbientPlaceholderView placeholder = new HeroAmbientPlaceholderView(a);
        stage.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));

        HeroCoverImageView cover = new HeroCoverImageView(a, a.reduced);
        cover.setTag("home-hero-cover");
        cover.setBackdropFramePacer(ambient != null ? ambient.backdropFramePacer : null);
        cover.setBitmapListener(bm -> fadeOutHeroPlaceholder());
        stage.addView(cover, new FrameLayout.LayoutParams(-1, -1));

        HeroFeatherScrimView scrim = new HeroFeatherScrimView(a);
        stage.addView(scrim, new FrameLayout.LayoutParams(-1, -1));

        FrameLayout.LayoutParams stageLp =
                new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, stageHeightPx, Gravity.TOP);
        int scrollIdx = a.scroll != null ? a.root.indexOfChild(a.scroll) : -1;
        if (scrollIdx >= 0) {
            a.root.addView(stage, Math.max(0, scrollIdx), stageLp);
        } else {
            a.root.addView(stage, stageLp);
        }
        heroBackdropStage = stage;
        heroAmbientPlaceholder = placeholder;
        heroArt = cover;
        heroFeatherScrim = scrim;
    }

    private void fadeOutHeroPlaceholder() {
        final HeroAmbientPlaceholderView placeholder = heroAmbientPlaceholder;
        if (placeholder == null || placeholder.getVisibility() != View.VISIBLE) return;
        if (a.reduced || !placeholder.isShown()) {
            placeholder.animate().cancel();
            placeholder.setAlpha(0f);
            placeholder.setVisibility(View.GONE);
            return;
        }
        placeholder.animate().cancel();
        placeholder
                .animate()
                .alpha(0f)
                .setDuration(220L)
                .withEndAction(
                        () -> {
                            if (placeholder == heroAmbientPlaceholder) {
                                placeholder.setVisibility(View.GONE);
                            }
                        })
                .start();
    }

    private void cancelHeroPreview() {
        heroPreviewToken[0]++;
        if (pendingHeroPreview != null) {
            a.ui.removeCallbacks(pendingHeroPreview);
            pendingHeroPreview = null;
        }
        heroPreviewAnchorView = null;
        deferredHeroDisplay = null;
    }

    void scheduleHeroPreview(final Cms.Video item, final String eyebrowLabel) {
        scheduleHeroPreview(a != null ? a.getCurrentFocus() : null, item, eyebrowLabel, false);
    }

    private void scheduleHeroPreview(
            final View anchorView,
            final Cms.Video item,
            final String eyebrowLabel,
            final boolean requireTopLibraryScrollZone) {
        if (!fullBleedTvHero || heroBackdropStageHeightPx <= 0 || item == null) return;
        if (greenHomeRecommendations() && !eligibleHomeRecommendation(item)) {
            cancelHeroPreview();
            if (heroPreviewActive) restoreCuratedHeroItem(true);
            return;
        }
        if (item.title == null || item.title.trim().isEmpty()) return;
        cancelHeroPreview();
        heroPreviewAnchorView = anchorView;
        final int previewTicket = ticket;
        final int token = heroPreviewToken[0];
        Runnable task =
                new Runnable() {
                    @Override
                    public void run() {
                        pendingHeroPreview = null;
                        if (!active()
                                || previewTicket != ticket
                                || token != heroPreviewToken[0]
                                || a.current == null
                                || !a.current.home
                                || hasModalDialogOpen()) {
                            return;
                        }
                        if (anchorView != null && !anchorView.hasFocus()) {
                            return;
                        }
                        if (navigationBusy || !heroVisibleForArtwork(requireTopLibraryScrollZone)) {
                            // Only the latest focused card is kept. Scroll settlement or return to
                            // the visible hero rechecks its generation, owner and library cutoff.
                            deferredHeroDisplay = this;
                            return;
                        }
                        bindHeroDisplay(item, eyebrowLabel, true, true, 1, null, -1);
                    }
                };
        if (heroVisibleForArtwork(requireTopLibraryScrollZone)) {
            pendingHeroPreview = task;
            a.ui.postDelayed(task, HERO_FOCUS_DEBOUNCE_MS);
        } else {
            deferredHeroDisplay = task;
        }
    }

    private void restoreCuratedHeroItem(boolean animateText) {
        if (activeHeroList == null || activeHeroList.isEmpty()) return;
        int idx = Math.max(0, Math.min(activeHeroList.size() - 1, curatedHeroIndex));
        curatedHeroIndex = idx;
        Cms.Video heroItem = activeHeroList.get(idx);
        bindHeroDisplay(
                heroItem,
                heroEyebrowForItem(heroItem),
                false,
                animateText,
                -1,
                activeHeroList,
                idx);
    }

    /**
     * Suspends background prewarm, pending hero preview, backfill batching, and crossfade
     * animations when Home is occluded behind a child page, without discarding its retained root,
     * scroll position, or focus target.
     */
    void pauseForOccludedPage() {
        a.ui.removeCallbacks(settleNavigation);
        cancelPendingAutoOpenSourceLibrary();
        cancelCategoryPrefetch(null);
        navigationBusy = false;
        rapidNavBurstActive = false;
        rapidNavKeyStreak = 0;
        lastNavKeyDownMs = 0L;
        deferredFocusWork = null;
        cancelPendingLoadedPageTask(true);
        cancelPosterBackfill(true);
        cancelHeroPreview();
        if (pendingHeroLoad != null) {
            a.ui.removeCallbacks(pendingHeroLoad);
            pendingHeroLoad = null;
        }
        pendingHeroLoadAfterText = null;
        if (pendingHeroLogoApply != null) {
            a.ui.removeCallbacks(pendingHeroLogoApply);
            pendingHeroLogoApply = null;
        }
        if (pendingHeroPrewarm != null) {
            a.ui.removeCallbacks(pendingHeroPrewarm);
            pendingHeroPrewarm = null;
        }
        cancelHeroTextAnimations();
        if (heroArt != null) {
            heroArt.setNavigationBusy(false);
            heroArt.stopCrossfade();
        }
        if (ambient != null) {
            ambient.setStagePaused(true);
        }
        if (retainedScroll instanceof TvScrollView) {
            ((TvScrollView) retainedScroll).cancelMotion();
        }
    }

    /** Drops reconstructable caches while occluded under memory pressure; preserves focus/scroll. */
    void trimOccludedCaches(int level) {
        heroBottomEdgeColors.clear();
        if (ambient != null) {
            ambient.trimMemory(level);
        }
        if (state != null
                && !state.categoryCache.isEmpty()
                && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            String activeCat = state.category == null ? "" : state.category;
            Cms.Listing keep = state.categoryCache.get(activeCat);
            Long keepTime = state.categoryCacheTimes.get(activeCat);
            state.categoryCache.clear();
            state.categoryCacheTimes.clear();
            if (keep != null) {
                state.categoryCache.put(activeCat, keep);
                if (keepTime != null) state.categoryCacheTimes.put(activeCat, keepTime);
            }
        }
        if (content != null
                && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            boolean unbound = false;
            for (int i = 0, n = content.getChildCount(); i < n; i++) {
                View row = content.getChildAt(i);
                if (row instanceof android.view.ViewGroup) {
                    android.view.ViewGroup rg = (android.view.ViewGroup) row;
                    for (int j = 0, m = rg.getChildCount(); j < m; j++) {
                        ImageView poster = TvV17PosterCard.findPosterView(rg.getChildAt(j));
                        if (poster != null
                                && poster.getDrawable() != null
                                && poster.getTag() instanceof String) {
                            poster.setImageDrawable(null);
                            TvV17PosterCard.onPosterBitmapCleared(poster);
                            unbound = true;
                        }
                    }
                }
            }
            if (unbound) {
                backfillState.markViewportChanged();
                viewportPostersDeferred = true;
            }
        }
    }

    private int[] peekHeroBottomEdgeCached(android.graphics.Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) return null;
        int[] shared = ImmersivePoster.peekBottomEdgeColors(bmp);
        if (shared != null) return shared;
        return heroBottomEdgeColors.get(bmp);
    }

    private static String buildHeroDisplayKey(Cms.Video item, String eyebrowText) {
        if (item == null) return "";
        return (eyebrowText == null ? "" : eyebrowText)
                + "|"
                + (item.id == null ? "" : item.id)
                + "|"
                + (item.title == null ? "" : item.title)
                + "|"
                + (item.year == null ? "" : item.year);
    }

    private void bindHeroDisplay(
            final Cms.Video item,
            final String eyebrowText,
            final boolean isPreview,
            final boolean animateText,
            final int slideDir,
            final List<Cms.Video> carouselForPrewarm,
            final int carouselIdx) {
        if (item == null || heroArt == null || heroArtisticTitle == null) return;
        boolean carouselFocused = !isPreview && curatedHeroBtn != null && curatedHeroBtn.hasFocus();
        if (fullBleedTvHero
                && ((navigationBusy && !carouselFocused) || !heroVisibleForArtwork(false))) {
            deferredHeroDisplay =
                    () ->
                            bindHeroDisplay(
                                    item,
                                    eyebrowText,
                                    isPreview,
                                    animateText,
                                    slideDir,
                                    carouselForPrewarm,
                                    carouselIdx);
            return;
        }
        deferredHeroDisplay = null;
        final String label =
                (eyebrowText != null && !eyebrowText.trim().isEmpty())
                        ? eyebrowText.trim()
                        : TvCuratedHome.heroEyebrowFor(item);
        String nextKey = buildHeroDisplayKey(item, label);
        if (nextKey.equals(activeHeroDisplayKey) && heroPreviewActive == isPreview) {
            if (ambient != null && lastHeroAmbientC0 != 0 && !hasModalDialogOpen()) {
                int sy = a.scroll != null ? a.scroll.getScrollY() : 0;
                if (!shouldAllowCardAmbientFollow(fullBleedTvHero, sy, heroBackdropStageHeightPx)) {
                    ambient.followHeroColors(lastHeroAmbientC0, lastHeroAmbientC1);
                }
            }
            return;
        }
        activeHeroDisplayKey = nextKey;
        heroPreviewActive = isPreview;

        ImmersivePoster.ArtworkBundle cachedArt = ImmersivePoster.peekMemoryArtwork(item);
        if (heroAmbientPlaceholder != null
                && heroAmbientPlaceholder.getVisibility() == View.VISIBLE) {
            heroAmbientPlaceholder.setPaletteForTitle(item.title);
            if (cachedArt != null && cachedArt.leftColor != 0) {
                heroAmbientPlaceholder.setColors(cachedArt.leftColor, cachedArt.rightColor);
            }
        }
        int curScrollY = a.scroll != null ? a.scroll.getScrollY() : 0;
        boolean textBlockOffscreen =
                fullBleedTvHero
                        && isHeroTextBlockOffscreen(
                                curScrollY, heroTextBlockBottomInScroll(), a.dp(6));
        if (textBlockOffscreen) {
            pendingOffscreenHeroTextItem = item;
            pendingOffscreenHeroTextLabel = label;
            pendingOffscreenHeroLogoUrl =
                    cachedArt != null && cachedArt.logoUrl != null ? cachedArt.logoUrl : "";
        } else {
            pendingOffscreenHeroTextItem = null;
            pendingOffscreenHeroTextLabel = "";
            pendingOffscreenHeroLogoUrl = "";
            applyHeroTextViews(item, label, cachedArt, null);
        }
        if (!isPreview) {
            if (heroSyncLeftEdge != null) heroSyncLeftEdge.run();
            if (heroDotsRow != null && activeHeroList != null) {
                int activeDotIdx =
                        carouselIdx >= 0
                                ? carouselIdx
                                : Math.max(
                                        0, Math.min(activeHeroList.size() - 1, curatedHeroIndex));
                updateHeroDots(activeDotIdx, activeHeroList.size());
                if (Math.abs(heroDotsRow.getAlpha() - 1f) > 0.005f) heroDotsRow.setAlpha(1f);
            }
            if (heroSwipeHint != null && Math.abs(heroSwipeHint.getAlpha() - 1f) > 0.005f) {
                heroSwipeHint.setAlpha(1f);
            }
        } else {
            if (heroDotsRow != null && Math.abs(heroDotsRow.getAlpha() - 0.42f) > 0.005f) {
                heroDotsRow.setAlpha(0.42f);
            }
            if (heroSwipeHint != null && Math.abs(heroSwipeHint.getAlpha() - 0.45f) > 0.005f) {
                heroSwipeHint.setAlpha(0.45f);
            }
        }

        if (animateText
                && !shouldSkipHeroPreviewTextAnimators(
                        android.os.Build.VERSION.SDK_INT, a.reduced, isPreview)) {
            float offsetPx = slideDir * a.dp(isPreview ? 6 : 10);
            View[] textViews =
                    new View[] {heroEyebrowView, heroArtisticTitle, heroMetaRow, heroDescTv};
            heroTextAnimating = true;
            final int animSeq = ++heroTextAnimSeq;
            View lastAnimated = null;
            for (View tv : textViews) {
                if (tv != null) lastAnimated = tv;
            }
            for (View tv : textViews) {
                if (tv == null) continue;
                tv.animate().cancel();
                if (isPreview) {
                    tv.setAlpha(0.35f);
                } else if (tv.getAlpha() != 1f) {
                    tv.setAlpha(1f);
                }
                tv.setTranslationX(offsetPx);
                android.view.ViewPropertyAnimator vpa =
                        tv.animate()
                                .translationX(0f)
                                .setDuration(
                                        isPreview
                                                ? HERO_TEXT_PREVIEW_DURATION_MS
                                                : HERO_TEXT_SLIDE_DURATION_MS)
                                .setInterpolator(MotionTokens.createDecelerateInterpolator());
                if (isPreview) {
                    vpa.alpha(1f);
                }
                if (tv == lastAnimated) {
                    vpa.withEndAction(
                            () -> {
                                if (heroTextAnimSeq == animSeq) {
                                    heroTextAnimating = false;
                                    Runnable deferredLoad = pendingHeroLoadAfterText;
                                    pendingHeroLoadAfterText = null;
                                    if (deferredLoad != null && deferredLoad == pendingHeroLoad) {
                                        a.ui.removeCallbacks(deferredLoad);
                                        a.ui.post(deferredLoad);
                                    }
                                }
                            });
                }
                vpa.start();
            }
        } else {
            cancelHeroTextAnimations();
        }

        final int heroTargetW = a.windowWidth();
        final int heroTargetH =
                fullBleedTvHero && heroBackdropStageHeightPx > 0
                        ? heroBackdropStageHeightPx
                        : (curatedHeroHeightPx > 0 ? curatedHeroHeightPx : a.dp(256));
        final int heroTicket = ticket;
        final int reqToken = ++heroImageToken[0];
        if (pendingHeroLoad != null) {
            a.ui.removeCallbacks(pendingHeroLoad);
            pendingHeroLoad = null;
        }
        pendingHeroLoadAfterText = null;
        if (pendingHeroLogoApply != null) {
            a.ui.removeCallbacks(pendingHeroLogoApply);
            pendingHeroLogoApply = null;
        }
        if (pendingHeroPrewarm != null) {
            a.ui.removeCallbacks(pendingHeroPrewarm);
            pendingHeroPrewarm = null;
        }
        final HeroCoverImageView targetArt = heroArt;
        final HeroAmbientPlaceholderView targetPlaceholder = heroAmbientPlaceholder;
        final TvArtisticTitleView targetTitle = heroArtisticTitle;
        final Runnable loadHeroNow =
                () -> {
                    pendingHeroLoadAfterText = null;
                    if (!active()
                            || heroTicket != ticket
                            || reqToken != heroImageToken[0]
                            || a.current == null
                            || !a.current.home
                            || hasModalDialogOpen()) {
                        return;
                    }
                    ImmersivePoster.loadOfficialLandscapeInto(
                            a,
                            item,
                            targetArt,
                            heroImageToken,
                            reqToken,
                            heroTargetW,
                            heroTargetH,
                            new ImmersivePoster.HeroArtworkCallback() {
                                @Override
                                public void onHeroColors(int c0, int c1) {
                                    if (!active()
                                            || heroTicket != ticket
                                            || reqToken != heroImageToken[0]) {
                                        return;
                                    }
                                    boolean needPlaceholder =
                                            targetPlaceholder != null
                                                    && targetPlaceholder.getVisibility()
                                                            == View.VISIBLE;
                                    boolean needAmbient =
                                            ambient != null
                                                    && ambient.getVisibility() == View.VISIBLE
                                                    && !hasModalDialogOpen();
                                    if (!needPlaceholder && !needAmbient) {
                                        return;
                                    }
                                    final android.graphics.Bitmap curBmp =
                                            targetArt != null ? targetArt.currentBitmap() : null;
                                    int[] cachedBottom = peekHeroBottomEdgeCached(curBmp);
                                    if (cachedBottom != null) {
                                        applyResolvedHeroColors(
                                                targetPlaceholder,
                                                heroTargetH,
                                                cachedBottom[0],
                                                cachedBottom[1]);
                                        return;
                                    }
                                    if (curBmp != null && !curBmp.isRecycled()) {
                                        // Update visible placeholder immediately, but defer
                                        // HomeAmbient until bottom-edge sampling completes so one
                                        // hero switch never triggers two overlapping ambient
                                        // morphs.
                                        if (needPlaceholder) {
                                            targetPlaceholder.setColors(c0, c1);
                                        }
                                        a.artwork.execute(
                                                () -> {
                                                    if (!active()
                                                            || heroTicket != ticket
                                                            || reqToken != heroImageToken[0]) {
                                                        return;
                                                    }
                                                    int[] sampled =
                                                            curBmp.isRecycled()
                                                                    ? null
                                                                    : ImmersivePoster
                                                                            .sampleOrGetBottomEdgeColors(
                                                                                    curBmp);
                                                    final int resolvedC0 =
                                                            sampled != null ? sampled[0] : c0;
                                                    final int resolvedC1 =
                                                            sampled != null ? sampled[1] : c1;
                                                    a.ui.post(
                                                            () -> {
                                                                if (!active()
                                                                        || heroTicket != ticket
                                                                        || reqToken
                                                                                != heroImageToken[0]
                                                                        || targetArt == null
                                                                        || targetArt.currentBitmap()
                                                                                != curBmp
                                                                        || !targetArt.isShown()
                                                                        || !targetArt
                                                                                .isAttachedToWindow()) {
                                                                    return;
                                                                }
                                                                if (sampled != null) {
                                                                    heroBottomEdgeColors.put(
                                                                            curBmp, sampled);
                                                                }
                                                                applyResolvedHeroColors(
                                                                        targetPlaceholder,
                                                                        heroTargetH,
                                                                        resolvedC0,
                                                                        resolvedC1);
                                                            });
                                                });
                                        return;
                                    }
                                    applyResolvedHeroColors(targetPlaceholder, heroTargetH, c0, c1);
                                }

                                @Override
                                public void onHeroLogo(String logoUrl) {
                                    if (!active()
                                            || heroTicket != ticket
                                            || reqToken != heroImageToken[0]
                                            || targetTitle == null
                                            || logoUrl == null
                                            || logoUrl.isEmpty()) {
                                        return;
                                    }
                                    if (pendingOffscreenHeroTextItem == item) {
                                        pendingOffscreenHeroLogoUrl = logoUrl;
                                        return;
                                    }
                                    long staggerMs =
                                            heroLogoStaggerDelayMs(
                                                    android.os.Build.VERSION.SDK_INT);
                                    if (staggerMs > 0L) {
                                        if (pendingHeroLogoApply != null) {
                                            a.ui.removeCallbacks(pendingHeroLogoApply);
                                        }
                                        final String resolvedUrl = logoUrl;
                                        Runnable applyLogo =
                                                () -> {
                                                    pendingHeroLogoApply = null;
                                                    if (!active()
                                                            || heroTicket != ticket
                                                            || reqToken != heroImageToken[0]) {
                                                        return;
                                                    }
                                                    if (pendingOffscreenHeroTextItem == item) {
                                                        pendingOffscreenHeroLogoUrl = resolvedUrl;
                                                        return;
                                                    }
                                                    targetTitle.updateLogoUrl(resolvedUrl);
                                                };
                                        pendingHeroLogoApply = applyLogo;
                                        a.ui.postDelayed(applyLogo, staggerMs);
                                    } else {
                                        targetTitle.updateLogoUrl(logoUrl);
                                    }
                                }
                            });
                };
        // Paint the new title and indicator first. A newer input can supersede this lookup.
        boolean wideInRamCache = ImmersivePoster.hasWideBackdropInCache(item);
        long loadDelayMs =
                heroBackdropAfterTextDelayMs(
                        android.os.Build.VERSION.SDK_INT,
                        heroTextAnimating,
                        isPreview,
                        wideInRamCache);
        pendingHeroLoad = loadHeroNow;
        if (loadDelayMs > 0L) {
            pendingHeroLoadAfterText = loadHeroNow;
            // Safety fallback slightly past the text slide; normal completion flushes right after
            // the final 120ms text frame via withEndAction -> a.ui.post(deferredLoad).
            a.ui.postDelayed(loadHeroNow, loadDelayMs + 16L);
        } else {
            pendingHeroLoadAfterText = null;
            a.ui.post(loadHeroNow);
        }
        if (carouselForPrewarm != null && carouselForPrewarm.size() > 1 && carouselIdx >= 0) {
            final int size = carouselForPrewarm.size();
            int direction = slideDir < 0 ? -1 : 1;
            final Cms.Video nextHero =
                    carouselForPrewarm.get((carouselIdx + direction + size) % size);
            pendingHeroPrewarm =
                    () -> {
                        if (!active()
                                || heroTicket != ticket
                                || reqToken != heroImageToken[0]
                                || a.current == null
                                || !a.current.home
                                || hasModalDialogOpen()) {
                            return;
                        }
                        if (!navigationBusy && heroVisibleForArtwork(false)) {
                            ImmersivePoster.prewarmArtworkAndLogo(
                                    a, nextHero, heroTargetW, heroTargetH);
                        }
                    };
            a.ui.postDelayed(pendingHeroPrewarm, 420L + loadDelayMs);
        }
    }

    private void applyResolvedHeroColors(
            HeroAmbientPlaceholderView targetPlaceholder, int heroTargetH, int effC0, int effC1) {
        lastHeroAmbientC0 = effC0;
        lastHeroAmbientC1 = effC1;
        if (targetPlaceholder != null && targetPlaceholder.getVisibility() == View.VISIBLE) {
            targetPlaceholder.setColors(effC0, effC1);
        }
        if (ambient != null && ambient.getVisibility() == View.VISIBLE && !hasModalDialogOpen()) {
            int sy = a.scroll != null ? a.scroll.getScrollY() : 0;
            boolean allowHeroColor =
                    fullBleedTvHero
                            ? !shouldAllowCardAmbientFollow(true, sy, heroBackdropStageHeightPx)
                            : sy < heroTargetH / 3;
            if (allowHeroColor) {
                ambient.followHeroColors(effC0, effC1);
            }
        }
    }

    private void updateHeroDots(int index, int count) {
        if (heroDotsRow != null) {
            heroDotsRow.setState(index, count);
        }
    }

    private View buildCuratedHeroCard(final List<Cms.Video> heroList) {
        float density = Math.max(0.5f, a.getResources().getDisplayMetrics().density);
        int winHDp = Math.round(a.windowHeight() / density);
        boolean tvTopBar = a.homeDock != null && a.homeDock.tvTopLabeled;
        int heroHeightDp = computeCuratedHeroHeightDp(winHDp, fullBleedTvHero, tvTopBar);
        curatedHeroHeightPx = fullBleedTvHero ? a.dp(heroHeightDp) : 0;

        final FrameLayout hero = new FrameLayout(a);
        hero.setTag("home-curated-hero");
        if (!fullBleedTvHero) {
            detachBackdropStageFromRoot();
            hero.setClipToOutline(true);
            GradientDrawable fallbackBg = new GradientDrawable();
            fallbackBg.setColor(0xff141822);
            fallbackBg.setCornerRadius(a.dp(20));
            hero.setBackground(fallbackBg);

            HeroBackdropStageView artLayer = new HeroBackdropStageView(a, false);
            artLayer.setClipToOutline(true);
            hero.addView(artLayer, new FrameLayout.LayoutParams(-1, -1));

            HeroAmbientPlaceholderView placeholder = new HeroAmbientPlaceholderView(a);
            artLayer.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));

            HeroCoverImageView cover = new HeroCoverImageView(a, a.reduced);
            cover.setTag("home-hero-cover");
            cover.setBackdropFramePacer(ambient != null ? ambient.backdropFramePacer : null);
            cover.setBitmapListener(bm -> fadeOutHeroPlaceholder());
            artLayer.addView(cover, new FrameLayout.LayoutParams(-1, -1));

            HeroFeatherScrimView scrim = new HeroFeatherScrimView(a);
            artLayer.addView(scrim, new FrameLayout.LayoutParams(-1, -1));

            heroAmbientPlaceholder = placeholder;
            heroArt = cover;
            heroFeatherScrim = scrim;
        } else {
            hero.setBackground(null);
            int stageHeightDp = computeImmersiveBackdropStageHeightDp(winHDp);
            mountOrReuseFullBleedBackdropStage(a.dp(stageHeightDp));
        }
        hero.setLayoutParams(new LinearLayout.LayoutParams(-1, a.dp(heroHeightDp)));

        LinearLayout info = a.vertical();
        info.setBackground(null);
        info.setGravity(Gravity.BOTTOM | Gravity.START);
        info.setPadding(
                fullBleedTvHero ? tvContentLeftPadPx : a.dp(30),
                a.dp(fullBleedTvHero ? (tvTopBar ? 70 : 24) : 20),
                fullBleedTvHero ? tvContentRightPadPx : a.dp(30),
                a.dp(fullBleedTvHero ? 26 : 20));
        info.setClipChildren(false);
        info.setClipToPadding(false);

        Cms.Video initialHero =
                heroList.isEmpty()
                        ? null
                        : heroList.get(
                                Math.max(0, Math.min(heroList.size() - 1, curatedHeroIndex)));
        final FixedBoundsTextView eyebrow = new FixedBoundsTextView(a);
        eyebrow.setText(heroEyebrowForItem(initialHero));
        eyebrow.setTextSize(12f);
        eyebrow.setTextColor(0xdceef4ff);
        eyebrow.setFontFeatureSettings("kern");
        eyebrow.setTypeface(null, Typeface.BOLD);
        eyebrow.setSingleLine(true);
        eyebrow.setEllipsize(TextUtils.TruncateAt.END);
        eyebrow.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        UiCompat.setShadowLayer(eyebrow, a.dp(6), 0, a.dp(1), 0xb0000000);
        info.addView(eyebrow, new LinearLayout.LayoutParams(-1, a.dp(20)));
        a.gap(info, 5);

        boolean compactHero = fullBleedTvHero && winHDp <= 470;
        int logoMaxW = fullBleedTvHero ? (compactHero ? 400 : 480) : 360;
        int logoMaxH = fullBleedTvHero ? (compactHero ? 54 : 96) : 54;
        int textMaxH = fullBleedTvHero ? (compactHero ? 64 : 96) : 64;
        int titleSlotH = Math.max(logoMaxH, textMaxH);
        final TvArtisticTitleView artisticTitle = new TvArtisticTitleView(a);
        artisticTitle.setTag("home-hero-title");
        artisticTitle.setAnimateLogoArrival(false);
        artisticTitle.setCompactMode(compactHero);
        artisticTitle.setBaseTextSizeSp(fullBleedTvHero ? (compactHero ? 30f : 38f) : 26f);
        artisticTitle.setMaxTextWidthPx(a.dp(580));
        artisticTitle.setMaxLogoBoundsDp(logoMaxW, logoMaxH);
        artisticTitle.setMaxTextHeightDp(textMaxH);
        artisticTitle.setFixedSlotHeight(true);
        info.addView(artisticTitle, new LinearLayout.LayoutParams(-1, a.dp(titleSlotH)));
        a.gap(info, 6);

        final FixedBoundsLinearLayout metaRow = new FixedBoundsLinearLayout(a);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        final TextView metaTv = a.text("", 14f, 0xe8ebebf5);
        metaTv.setSingleLine(true);
        metaTv.setEllipsize(TextUtils.TruncateAt.END);
        metaTv.setMaxWidth(a.dp(480));
        metaTv.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        UiCompat.setShadowLayer(metaTv, a.dp(6), 0, a.dp(1), 0xaa000000);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(-2, a.dp(24));
        metaRow.addView(metaTv, metaLp);

        final TextView scorePill = a.text("", 12f, 0xff101218);
        scorePill.setTypeface(null, Typeface.BOLD);
        scorePill.setSingleLine(true);
        scorePill.setGravity(Gravity.CENTER);
        scorePill.setPadding(a.dp(9), a.dp(2.5f), a.dp(9), a.dp(2.5f));
        scorePill.setBackground(a.bg(0xf2f5f5f7, 8));
        scorePill.setVisibility(View.INVISIBLE);
        LinearLayout.LayoutParams scoreLp = new LinearLayout.LayoutParams(-2, a.dp(22));
        scoreLp.leftMargin = a.dp(10);
        metaRow.addView(scorePill, scoreLp);
        info.addView(metaRow, new LinearLayout.LayoutParams(-1, a.dp(26)));
        a.gap(info, 6);

        final FixedBoundsTextView descTv = new FixedBoundsTextView(a);
        descTv.setText("");
        descTv.setTextSize(13.5f);
        descTv.setTextColor(0xd8dce4f2);
        descTv.setFontFeatureSettings("kern");
        descTv.setLines(2);
        descTv.setMaxLines(2);
        descTv.setEllipsize(TextUtils.TruncateAt.END);
        descTv.setLineSpacing(a.dp(2f), 1.05f);
        UiCompat.setShadowLayer(descTv, a.dp(6), 0, a.dp(1), 0xa8000000);
        descTv.setMaxWidth(a.dp(520));
        info.addView(descTv, new LinearLayout.LayoutParams(a.dp(520), a.dp(42)));
        a.gap(info, 12);

        LinearLayout actionRow = a.row();
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        actionRow.setClipChildren(false);

        final TextView playBtn = a.text("详情", 15f, 0xfff5f5f7);
        playBtn.setTypeface(null, Typeface.BOLD);
        playBtn.setGravity(Gravity.CENTER);
        playBtn.setPadding(a.dp(34), 0, a.dp(34), 0);
        focusable(playBtn, "home-curated-hero-play");
        playBtn.setBackground(
                TvV17Surface.rounded(0x70242b3a, a.dp(22), 0x66ffffff, Math.max(1, a.dp(1.25f))));
        playBtn.setOnFocusChangeListener(
                (v, f) -> {
                    FocusMotion.style(
                            a,
                            playBtn,
                            f,
                            0x70242b3a,
                            0xffffffff,
                            999,
                            0xfff5f5f7,
                            0xff090c14,
                            false,
                            1.055f);
                    if (f) {
                        cancelHeroPreview();
                        restoreCuratedHeroItem(heroPreviewActive);
                    }
                });
        actionRow.addView(playBtn, new LinearLayout.LayoutParams(-2, a.dp(44)));

        final HeroDotsView dotsRow = new HeroDotsView(a, a.dp(6), a.dp(20), a.dp(5), a.dp(5));
        LinearLayout.LayoutParams dotsLp = new LinearLayout.LayoutParams(-2, -2);
        dotsLp.leftMargin = a.dp(18);
        actionRow.addView(dotsRow, dotsLp);

        final FixedBoundsTextView swipeHint = new FixedBoundsTextView(a);
        swipeHint.setText("左右键切换热门");
        swipeHint.setTextSize(11.5f);
        swipeHint.setTextColor(0xaaebebf5);
        swipeHint.setFontFeatureSettings("kern");
        swipeHint.setSingleLine(true);
        swipeHint.setEllipsize(TextUtils.TruncateAt.END);
        swipeHint.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(a.dp(170), a.dp(20));
        shLp.leftMargin = a.dp(14);
        actionRow.addView(swipeHint, shLp);

        info.addView(actionRow, new LinearLayout.LayoutParams(-2, -2));
        hero.addView(info, new FrameLayout.LayoutParams(-1, -1));

        final Runnable syncHeroLeftEdge =
                () -> {
                    boolean tvLeftDock = a.homeDock != null && a.homeDock.tvLeft;
                    if (tvLeftDock && curatedHeroIndex <= 0) {
                        a.homeDock.leftEdge(playBtn, false);
                    } else if (playBtn.getNextFocusLeftId() != View.NO_ID) {
                        playBtn.setNextFocusLeftId(View.NO_ID);
                    }
                    String nextHint =
                            tvLeftDock && curatedHeroIndex <= 0 ? "左键导航 · 右键切换热门" : "左右键切换热门";
                    if (!TextUtils.equals(swipeHint.getText(), nextHint)) {
                        swipeHint.setText(nextHint);
                        swipeHint.flushLocalRelayout();
                    }
                };

        heroEyebrowView = eyebrow;
        heroArtisticTitle = artisticTitle;
        heroMetaRow = metaRow;
        heroMetaTv = metaTv;
        heroScorePill = scorePill;
        heroDescTv = descTv;
        heroDotsRow = dotsRow;
        heroSwipeHint = swipeHint;
        heroSyncLeftEdge = syncHeroLeftEdge;
        activeHeroList = heroList;
        activeHeroDisplayKey = "";
        heroPreviewActive = false;
        pendingOffscreenHeroTextItem = null;
        pendingOffscreenHeroTextLabel = "";
        pendingOffscreenHeroLogoUrl = "";
        if (pendingHeroLogoApply != null) {
            a.ui.removeCallbacks(pendingHeroLogoApply);
            pendingHeroLogoApply = null;
        }

        final int[] lastBoundHeroIdx = new int[] {-1};
        final int[] lastSlideDir = new int[] {1};
        final long[] lastHeroKeyTime = new long[1];
        final Runnable bindHero =
                () -> {
                    if (heroList.isEmpty()) return;
                    int idx = Math.max(0, Math.min(heroList.size() - 1, curatedHeroIndex));
                    boolean switchingHero =
                            (lastBoundHeroIdx[0] >= 0 && lastBoundHeroIdx[0] != idx)
                                    || heroPreviewActive;
                    lastBoundHeroIdx[0] = idx;
                    curatedHeroIndex = idx;
                    Cms.Video heroItem = heroList.get(idx);
                    bindHeroDisplay(
                            heroItem,
                            heroEyebrowForItem(heroItem),
                            false,
                            switchingHero,
                            lastSlideDir[0],
                            heroList,
                            idx);
                };

        playBtn.setOnClickListener(
                v -> {
                    if (heroList.isEmpty()) return;
                    int idx = Math.max(0, Math.min(heroList.size() - 1, curatedHeroIndex));
                    openHeroCard(heroList.get(idx));
                });
        playBtn.setOnKeyListener(
                (v, keyCode, ev) -> {
                    if (ev.getAction() == android.view.KeyEvent.ACTION_DOWN
                            && keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP
                            && a.homeDock != null
                            && a.homeDock.tvTopLabeled
                            && a.useTopDock()) {
                        a.homeDock.revealTopBarFromUp();
                        return true;
                    }
                    if (ev.getAction() == android.view.KeyEvent.ACTION_DOWN
                            && heroList.size() > 1
                            && (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                                    || keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT)) {
                        boolean tvLeftDock = a.homeDock != null && a.homeDock.tvLeft;
                        long now = ev.getEventTime();
                        if (!acceptHeroRepeat(ev.getRepeatCount(), now - lastHeroKeyTime[0]))
                            return true;
                        if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT) {
                            int next =
                                    resolveCuratedHeroLeftIndex(
                                            tvLeftDock, curatedHeroIndex, heroList.size());
                            if (next < 0) return false;
                            curatedHeroIndex = next;
                            lastSlideDir[0] = -1;
                        } else {
                            curatedHeroIndex = (curatedHeroIndex + 1) % heroList.size();
                            lastSlideDir[0] = 1;
                        }
                        cancelHeroPreview();
                        lastHeroKeyTime[0] = now;
                        bindHero.run();
                        return true;
                    }
                    return false;
                });

        final float[] dragStart = new float[2];
        heroArt.setOnTouchListener(
                (view, event) -> {
                    switch (event.getActionMasked()) {
                        case android.view.MotionEvent.ACTION_DOWN:
                            dragStart[0] = event.getX();
                            dragStart[1] = event.getY();
                            return true;
                        case android.view.MotionEvent.ACTION_UP:
                            float dx = event.getX() - dragStart[0];
                            float dy = event.getY() - dragStart[1];
                            if (Math.abs(dx) >= a.dp(44)
                                    && Math.abs(dx) > Math.abs(dy)
                                    && heroList.size() > 1) {
                                lastSlideDir[0] = dx < 0 ? 1 : -1;
                                curatedHeroIndex =
                                        (curatedHeroIndex + lastSlideDir[0] + heroList.size())
                                                % heroList.size();
                                bindHero.run();
                            }
                            return true;
                        default:
                            return true;
                    }
                });
        curatedHeroBtn = playBtn;
        bindHero.run();
        return hero;
    }

    /**
     * Resolves DPAD_LEFT on the curated hero play button: moves to the previous hero card whenever
     * {@code currentIndex > 0}, enters the left dock ({@code -1}) only at card 0 when the left
     * navigation dock is active, and wraps to the last card in top-dock mode.
     */
    static int resolveCuratedHeroLeftIndex(boolean tvLeftDock, int currentIndex, int heroCount) {
        if (heroCount <= 1) return tvLeftDock ? -1 : 0;
        if (currentIndex > 0) return currentIndex - 1;
        return tvLeftDock ? -1 : (heroCount - 1);
    }

    /** Formats Hero metadata line (Year · Region · Genre) without duplicate region/genre tokens. */
    static String formatCuratedHeroMeta(Cms.Video item) {
        if (item == null) return "";
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        StringBuilder meta = new StringBuilder();
        String year = item.year == null ? "" : item.year.trim();
        if (!year.isEmpty() && seen.add(ImmersivePoster.normalizeFactTokenKey(year))) {
            meta.append(year);
        }
        String area = dedupMetaField(item.area, " / ", 2, seen);
        if (!area.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(area);
        }
        String genre = dedupMetaField(item.genre, " ", 3, seen);
        if (!genre.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(genre);
        }
        return meta.toString();
    }

    private static String dedupMetaField(
            String raw, String sep, int maxItems, java.util.Set<String> seen) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String[] tokens = raw.trim().split("[,，、/|;；\\s]+");
        StringBuilder out = new StringBuilder();
        int added = 0;
        for (String token : tokens) {
            String clean = token.trim();
            if (clean.isEmpty()) continue;
            if (!seen.add(ImmersivePoster.normalizeFactTokenKey(clean))) continue;
            if (out.length() > 0) out.append(sep);
            out.append(clean);
            if (++added >= maxItems) break;
        }
        return out.toString();
    }

    /** Formats Hero subtitle without repeating year/country/genre from Douban card_subtitle. */
    static String formatCuratedHeroSummary(Cms.Video item) {
        if (item == null) return "点击即可从你已添加的片源自动匹配高清线路播放";
        String d = item.description == null ? "" : item.description.trim();
        if (!d.isEmpty() && !TvCuratedHome.looksLikeMetadataSubtitle(d)) {
            return d;
        }
        String actor = item.actor == null ? "" : item.actor.trim();
        if (!actor.isEmpty()) {
            return "主演：" + actor;
        }
        return "点击即可从你已添加的片源自动匹配高清线路播放";
    }

    /**
     * Keep horizontal curated shelf focus free across visible slots 1–3 before shifting the row.
     * Scrolls only when the focused card moves right of slot 3 (resting it at slot 3) or left of
     * slot 1 (resting it at slot 1).
     */
    static int computeShelfScrollX(
            int currentScrollX, int cardLeft, int slotStepPx, int leftMarginPx, int maxScrollX) {
        int clampedMax = Math.max(0, maxScrollX);
        int baseScroll = Math.max(0, Math.min(clampedMax, currentScrollX));
        int step = Math.max(1, slotStepPx);
        int minComfort = baseScroll + leftMarginPx;
        int maxComfort = baseScroll + leftMarginPx + step * 2;
        if (cardLeft > maxComfort) {
            return Math.max(0, Math.min(clampedMax, cardLeft - (leftMarginPx + step * 2)));
        }
        if (cardLeft < minComfort) {
            return Math.max(0, Math.min(clampedMax, cardLeft - leftMarginPx));
        }
        return baseScroll;
    }

    static long curatedCatalogRefreshDelayMs(boolean live, boolean stale) {
        return 0L;
    }

    static boolean acceptHeroRepeat(int repeatCount, long elapsedMs) {
        return repeatCount == 0 || elapsedMs >= 140L;
    }

    static boolean carouselHandlesKey(int key, int count, int index, boolean leftDock) {
        if (count <= 1) return false;
        return key == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                || (key == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                        && resolveCuratedHeroLeftIndex(leftDock, index, count) >= 0);
    }

    static boolean shouldEagerLoadCuratedCard(
            boolean tvDevice, int scrollY, boolean firstShelf, int cardIndex) {
        if (!tvDevice || scrollY > 0) return true;
        return firstShelf && cardIndex >= 0 && cardIndex < 7;
    }

    static long curatedShelfHydrateDelayMs(boolean firstShelf) {
        return 0L;
    }

    private void buildCuratedShelf(
            LinearLayout parent,
            String headingText,
            String tagPrefix,
            List<Cms.Video> items,
            List<View> outCards,
            boolean firstShelf) {
        buildCuratedShelf(parent, headingText, tagPrefix, items, outCards, firstShelf, false);
    }

    private void buildCuratedShelf(
            LinearLayout parent,
            String headingText,
            String tagPrefix,
            List<Cms.Video> items,
            List<View> outCards,
            boolean firstShelf,
            boolean embeddedRight) {
        LinearLayout header = a.row();
        header.setMinimumHeight(a.dp(26));
        header.setGravity(Gravity.CENTER_VERTICAL);
        int headerLeftPad = embeddedRight ? a.dp(8) : tvContentLeftPadPx;
        if (fullBleedTvHero) {
            header.setPadding(headerLeftPad, 0, tvContentRightPadPx, 0);
        } else if (embeddedRight) {
            header.setPadding(headerLeftPad, 0, 0, 0);
        }
        TextView h = a.text(headingText, 18.5f, MainActivity.WHITE);
        h.setTypeface(null, Typeface.BOLD);
        single(h);
        header.addView(h);
        TextView sub = a.text("  ·  点击查看详情与片源", 12f, 0x99ebebf5);
        single(sub);
        header.addView(sub);
        parent.addView(header, new LinearLayout.LayoutParams(-1, -2));
        a.gap(parent, 10);

        final int shelfOverscanPx = a.dp(48);
        final int[] shelfRange = new int[] {Integer.MIN_VALUE, Integer.MIN_VALUE};
        final LinearLayout[] stripRef = new LinearLayout[1];
        final RegisteredShelf[] shelfRecordRef = new RegisteredShelf[1];
        final CuratedShelfViewport hsv =
                new CuratedShelfViewport(a) {
                    @Override
                    protected int computeScrollDeltaToGetChildRectOnScreen(Rect rect) {
                        return 0;
                    }

                    @Override
                    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
                        super.onScrollChanged(l, t, oldl, oldt);
                        LinearLayout s = stripRef[0];
                        if (l == oldl || s == null || getWidth() <= 0) return;
                        beginNavigation();
                        int oldFirst = shelfRange[0];
                        int oldLast = shelfRange[1];
                        int[] computed =
                                computeStripVisibleRange(
                                        s, l - shelfOverscanPx, l + getWidth() + shelfOverscanPx);
                        int first = computed[0];
                        int last = computed[1];
                        if (first != oldFirst || last != oldLast) {
                            shelfRange[0] = first;
                            shelfRange[1] = last;
                            if (shelfRecordRef[0] != null) shelfRecordRef[0].layoutDirty = false;
                            if (shouldUseHorizontalStripCulling(s.getChildCount())) {
                                s.invalidate();
                            }
                            if (navigationBusy) {
                                backfillState.markViewportChanged();
                                viewportPostersDeferred = true;
                            } else {
                                int[] delta = newlyVisibleIndices(oldFirst, oldLast, first, last);
                                if (delta.length > 0) {
                                    enqueueShelfIndices(s, delta);
                                    if (!backfillQueue.isEmpty() && pendingBackfill == null) {
                                        pumpBackfillQueue(backfillSerial, false);
                                    }
                                }
                            }
                        }
                    }
                };
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hsv.setClipChildren(false);
        hsv.setClipToPadding(false);
        hsv.setFocusable(false);

        final int leftPad =
                embeddedRight ? a.dp(8) : (fullBleedTvHero ? tvContentLeftPadPx : a.dp(2));
        final LinearLayout strip =
                new LinearLayout(a) {
                    @Override
                    protected void onLayout(boolean changed, int l, int t, int r, int b) {
                        super.onLayout(changed, l, t, r, b);
                        shelfRange[0] = Integer.MIN_VALUE;
                        shelfRange[1] = Integer.MIN_VALUE;
                        if (shelfRecordRef[0] != null) shelfRecordRef[0].layoutDirty = true;
                    }

                    @Override
                    protected void dispatchDraw(android.graphics.Canvas canvas) {
                        int vw = hsv.getWidth();
                        if (vw <= 0 || !shouldUseHorizontalStripCulling(getChildCount())) {
                            super.dispatchDraw(canvas);
                            return;
                        }
                        int sx = hsv.getScrollX();
                        int visLeft = sx - shelfOverscanPx;
                        int visRight = sx + vw + shelfOverscanPx;
                        long drawTime = getDrawingTime();
                        int first = -1, last = -1;
                        for (int i = 0, n = getChildCount(); i < n; i++) {
                            View c = getChildAt(i);
                            if (c.getVisibility() == View.GONE) continue;
                            if (c.getRight() < visLeft || c.getLeft() > visRight) continue;
                            if (first < 0) first = i;
                            last = i;
                            drawChild(canvas, c, drawTime);
                        }
                        shelfRange[0] = first;
                        shelfRange[1] = last;
                    }
                };
        strip.setOrientation(LinearLayout.HORIZONTAL);
        stripRef[0] = strip;
        RegisteredShelf record =
                new RegisteredShelf(hsv, strip, shelfRange, shelfOverscanPx, firstShelf);
        shelfRecordRef[0] = record;
        registeredShelves.add(record);
        strip.setClipChildren(false);
        strip.setClipToPadding(false);
        strip.setPadding(
                leftPad, a.dp(8), fullBleedTvHero ? tvContentRightPadPx : a.dp(12), a.dp(10));
        hsv.addView(strip, new android.widget.HorizontalScrollView.LayoutParams(-2, -2));
        parent.addView(hsv, new LinearLayout.LayoutParams(-1, -2));

        final int[] plannedScrollX = new int[] {0};
        final MotionSpring shelfScrollSpring = new MotionSpring(0f, 18.5f, 0.35f);
        final MotionLoop.Step[] shelfScrollStep = new MotionLoop.Step[1];
        hsv.holdPosition =
                () -> {
                    if (shelfScrollStep[0] != null) {
                        MotionLoop.remove(shelfScrollStep[0]);
                        shelfScrollStep[0] = null;
                    }
                    plannedScrollX[0] = hsv.getScrollX();
                    shelfScrollSpring.snap(plannedScrollX[0]);
                };
        strip.addOnAttachStateChangeListener(
                new View.OnAttachStateChangeListener() {
                    @Override
                    public void onViewAttachedToWindow(View v) {}

                    @Override
                    public void onViewDetachedFromWindow(View v) {
                        if (shelfScrollStep[0] != null) {
                            MotionLoop.remove(shelfScrollStep[0]);
                            shelfScrollStep[0] = null;
                        }
                    }
                });
        int cardW = Math.max(122, Math.min(156, posterWidth));
        int cardWPx = a.dp(cardW);
        int cardHPx = a.dp(cardW * 1.46f);
        int count = Math.min(14, items.size());
        boolean initialHero =
                firstShelf
                        && !a.layoutReady
                        && curatedHeroBtn != null
                        && a.current != null
                        && (a.current.focus == null
                                || a.current.focus.equals("home-curated-hero-play"));
        int initialCount = initialDramaCards(count, initialHero, a.windowWidth(), cardWPx);
        ShelfCardBuilder cardBuilder =
                i -> {
                    final int itemIdx = i;
                    final Cms.Video item = items.get(i);
                    LinearLayout card = a.vertical();
                    TvV17PosterCard.padHomePoster(a, card, cardWPx, cardHPx);
                    card.setGravity(Gravity.CENTER_HORIZONTAL);
                    card.setClipChildren(false);
                    card.setClipToPadding(false);

                    FrameLayout artWrap = new FrameLayout(a);
                    AmbientPoster art = new AmbientPoster();
                    art.curatedItem = item;
                    TvV17PosterCard.artwork(a, art);
                    artWrap.addView(art, new FrameLayout.LayoutParams(cardWPx, cardHPx));
                    TvV17PosterCard.attachDoubanBadge(a, artWrap, item);
                    card.addView(artWrap, new LinearLayout.LayoutParams(cardWPx, cardHPx));
                    int curScrollY = a.scroll == null ? 0 : a.scroll.getScrollY();
                    if (shouldEagerLoadCuratedCard(a.isTvDevice(), curScrollY, firstShelf, i)) {
                        art.requestCuratedArt();
                    }

                    TextView name = a.text(item.title, 13f, 0xffd0d4df);
                    int nameHeightPx = TvV17PosterCard.applyHomeCardTitleStyle(a, name);
                    single(name);
                    name.setPadding(a.dp(2), a.dp(7), a.dp(2), 0);
                    card.addView(name, new LinearLayout.LayoutParams(-1, nameHeightPx));

                    focusable(card, tagPrefix + ":" + i);
                    TvV17PosterCard.focus(a, card, name, false);
                    card.setContentDescription(item.title);
                    card.setOnClickListener(v -> openCuratedCard(item));
                    Runnable prewarmNearby =
                            () -> {
                                if (!active() || !card.hasFocus()) return;
                                for (int iNext = itemIdx + 1;
                                        iNext < Math.min(count, itemIdx + 3);
                                        iNext++) {
                                    Cms.Video next = items.get(iNext);
                                    if (next != null && next.poster != null)
                                        ImageLoader.preloadDiskCachedPoster(
                                                a,
                                                next.poster,
                                                TvV17PosterCard.focusedArtPixels(cardWPx),
                                                TvV17PosterCard.focusedArtPixels(cardHPx));
                                }
                            };
                    card.setOnFocusChangeListener(
                            (v, f) -> {
                                TvV17PosterCard.focus(a, card, name, f);
                                v.removeCallbacks(prewarmNearby);
                                if (f) {
                                    if (itemIdx >= initialCount - 2) hsv.completePendingCards();
                                    triggerFocusedCuratedPosterOnFocus(v, art);
                                    maybeFollowCardAmbient(art);
                                    scheduleHeroPreview(v, item, headingText, false);
                                    if (navigationBusy) finishFocusedWork(v, prewarmNearby);
                                    else v.postDelayed(prewarmNearby, HERO_FOCUS_DEBOUNCE_MS);
                                } else if (heroPreviewAnchorView == v) {
                                    cancelHeroPreview();
                                }
                                if (f && crossShelfTarget != v) {
                                    int stepPx =
                                            strip.getChildCount() >= 2
                                                            && strip.getChildAt(1).getLeft()
                                                                    > strip.getChildAt(0).getLeft()
                                                    ? (strip.getChildAt(1).getLeft()
                                                            - strip.getChildAt(0).getLeft())
                                                    : (v.getWidth() + a.dp(12));
                                    int maxScroll = Math.max(0, strip.getWidth() - hsv.getWidth());
                                    int refScroll =
                                            maxScroll == 0
                                                    ? 0
                                                    : Math.min(plannedScrollX[0], maxScroll);
                                    int targetX =
                                            computeShelfScrollX(
                                                    refScroll,
                                                    v.getLeft(),
                                                    stepPx,
                                                    leftPad,
                                                    maxScroll);
                                    if (targetX != plannedScrollX[0]
                                            || shelfScrollStep[0] != null) {
                                        plannedScrollX[0] = targetX;
                                        if (shouldSnapHorizontalShelfScroll(
                                                android.os.Build.VERSION.SDK_INT,
                                                a.reduced,
                                                navigationBusy)) {
                                            if (shelfScrollStep[0] != null) {
                                                MotionLoop.remove(shelfScrollStep[0]);
                                                shelfScrollStep[0] = null;
                                            }
                                            shelfScrollSpring.snap(targetX);
                                            hsv.scrollTo(targetX, 0);
                                        } else {
                                            if (shelfScrollStep[0] == null) {
                                                shelfScrollSpring.snap(hsv.getScrollX());
                                            }
                                            shelfScrollSpring.target(targetX);
                                            if (shelfScrollStep[0] == null
                                                    && shelfScrollSpring.step(0f)) {
                                                shelfScrollStep[0] =
                                                        dt -> {
                                                            if (!hsv.isAttachedToWindow()) {
                                                                shelfScrollStep[0] = null;
                                                                return false;
                                                            }
                                                            boolean moving =
                                                                    shelfScrollSpring.step(dt);
                                                            hsv.scrollTo(
                                                                    Math.max(
                                                                            0,
                                                                            Math.min(
                                                                                    Math.max(
                                                                                            0,
                                                                                            strip
                                                                                                            .getWidth()
                                                                                                    - hsv
                                                                                                            .getWidth()),
                                                                                    Math.round(
                                                                                            shelfScrollSpring
                                                                                                    .value))),
                                                                    0);
                                                            if (!moving) shelfScrollStep[0] = null;
                                                            return moving;
                                                        };
                                                MotionLoop.add(shelfScrollStep[0]);
                                            }
                                        }
                                    }
                                }
                            });
                    if (i == 0
                            && ambient != null
                            && (ambient.wanted == null || !ambient.wanted.isAttachedToWindow())) {
                        maybeFollowCardAmbient(art);
                    }
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                    if (i + 1 < count) lp.rightMargin = a.dp(12);
                    strip.addView(card, lp);
                    outCards.add(card);
                };
        for (int i = 0; i < initialCount; i++) cardBuilder.append(i);
        if (initialCount < count) {
            hsv.pendingCards =
                    () -> {
                        if (!active()
                                || !hsv.isAttachedToWindow()
                                || a.current == null
                                || !a.current.home
                                || a.current.retainedHome != this) return;
                        for (int i = initialCount; i < count; i++) cardBuilder.append(i);
                        wireNavigation();
                    };
            afterFirstDraw(
                    hsv,
                    () -> {
                        if (hsv.isAttachedToWindow()
                                && active()
                                && a.current != null
                                && a.current.retainedHome == this) hsv.completePendingCards();
                    });
        }
        hsv.addOnLayoutChangeListener(
                (view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
                    if (active()) resumeVisibleMissingPosters(strip);
                });
        if (a.isTvDevice() && (a.scroll == null || a.scroll.getScrollY() == 0)) {
            final int shelfTicket = ticket;
            Runnable hydrateTask =
                    () -> {
                        if (!active()
                                || shelfTicket != ticket
                                || a.current == null
                                || !a.current.home
                                || hasModalDialogOpen()) {
                            return;
                        }
                        resumeVisibleMissingPosters(strip);
                    };
            long hydrateDelay = curatedShelfHydrateDelayMs(firstShelf);
            if (hydrateDelay <= 0L) {
                strip.post(hydrateTask);
            } else {
                a.ui.postDelayed(hydrateTask, hydrateDelay);
            }
        }
    }

    void historySection() {
        if (a.isTvDevice() || historyHost == null) return;
        historyHost.removeAllViews();
        historyCards.clear();
        allHistory = null;
        List<WatchHistory.Entry> entries = a.displayWatchHistory();
        if (entries.isEmpty()) return;
        boolean compactStack = a.useBottomDock();
        LinearLayout section = a.vertical();
        section.setTag("home-history-section");
        section.setGravity(Gravity.TOP);
        section.setClipChildren(false);
        section.setClipToPadding(false);
        historyHost.addView(section, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout heading = a.row();
        heading.setClipChildren(false);
        heading.setClipToPadding(false);
        TextView historyTitle = a.text(a.isTvDevice() ? "继续观看" : "历史记录", 17, MainActivity.WHITE);
        historyTitle.setTag("home-history-title");
        historyTitle.setTypeface(null, Typeface.BOLD);
        heading.addView(historyTitle, new LinearLayout.LayoutParams(0, -2, 1));
        allHistory =
                pill(
                        "全部历史  ›",
                        "home-history-all",
                        () -> a.open(new MainActivity.Screen(a::historyPage), true));
        heading.addView(
                allHistory, new LinearLayout.LayoutParams(-2, a.dp(Math.round(30 * navScale))));
        section.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        a.gap(section, a.isTvDevice() ? 10 : 6);
        LinearLayout recent = compactStack ? a.vertical() : a.row();
        if (!compactStack) recent.setWeightSum(4);
        recent.setTag("home-history-list");
        recent.setClipChildren(false);
        recent.setClipToPadding(false);
        section.addView(recent, new LinearLayout.LayoutParams(-1, -2));
        int count = Math.min(4, entries.size());
        for (int i = 0; i < count; i++) {
            LinearLayout.LayoutParams cell =
                    compactStack
                            ? new LinearLayout.LayoutParams(-1, a.dp(72))
                            : new LinearLayout.LayoutParams(0, a.dp(72), 1);
            boolean last = i == count - 1;
            cell.rightMargin = a.dp(compactStack ? 0 : (last ? (4 - count) * 12 : 12));
            cell.bottomMargin = a.dp(compactStack && !last ? 10 : 0);
            final WatchHistory.Entry e = entries.get(i);
            LinearLayout card = a.row();
            card.setPadding(a.dp(10), a.dp(7), a.dp(14), a.dp(7));
            int cardResting = a.isTvDevice() ? 0xa4191f2b : 0xff222228;
            card.setBackground(a.bg(cardResting, a.isTvDevice() ? 16 : 14));
            ImageView image = new AmbientPoster();
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackground(a.bg(0xff303038, 8));
            image.setClipToOutline(true);
            LinearLayout.LayoutParams art = new LinearLayout.LayoutParams(a.dp(42), a.dp(60));
            art.rightMargin = a.dp(12);
            card.addView(image, art);
            a.poster(e.poster, image);
            LinearLayout info = a.vertical();
            info.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(info, new LinearLayout.LayoutParams(0, -1, 1));
            TextView name = a.text(e.title, 14.5f, MainActivity.WHITE);
            TvV17PosterCard.applyHomeCardTitleStyle(a, name);
            single(name);
            info.addView(name);
            a.gap(info, 5);
            TextView detail = a.text(a.historyLabel(e), 11.5f, MainActivity.MUTED);
            single(detail);
            info.addView(detail);
            a.gap(info, 8);
            FrameLayout track = new FrameLayout(a);
            track.setBackground(a.bg(0x38ffffff, 2));
            track.setClipToOutline(true);
            info.addView(track, new LinearLayout.LayoutParams(-1, a.dp(3)));
            View progress = new View(a);
            progress.setBackgroundColor(0xff0a84ff);
            float fraction =
                    e.duration > 0 ? Math.max(0, Math.min(1, e.position / (float) e.duration)) : 0;
            track.addView(progress, new FrameLayout.LayoutParams(0, -1));
            track.addOnLayoutChangeListener(
                    (v, l, t, r, b, ol, ot, or, ob) -> {
                        android.view.ViewGroup.LayoutParams p = progress.getLayoutParams();
                        int w = Math.round((r - l) * fraction);
                        if (p.width != w) {
                            p.width = w;
                            progress.setLayoutParams(p);
                        }
                    });
            focusable(card, "home-history:" + i);
            outline(card, false, a.isTvDevice() ? 16 : 14, cardResting);
            card.setContentDescription(e.title + "，" + a.historyLabel(e));
            card.setOnClickListener(v -> a.resumeHistory(e));
            card.setOnFocusChangeListener(
                    (v, f) -> {
                        outline(card, f, a.isTvDevice() ? 16 : 14, cardResting);
                        if (f) maybeFollowCardAmbient(image);
                        if (f && !a.reduced && a.config != null) {
                            v.postDelayed(
                                    () -> {
                                        if (v.hasFocus() && active() && a.config != null) {
                                            for (Cms.Site s : a.config.sites) {
                                                if (s.key.equals(e.site)) {
                                                    Cms.Video listing = new Cms.Video();
                                                    listing.id = e.id;
                                                    listing.title = e.title;
                                                    listing.poster = e.poster;
                                                    SourceController.prefetchDetail(a, s, listing);
                                                    break;
                                                }
                                            }
                                        }
                                    },
                                    500);
                        }
                    });
            if (i == 0
                    && ambient != null
                    && (ambient.wanted == null || !ambient.wanted.isAttachedToWindow()))
                maybeFollowCardAmbient(image);
            recent.addView(card, cell);
            historyCards.add(card);
        }
        a.gap(historyHost, a.isTvDevice() ? 22 : 4);
    }

    void renderSnapshot() {
        renderSnapshot(true);
    }

    private void renderSnapshot(boolean allowSourceRequest) {
        if (site != null && a.loadingGuard.releaseIfSiteMatches(site.key, ticket)) {
            a.prefs.edit().putString(Prefs.LOADING_SITE, "").apply();
        }
        state.snapshot = snapshot;
        boolean first = !state.initialized;
        if (first) {
            state.initialized = true;
            if (SourceController.isConfigOrNetdiskSite(site) && !snapshot.skip.isEmpty()) {
                state.category = snapshot.skip;
                if (!snapshot.videos.isEmpty()) {
                    Cms.Listing initial = new Cms.Listing();
                    initial.videos.addAll(snapshot.videos);
                    initial.pageCount = snapshot.pages;
                    state.categoryCache.put(snapshot.skip, initial);
                    state.categoryCacheTimes.put(snapshot.skip, snapshot.time);
                }
            } else {
                state.category = "";
            }
        }
        buildTabs();
        hydrateCategoryDiskCachesAsync();
        refreshSubscriptionHeroIfNeeded();
        boolean switchAnchorActive =
                pendingSwitchAnchor != null
                        && pendingSwitchAnchor.canApplyFocus(
                                ticket,
                                sourceSwitchSerial,
                                site == null ? "" : site.key,
                                hasModalDialogOpen());
        if (switchAnchorActive) {
            if (a.current != null) a.current.focus = "source-switcher";
        } else if (first && a.current != null && a.current.focus == null) {
            View initial = firstVisibleCuratedFocusTarget();
            if (initial == null) {
                initial = !historyCards.isEmpty() ? historyCards.get(0) : selectedTab();
            }
            if (initial != null && initial.getTag() != null) {
                a.current.focus = String.valueOf(initial.getTag());
                restoreFocus();
            }
        }
        if (state.ready) {
            drawGrid(false);
            if (switchAnchorActive) {
                alignSwitchAnchorIfActive(!snapshot.recommendationsPending);
            } else {
                restoreFocus();
            }
        } else if (!allowSourceRequest && !canRenderCachedCategory(state, snapshot)) {
            if (shouldAutoExpandCurrentLibrary()) {
                scheduleAutoOpenSourceLibrary();
            } else if (isSourceLibrarySectionVisible()) {
                status.setVisibility(View.GONE);
                offerSourceLibrary();
            } else {
                status.setVisibility(View.GONE);
            }
        } else {
            choose(state.category, false);
            if (switchAnchorActive) {
                alignSwitchAnchorIfActive(
                        snapshot != null && !snapshot.recommendationsPending && state.ready);
            }
        }
        if (allowSourceRequest && snapshot != null && !snapshot.categories.isEmpty()) {
            scheduleCategoryPrefetch(950L);
        }
    }

    static boolean canRenderCachedCategory(State state, Snapshot snapshot) {
        return state.category.isEmpty()
                ? !snapshot.recommendationsPending
                : state.selectedFilters.isEmpty()
                        && state.categoryCache.containsKey(state.category);
    }

    void reloadCurrentCategory() {
        if (!active() || site == null) return;
        cancelCategoryPrefetch(null);
        categoryCacheEpoch++;
        categoryPrefetchFailed.clear();
        categoryPrefetchedIds.clear();
        pendingSwrRevalidateCategories.clear();
        a.homeData.remove(site.key);
        state.categoryCache.clear();
        state.categoryCacheTimes.clear();
        final String targetCat = state.category == null ? "" : state.category;
        final String targetSiteKey = site.key;
        if (!a.privateMode && !targetCat.isEmpty()) {
            try {
                RequestScope.submit(
                        a.worker,
                        () -> {
                            try {
                                java.io.File catFile =
                                        categoryCacheFile(
                                                a.getCacheDir(), targetSiteKey, targetCat, false);
                                if (catFile != null && catFile.exists()) catFile.delete();
                            } catch (Throwable ignored) {
                            }
                        });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }
        if (state.category.isEmpty() && snapshot != null && !snapshot.skip.isEmpty()) {
            state.category = snapshot.skip;
        }
        if (state.category.isEmpty()) {
            a.refresh();
            return;
        }
        state.ready = false;
        busy = false;
        choose(state.category, false);
    }

    void buildTabs() {
        buildingTabs = true;
        filters.removeAllViews();
        filters.lines.clear();
        tabs.clear();
        tabIds.clear();
        boolean configSite = SourceController.isConfigOrNetdiskSite(site);
        boolean tv = a.isTvDevice();
        int tabIdx = 0;
        if (!configSite || snapshot.skip.isEmpty()) {
            addTab("推荐", "", tabIdx++);
        }
        int visible =
                tv
                        ? Math.min(128, snapshot.categories.size())
                        : configSite
                                ? Math.min(16, snapshot.categories.size())
                                : Math.min(4, snapshot.categories.size());
        for (int i = 0; i < visible; i++) {
            Cms.Category c = snapshot.categories.get(i);
            addTab(c.name, c.id, tabIdx++);
        }
        if (snapshot.categories.size() > visible) {
            TextView extra =
                    pill(
                            "更多分类",
                            "home-category-more",
                            () -> {
                                String[] names = new String[snapshot.categories.size()];
                                int selected = -1;
                                for (int i = 0; i < names.length; i++) {
                                    Cms.Category c = snapshot.categories.get(i);
                                    names[i] = c.name;
                                    if (c.id.equals(state.category)) selected = i;
                                }
                                new AppDialog.Builder(a)
                                        .setTitle("选择分类")
                                        .wrapChoices()
                                        .setSingleChoiceItems(
                                                names,
                                                selected,
                                                (d, n) ->
                                                        choose(snapshot.categories.get(n).id, true))
                                        .setNegativeButton("关闭", null)
                                        .show();
                            });
            extra.setOnFocusChangeListener((v, f) -> updateTabs());
            addTabView(extra);
        }
        if (!tv && !configSite) {
            addTabView(pill("筛选", "home-filters", this::showFilters));
        }
        updateTabs();
        wireNavigation();
        buildingTabs = false;
    }

    List<VideoFilters.Definition> filterDefinitions() {
        String category = state.category;
        if (category.isEmpty() && !snapshot.categories.isEmpty())
            category = snapshot.categories.get(0).id;
        Cms.Listing cachedCat = state.categoryCache.get(category);
        List<Cms.Video> pool =
                cachedCat != null && !cachedCat.videos.isEmpty()
                        ? cachedCat.videos
                        : (state.selectedFilters.isEmpty() && !state.videos.isEmpty()
                                ? state.videos
                                : snapshot.videos);
        List<VideoFilters.Definition> definitions =
                VideoFilters.definitions(snapshot.filterSchema, category, pool);
        if (site.supported())
            for (VideoFilters.Definition def : definitions) {
                if (!VideoFilters.allowedKey(def.key)) def.remote = false;
            }
        return definitions;
    }

    static final int TV_FILTER_TOGGLE_FOCUS_FILL = 0x94243854;
    static final int TV_FILTER_TOGGLE_ACTIVE_FOCUS_FILL = 0xaa2563eb;

    static boolean shouldToggleFiltersOnCategoryClick(
            boolean tvDevice, boolean isConfigOrNetdisk, String categoryId) {
        return tvDevice && !isConfigOrNetdisk && categoryId != null && !categoryId.isEmpty();
    }

    private boolean isReducedTransparency() {
        return a != null
                && a.prefs != null
                && a.prefs.getBoolean(Prefs.REDUCED_TRANSPARENCY, false);
    }

    void styleFilterToggle(boolean focused) {
        if (filterToggle == null) return;
        boolean hasActive = state != null && !state.selectedFilters.isEmpty();
        boolean tv = a.isTvDevice();
        boolean rt = tv && isReducedTransparency();
        int idleFill =
                rt
                        ? (hasActive ? 0xff1d4ed8 : 0xff222a36)
                        : (hasActive
                                ? (tv ? 0x7a2b7bf6 : 0xaa2563eb)
                                : (tv ? 0x26ffffff : 0x66344352));
        int focusFill =
                rt
                        ? (hasActive ? 0xff2563eb : 0xff354353)
                        : (tv
                                ? (hasActive
                                        ? TV_FILTER_TOGGLE_ACTIVE_FOCUS_FILL
                                        : TV_FILTER_TOGGLE_FOCUS_FILL)
                                : (hasActive ? 0xff3b82f6 : 0xff344452));
        FocusMotion.style(
                a,
                filterToggle,
                focused,
                idleFill,
                focusFill,
                17,
                hasActive ? Color.WHITE : (tv ? 0xffeef4fc : 0xffd7e2ed),
                Color.WHITE,
                true,
                tv ? 1.035f : 1.02f);
    }

    void updateFilterToggle() {
        if (filterToggle == null || state == null) return;
        boolean show = !SourceController.isConfigOrNetdiskSite(site);
        filterToggle.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        String base =
                state.selectedFilters.isEmpty() ? "筛选" : "筛选 · " + state.selectedFilters.size();
        filterToggle.setText(base);
        filterToggle.setContentDescription(
                base + "，按确认键" + (state.filtersExpanded ? "收起筛选" : "展开筛选"));
        styleFilterToggle(filterToggle.hasFocus());
    }

    static boolean isCategoryReturnEligible(
            String focusTag, boolean inCategory, boolean scrolledOrPastFirstRow) {
        if (!inCategory || !scrolledOrPastFirstRow || focusTag == null) return false;
        return focusTag.startsWith("home-video:")
                || "home-load-more".equals(focusTag)
                || "home-earlier".equals(focusTag);
    }

    boolean collapseExpandedFiltersOnBack() {
        if (!active() || !a.isTvDevice() || state == null || !state.filtersExpanded) {
            return false;
        }
        boolean wasApplying = applyingFilters;
        applyingFilters = true;
        try {
            state.filtersExpanded = false;
            if (inlineFilters != null) inlineFilters.render();
            updateTabs();
            wireNavigation();
            View tab = selectedTab();
            if (tab != null && tab.isShown()) {
                if (a.current != null && tab.getTag() != null) {
                    a.current.focus = String.valueOf(tab.getTag());
                }
                tab.requestFocus();
                scrollCategoryIntoView(tab);
            }
        } finally {
            applyingFilters = wasApplying;
        }
        return true;
    }

    boolean returnLibraryToCategories() {
        if (collapseExpandedFiltersOnBack()) return true;
        if (!active() || a.root == null || a.scroll == null) return false;
        View focus = a.getCurrentFocus();
        String tag = focus == null ? "" : String.valueOf(focus.getTag());
        if (!tag.startsWith("home-video:")
                && !"home-load-more".equals(tag)
                && !"home-earlier".equals(tag)) return false;
        View category = selectedTab();
        if (category == null || !category.isShown() || !category.requestFocus()) return false;
        if (a.current != null && category.getTag() != null)
            a.current.focus = String.valueOf(category.getTag());
        category.requestRectangleOnScreen(
                new android.graphics.Rect(0, 0, category.getWidth(), category.getHeight()), true);
        return true;
    }

    boolean canReturnToCategoriesOnUp() {
        if (!active() || !a.isTvDevice() || state == null || state.category.isEmpty()) {
            return false;
        }
        View focus = a.getCurrentFocus();
        if (focus == null || focus.getTag() == null) return false;
        String tag = String.valueOf(focus.getTag());
        boolean scrolled = a.scroll != null && a.scroll.getScrollY() > 0;
        boolean pastFirstRow = false;
        if (tag.startsWith("home-video:")) {
            try {
                int idx = Integer.parseInt(tag.substring("home-video:".length()));
                pastFirstRow = idx >= Math.max(1, COLUMNS);
            } catch (NumberFormatException ignored) {
            }
        } else if ("home-load-more".equals(tag)) {
            pastFirstRow = true;
        }
        return isCategoryReturnEligible(tag, true, scrolled || pastFirstRow);
    }

    void showFilters() {
        if (snapshot == null || SourceController.isConfigOrNetdiskSite(site)) return;
        if (a.isTvDevice()) {
            if (state.category.isEmpty() && !snapshot.categories.isEmpty()) {
                String firstCat = "";
                for (Cms.Category c : snapshot.categories) {
                    if (c != null && c.id != null && !c.id.isEmpty()) {
                        firstCat = c.id;
                        break;
                    }
                }
                if (firstCat.isEmpty()) {
                    a.toast("当前片源暂无可筛选的分类");
                    return;
                }
                boolean wasApplying = applyingFilters;
                applyingFilters = true;
                try {
                    state.ready = false;
                    busy = false;
                    choose(firstCat, false, true);
                    View target = inlineFilters != null ? inlineFilters.firstSelectedChip() : null;
                    if (target != null) {
                        if (a.current != null && target.getTag() != null) {
                            a.current.focus = String.valueOf(target.getTag());
                        }
                        target.requestFocus();
                    }
                } finally {
                    applyingFilters = wasApplying;
                }
                return;
            }
            if (state.category.isEmpty()) {
                a.toast("当前片源暂无可筛选的分类");
                return;
            }
            boolean wasApplying = applyingFilters;
            applyingFilters = true;
            try {
                state.filtersExpanded = !state.filtersExpanded;
                inlineFilters.render();
                updateTabs();
                wireNavigation();
                if (state.filtersExpanded) {
                    View target = inlineFilters.firstSelectedChip();
                    if (target != null) {
                        if (a.current != null && target.getTag() != null) {
                            a.current.focus = String.valueOf(target.getTag());
                        }
                        target.requestFocus();
                    }
                }
            } finally {
                applyingFilters = wasApplying;
            }
            return;
        }
        VideoFilterDialog.show(a, filterDefinitions(), state.selectedFilters, this::applyFilters);
    }

    void applyFilters() {
        String category = state.category;
        if (category.isEmpty()
                && !state.selectedFilters.isEmpty()
                && !snapshot.categories.isEmpty()) {
            category = snapshot.categories.get(0).id;
        }
        // A new filter starts at page one; detail/back keeps this exact state.
        View currentFocus = a.getCurrentFocus();
        String currentTag = currentFocus == null ? "" : String.valueOf(currentFocus.getTag());
        boolean fromSummaryReset = "home-filter-reset".equals(currentTag) && !state.filtersExpanded;
        String focusTag =
                currentTag.startsWith("home-filter:")
                                || ("home-filter-reset".equals(currentTag) && state.filtersExpanded)
                        ? currentTag
                        : a.isTvDevice()
                                ? (fromSummaryReset
                                        ? "home-video:0"
                                        : String.valueOf(selectedTab().getTag()))
                                : "home-filters";
        applyingFilters = true;
        try {
            if (fromSummaryReset && a.isTvDevice()) {
                selectedTab().requestFocus();
            }
            state.category = category;
            state.ready = false;
            busy = false;
            if (a.current != null) a.current.focus = focusTag;
            choose(category, false);
            if (fromSummaryReset && a.isTvDevice()) {
                View firstCard = a.root.findViewWithTag("home-video:0");
                if (firstCard != null) firstCard.requestFocus();
                else pendingFocus = "home-video:0";
            } else {
                View filter = a.root.findViewWithTag(focusTag);
                if (filter != null) {
                    filter.requestFocus();
                }
            }
        } finally {
            applyingFilters = false;
        }
    }

    /**
     * Pure-JVM TV category tab-focus debounce policy: keeps cached tab hops snappy while waiting
     * past normal remote tap cadence (150-300ms) before launching uncached spider HTTP calls,
     * preventing rapid D-pad sweeps from flooding and aborting HTTP/2 streams.
     */
    static long categoryFocusDebounceMs(boolean cached, boolean reduced) {
        if (cached) {
            return reduced ? 0L : 50L;
        }
        return 360L;
    }

    static boolean shouldRetrySilentEmptyCategory(
            boolean firstPage, boolean hasFilters, int videoCount, long remainingBudgetMs) {
        return firstPage && !hasFilters && videoCount == 0 && remainingBudgetMs > 4_000L;
    }

    private boolean isCategoryTabCached(String id) {
        if (snapshot == null || state == null) return false;
        if (id == null || id.isEmpty()) {
            return !snapshot.recommendationsPending;
        }
        return state.selectedFilters.isEmpty() && state.categoryCache.containsKey(id);
    }

    void addTab(String label, String id, int index) {
        TextView button =
                pill(
                        label,
                        "home-tab:" + index,
                        () -> {
                            if (pendingTabSwitch != null) {
                                a.ui.removeCallbacks(pendingTabSwitch);
                                pendingTabSwitch = null;
                            }
                            if (shouldToggleFiltersOnCategoryClick(
                                    a.isTvDevice(),
                                    SourceController.isConfigOrNetdiskSite(site),
                                    id)) {
                                if (id.equals(state.category)) {
                                    if (state.categoryFailed || (!state.ready && !busy)) {
                                        choose(id, true, state.filtersExpanded);
                                    } else {
                                        showFilters();
                                    }
                                } else {
                                    boolean wasApplying = applyingFilters;
                                    applyingFilters = true;
                                    try {
                                        choose(id, true, true);
                                        if (inlineFilters != null) {
                                            View target = inlineFilters.firstSelectedChip();
                                            if (target != null) {
                                                if (a.current != null && target.getTag() != null) {
                                                    a.current.focus =
                                                            String.valueOf(target.getTag());
                                                }
                                                target.requestFocus();
                                            }
                                        }
                                    } finally {
                                        applyingFilters = wasApplying;
                                    }
                                }
                                return;
                            }
                            choose(id, true);
                        });
        tabIds.put(button, id);
        button.setOnFocusChangeListener(
                (v, f) -> {
                    styleTab(button);
                    filters.invalidate();
                    if (!f) {
                        if (a.isTvDevice() && active() && filters != null) {
                            filters.post(
                                    () -> {
                                        if (active() && filters != null && !filters.hasFocus()) {
                                            View sel = selectedTab();
                                            if (sel != null) filters.selection.select(sel);
                                        }
                                    });
                        }
                        return;
                    }
                    if (buildingTabs || applyingFilters || !a.isTvDevice() || !active()) return;
                    filters.selection.select(button);
                    scrollCategoryIntoView(button);
                    if (pendingTabSwitch != null) {
                        a.ui.removeCallbacks(pendingTabSwitch);
                        pendingTabSwitch = null;
                    }
                    if (!id.equals(state.category)) {
                        long delayMs = categoryFocusDebounceMs(isCategoryTabCached(id), a.reduced);
                        if (delayMs <= 0L) {
                            choose(id, true);
                        } else {
                            pendingTabSwitch =
                                    () -> {
                                        pendingTabSwitch = null;
                                        if (button.hasFocus()
                                                && active()
                                                && !id.equals(state.category)) {
                                            choose(id, true);
                                        }
                                    };
                            a.ui.postDelayed(pendingTabSwitch, delayMs);
                        }
                    }
                });
        addTabView(button);
    }

    void addTabView(TextView button) {
        boolean tv = a.isTvDevice();
        button.setSingleLine(tv);
        button.setMaxLines(tv ? 1 : Integer.MAX_VALUE);
        button.setEllipsize(null);
        button.setMinHeight(a.dp(Math.round(34 * navScale)));
        int padH = a.dp(Math.round(15 * navScale));
        int padV = a.dp(Math.round(8 * navScale));
        button.setPadding(padH, padV, padH, padV);
        filters.addView(button, new android.view.ViewGroup.LayoutParams(-2, -2));
        tabs.add(button);
    }

    void styleTab(TextView b) {
        String id = tabIds.get(b);
        boolean selected = state.category.equals(id);
        styleCategory(b, selected);
        b.setContentDescription(b.getText());
    }

    void styleCategory(TextView b, boolean selected) {
        b.setSelected(selected);
        boolean tvFocused = a.isTvDevice() && b.hasFocus();
        FocusMotion.style(
                a,
                b,
                false,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                Math.round(17 * navScale),
                MainActivity.WHITE,
                MainActivity.WHITE,
                false,
                1f);
        b.setBackground(null);
        if (tvFocused) {
            b.setTextColor(Color.WHITE);
            b.setTypeface(null, Typeface.BOLD);
        } else if (selected) {
            b.setTextColor(Color.WHITE);
            b.setTypeface(null, Typeface.BOLD);
        } else {
            b.setTextColor(a.isTvDevice() ? 0xd0dbe4f2 : 0xffc8d0df);
            b.setTypeface(null, Typeface.NORMAL);
        }
        if (selected) {
            filters.selection.select(b);
            scrollCategoryIntoView(b);
        }
    }

    void scrollCategoryIntoView(View tab) {
        if (categoryScroll == null || tab == null) return;
        categoryScroll.post(
                () -> {
                    if (categoryScroll == null || !tab.isAttachedToWindow()) return;
                    View focus = a.getCurrentFocus();
                    if (tabs.contains(focus) ? focus != tab : !tab.isSelected()) return;
                    int vw = categoryScroll.getWidth();
                    if (vw <= 0) return;
                    int maxScroll = Math.max(0, filters.getWidth() - vw);
                    int desired =
                            tab.getWidth() >= vw
                                    ? tab.getLeft()
                                    : tab.getLeft() - (vw - tab.getWidth()) / 2;
                    int targetX = Math.max(0, Math.min(maxScroll, desired));
                    if (a.reduced) categoryScroll.scrollTo(targetX, 0);
                    else categoryScroll.smoothScrollTo(targetX, 0);
                });
    }

    void collapseFiltersForBrowsing() {
        if (!a.isTvDevice()
                || buildingTabs
                || applyingFilters
                || state == null
                || !state.filtersExpanded) return;
        state.filtersExpanded = false;
        if (inlineFilters != null) inlineFilters.render();
        updateTabs();
        wireNavigation();
        a.body.post(
                () -> {
                    if (!active()) return;
                    wireNavigation();
                    View focused = a.getCurrentFocus();
                    if (focused != null && a.scroll instanceof TvScrollView) {
                        ((TvScrollView) a.scroll).reveal(focused);
                    }
                });
    }

    void updateTabs() {
        for (View v : tabs) {
            TextView b = (TextView) v;
            if (tabIds.get(b) != null) styleTab(b);
            else if ("home-filters".equals(b.getTag())) {
                b.setText(
                        state.selectedFilters.isEmpty()
                                ? "筛选"
                                : "筛选 · " + state.selectedFilters.size());
                if (a.isTvDevice()) {
                    TvUiIcon.attach(
                            a,
                            b,
                            null,
                            state.filtersExpanded
                                    ? TvUiIcon.Kind.CHEVRON_UP
                                    : TvUiIcon.Kind.CHEVRON_DOWN,
                            11,
                            5);
                }
                b.setContentDescription((state.filtersExpanded ? "收起" : "展开") + "类型、国家地区、年份筛选");
            } else {
                boolean hidden = false;
                String name = "更多分类";
                int visibleLimit =
                        a.isTvDevice()
                                ? Math.min(128, snapshot.categories.size())
                                : (SourceController.isConfigOrNetdiskSite(site)
                                        ? Math.min(16, snapshot.categories.size())
                                        : 4);
                for (int i = visibleLimit; i < snapshot.categories.size(); i++)
                    if (snapshot.categories.get(i).id.equals(state.category)) {
                        hidden = true;
                        name = snapshot.categories.get(i).name;
                        break;
                    }
                b.setText(name);
                TvUiIcon.attach(a, b, null, TvUiIcon.Kind.CHEVRON_DOWN, 11, 5);
                if (hidden) styleCategory(b, true);
                else {
                    b.setSelected(false);
                    boolean tv = a.isTvDevice();
                    boolean rt = tv && isReducedTransparency();
                    FocusMotion.style(
                            a,
                            b,
                            b.hasFocus(),
                            tv ? (rt ? 0xff222a36 : 0x26ffffff) : 0xff24242b,
                            tv ? (rt ? 0xff354353 : TV_FILTER_TOGGLE_FOCUS_FILL) : 0xff36363e,
                            Math.round(17 * navScale),
                            MainActivity.WHITE,
                            MainActivity.WHITE,
                            true,
                            1.02f);
                }
            }
        }
        if (inlineFilters != null) inlineFilters.render();
        updateFilterToggle();
    }

    View selectedTab() {
        for (View v : tabs) if (tabIds.containsKey(v) && v.isSelected()) return v;
        for (View v : tabs) if ("home-category-more".equals(v.getTag()) && v.isSelected()) return v;
        return tabs.isEmpty() ? source : tabs.get(0);
    }

    void chooseFromInlineFilterCategory(String categoryId) {
        if (categoryId == null || categoryId.isEmpty() || state == null) return;
        if (categoryId.equals(state.category)) return;
        String focusTag = InlineFilters.CATEGORY_CHIP_TAG_PREFIX + categoryId;
        boolean wasApplying = applyingFilters;
        applyingFilters = true;
        try {
            if (a.current != null) a.current.focus = focusTag;
            choose(categoryId, true, true);
            View chip = inlineFilters != null ? inlineFilters.findViewWithTag(focusTag) : null;
            if (chip == null && inlineFilters != null) {
                chip = inlineFilters.firstSelectedChip();
            }
            if (chip != null) chip.requestFocus();
        } finally {
            applyingFilters = wasApplying;
        }
    }

    void choose(String category, boolean user) {
        choose(category, user, false);
    }

    void choose(String category, boolean user, boolean keepFiltersExpanded) {
        if (category.equals(state.category) && (state.ready || busy)) return;
        a.cancelPageRequests();
        a.cancelDetailPrefetch();
        cancelCategoryPrefetch(category);
        replaceLoadWatchdog(null);
        request++;
        busy = false;
        state.categoryFailed = false;
        boolean categoryChanged = !state.category.equals(category);
        if (categoryChanged) {
            state.selectedFilters.clear();
            state.activeFilterNote = "";
            state.activeFilterLocalFallback = false;
        }
        if (state.selectedFilters.isEmpty()) {
            state.activeFilterNote = "";
            state.activeFilterLocalFallback = false;
        }
        state.category = category;
        if (a.isTvDevice()) {
            if (category.isEmpty() || SourceController.isConfigOrNetdiskSite(site)) {
                state.filtersExpanded = false;
            } else if (keepFiltersExpanded) {
                state.filtersExpanded = true;
            } else if (categoryChanged) {
                state.filtersExpanded = false;
            }
        }
        state.ready = false;
        state.videos.clear();
        state.windowStart = 0;
        state.page = 1;
        state.pages = 1;
        pendingFocus = null;
        if (pendingTabSwitch != null) {
            a.ui.removeCallbacks(pendingTabSwitch);
            pendingTabSwitch = null;
        }
        cancelPendingLoadedPageTask(true);
        cancelGrid();
        if (a.isTvDevice() && a.scroll != null) {
            int contentTop = content.getTop();
            if (content.isAttachedToWindow()) {
                try {
                    Rect rect = new Rect();
                    a.scroll.offsetDescendantRectToMyCoords(content, rect);
                    contentTop = rect.top;
                } catch (IllegalArgumentException ignored) {
                }
            }
            int minNeeded =
                    Math.max(
                            a.dp(420),
                            Math.max(
                                    a.scroll.getHeight() - a.dp(80),
                                    a.scroll.getScrollY()
                                            + a.scroll.getHeight()
                                            - contentTop
                                            + a.dp(24)));
            if (content.getMinimumHeight() < minNeeded) {
                content.setMinimumHeight(minNeeded);
            }
        }
        clearGrid();
        more.setVisibility(View.GONE);
        updateTabs();
        wireNavigation();
        if (user && !keepFiltersExpanded) {
            View tab = selectedTab();
            if (a.current != null) {
                a.current.focus = String.valueOf(tab.getTag());
            }
            if (!tab.hasFocus()) {
                if (a.isTvDevice() && a.scroll instanceof TvScrollView) {
                    ((TvScrollView) a.scroll).suppressNextReveal = true;
                }
                tab.requestFocus();
            }
            if (a.isTvDevice()) {
                scrollCategoryIntoView(tab);
            } else {
                if (a.current != null) a.current.scroll = 0;
                View bar = categoryScroll != null ? categoryScroll : filters;
                bar.requestRectangleOnScreen(
                        new Rect(0, -a.dp(8), bar.getWidth(), bar.getHeight()), false);
            }
        } else if (keepFiltersExpanded && a.isTvDevice()) {
            scrollCategoryIntoView(selectedTab());
        }
        if (category.isEmpty() && snapshot.recommendationsPending) {
            loadHome();
        } else if (category.isEmpty()) {
            state.videos.addAll(
                    VideoFilters.apply(
                            snapshot.videos, filterDefinitions(), state.selectedFilters));
            state.pages = snapshot.skip.isEmpty() ? 1 : snapshot.pages;
            state.ready = true;
            drawGrid(false);
            if (!user && !keepFiltersExpanded) restoreFocus();
        } else if (state.selectedFilters.isEmpty() && state.categoryCache.containsKey(category)) {
            Cms.Listing cached = state.categoryCache.get(category);
            state.videos.addAll(cached.videos);
            state.pages = Math.max(1, cached.pageCount);
            state.ready = true;
            drawGrid(false);
            if (!user && !keepFiltersExpanded) restoreFocus();
            Long cachedAt = state.categoryCacheTimes.get(category);
            if (cachedAt == null
                    || System.currentTimeMillis() - cachedAt >= CATEGORY_PREFETCH_FRESH_MS) {
                if (!pendingSwrRevalidateCategories.contains(category)) {
                    pendingSwrRevalidateCategories.addFirst(category);
                }
            }
            scheduleCategoryPrefetch(650L);
        } else loadCategory(true);
    }

    void loadCategory(boolean first) {
        if (busy || snapshot == null) return;
        final boolean explicitWindowAdvance = !first && nextLoadExplicitWindowAdvance;
        nextLoadExplicitWindowAdvance = false;
        final Cms.Site reqSite = site;
        if (reqSite == null) return;
        String category = state.category.isEmpty() ? snapshot.skip : state.category;
        if (category.isEmpty()) return;
        busy = true;
        state.categoryFailed = false;
        int token = ++request;
        int page = first ? 1 : state.page + 1;
        List<VideoFilters.Definition> definitions = filterDefinitions();
        Map<String, String> selections = new LinkedHashMap<>(state.selectedFilters);
        final VideoFilters.SubCategoryMatch subMatch =
                VideoFilters.resolveMatchingSubCategory(
                        snapshot.categories, category, definitions, selections);
        final String effectiveCategory = subMatch != null ? subMatch.categoryId : category;
        final String satisfiedDim = subMatch != null ? subMatch.satisfiedDimension : null;
        Map<String, String> remoteFilters =
                VideoFilters.remoteValues(definitions, selections, reqSite.supported());
        if (satisfiedDim != null && !reqSite.supported()) {
            remoteFilters.remove(satisfiedDim);
        } else if (satisfiedDim != null) {
            remoteFilters.remove(satisfiedDim);
        }
        final Cms.Listing unfilteredBaseline = first ? state.categoryCache.get(category) : null;
        if (first) {
            if (status.getVisibility() != View.VISIBLE) status.setVisibility(View.VISIBLE);
            status.setText(selections.isEmpty() ? "正在读取分类…" : "正在按筛选条件加载…");
        } else if (selections.isEmpty() && status.getVisibility() != View.GONE) {
            status.setVisibility(View.GONE);
        }
        if (more.getVisibility() != View.GONE && !more.hasFocus()) {
            more.setVisibility(View.GONE);
        }
        final boolean traceLoadMore = !first && a.isTvDevice();
        final long loadMoreStartNs = traceLoadMore ? System.nanoTime() : 0L;
        if (traceLoadMore) a.logHomePerfBg("load_more", "start", -1L);
        DetailRequest timing = new DetailRequest("MovieCategoryTiming");
        final java.util.concurrent.atomic.AtomicBoolean catSettled =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<Thread> catWorker =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>>
                catFutureRef = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<?>>
                catWedgeCheckRef = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.ScheduledFuture<?> catWatchdog =
                LIBRARY_WATCHDOG.schedule(
                        () -> {
                            if (!catSettled.compareAndSet(false, true)) return;
                            java.util.concurrent.Future<?> f = catFutureRef.get();
                            if (f != null) f.cancel(true);
                            final Thread timedOutWorker = catWorker.get();
                            if (timedOutWorker != null) {
                                catWedgeCheckRef.set(
                                        LIBRARY_WATCHDOG.schedule(
                                                () -> {
                                                    if (catWorker.get() == timedOutWorker) {
                                                        SourceGate.markWedged(timedOutWorker);
                                                    }
                                                },
                                                400L,
                                                java.util.concurrent.TimeUnit.MILLISECONDS));
                            }
                            AppLog.w(
                                    "HomeScreen",
                                    "loadCategory watchdog timed out for " + reqSite.key,
                                    null);
                            a.ui.post(
                                    () -> {
                                        if (traceLoadMore) {
                                            a.logHomePerfBg(
                                                    "load_more",
                                                    "end",
                                                    Math.max(
                                                            0L,
                                                            (System.nanoTime() - loadMoreStartNs)
                                                                    / 1_000_000L),
                                                    0L);
                                        }
                                        if (token == request) busy = false;
                                        if (!active() || token != request || reqSite != site)
                                            return;
                                        state.categoryFailed = true;
                                        status.setVisibility(View.VISIBLE);
                                        status.setText("分类响应超时，请重试或切换其他线路");
                                        more.setText("重新加载");
                                        more.setVisibility(View.VISIBLE);
                                        wireNavigation();
                                        if (pendingSwitchAnchor != null
                                                && pendingSwitchAnchor.canApplyFocus(
                                                        ticket,
                                                        sourceSwitchSerial,
                                                        site == null ? "" : site.key,
                                                        hasModalDialogOpen())) {
                                            alignSwitchAnchorIfActive(true);
                                        }
                                    });
                        },
                        LIBRARY_CATEGORY_BUDGET_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
        replaceLoadWatchdog(catWatchdog);
        java.util.concurrent.Future<?> catFuture =
                a.submitPage(
                        () -> {
                            catWorker.set(Thread.currentThread());
                            RequestScope.configureSearchBudget(LIBRARY_CATEGORY_BUDGET_MS, true);
                            try {
                                timing.dispatched = android.os.SystemClock.elapsedRealtime();
                                SourceEngine engine = null;
                                Cms.Listing list = null;
                                boolean fromCoalescedPrefetch = false;
                                if (first && selections.isEmpty() && subMatch == null) {
                                    CategoryPrefetchFlight inflight = activeCategoryPrefetch;
                                    if (inflight != null
                                            && !inflight.cancelled
                                            && reqSite.key.equals(inflight.siteKey)
                                            && category.equals(inflight.categoryId)) {
                                        if (!inflight.started) {
                                            cancelPrefetchFlight(inflight, false);
                                        } else {
                                            long waitMs =
                                                    Math.min(
                                                            10_000L,
                                                            Math.max(
                                                                    500L,
                                                                    RequestScope
                                                                            .remainingBudgetMs()));
                                            boolean completed =
                                                    inflight.done.await(
                                                            waitMs,
                                                            java.util.concurrent.TimeUnit
                                                                    .MILLISECONDS);
                                            RequestScope.checkCurrent();
                                            if (!completed) {
                                                Thread stuck = inflight.workerThread;
                                                cancelPrefetchFlight(inflight, false);
                                                if (stuck != null) SourceGate.markWedged(stuck);
                                                throw new java.io.IOException("分类响应超时，请重试或切换其他线路");
                                            }
                                            if (inflight.listing != null
                                                    && !inflight.listing.videos.isEmpty()) {
                                                list = inflight.listing;
                                                fromCoalescedPrefetch = true;
                                                timing.engineReady =
                                                        android.os.SystemClock.elapsedRealtime();
                                                timing.returned = timing.engineReady;
                                            }
                                        }
                                    }
                                }
                                if (list == null) {
                                    engine = a.engine(reqSite);
                                    final SourceEngine activeEngine = engine;
                                    timing.engineReady = android.os.SystemClock.elapsedRealtime();
                                    long[] phases = new long[2];
                                    String raw =
                                            SourceGate.measured(
                                                    phases,
                                                    () ->
                                                            activeEngine.category(
                                                                    effectiveCategory,
                                                                    page,
                                                                    remoteFilters));
                                    timing.returned = android.os.SystemClock.elapsedRealtime();
                                    timing.gateWaitNanos = phases[0];
                                    timing.delegateNanos = phases[1];
                                    RequestScope.checkCurrent();
                                    list = Cms.listing(raw);
                                    clean(list.videos);
                                    // Some CatVod spiders swallow transient HTTP/2 RST_STREAM or
                                    // read resets and return "{}" / {"list":[]} on page 1; retry
                                    // once cleanly if we were not cancelled and still have ample
                                    // budget.
                                    if (shouldRetrySilentEmptyCategory(
                                            first,
                                            !selections.isEmpty(),
                                            list.videos.size(),
                                            RequestScope.remainingBudgetMs())) {
                                        try {
                                            Thread.sleep(220L);
                                        } catch (InterruptedException ie) {
                                            Thread.currentThread().interrupt();
                                            throw ie;
                                        }
                                        RequestScope.checkCurrent();
                                        String retryRaw =
                                                SourceGate.measured(
                                                        phases,
                                                        () ->
                                                                activeEngine.category(
                                                                        effectiveCategory,
                                                                        page,
                                                                        remoteFilters));
                                        timing.returned = android.os.SystemClock.elapsedRealtime();
                                        timing.gateWaitNanos = phases[0];
                                        timing.delegateNanos = phases[1];
                                        RequestScope.checkCurrent();
                                        Cms.Listing retryList = Cms.listing(retryRaw);
                                        clean(retryList.videos);
                                        if (!retryList.videos.isEmpty()) {
                                            list = retryList;
                                        }
                                    }
                                }
                                if (first
                                        && !fromCoalescedPrefetch
                                        && !a.privateMode
                                        && selections.isEmpty()
                                        && !list.videos.isEmpty()) {
                                    Cms.Listing diskCopy = new Cms.Listing();
                                    diskCopy.videos.addAll(list.videos);
                                    diskCopy.pageCount =
                                            resolveEffectivePageCount(
                                                    1,
                                                    list.pageCount,
                                                    list.pageCountExplicit,
                                                    list.videos.size(),
                                                    MIN_IMPLICIT_PAGE_PROBE_ITEMS);
                                    diskCopy.pageCountExplicit = list.pageCountExplicit;
                                    writeDiskCategoryCache(
                                            a.getCacheDir(), reqSite.key, category, diskCopy);
                                }
                                int received = list.videos.size();
                                boolean remoteIgnored =
                                        !selections.isEmpty()
                                                && !remoteFilters.isEmpty()
                                                && ((first
                                                                && subMatch == null
                                                                && unfilteredBaseline != null
                                                                && VideoFilters.isIdenticalListing(
                                                                        unfilteredBaseline.videos,
                                                                        list.videos))
                                                        || !VideoFilters.looksSourceHonored(
                                                                list.videos,
                                                                definitions,
                                                                selections));
                                List<Cms.Video> matching =
                                        new ArrayList<>(
                                                remoteIgnored
                                                        ? VideoFilters.applyAll(
                                                                list.videos,
                                                                definitions,
                                                                selections,
                                                                satisfiedDim)
                                                        : VideoFilters.applyExcluding(
                                                                list.videos,
                                                                definitions,
                                                                selections,
                                                                satisfiedDim));
                                int resolvedPage = page;
                                int resolvedPageCount =
                                        resolveEffectivePageCount(
                                                page,
                                                list.pageCount,
                                                list.pageCountExplicit,
                                                received,
                                                MIN_IMPLICIT_PAGE_PROBE_ITEMS);
                                boolean localScan =
                                        !selections.isEmpty()
                                                && (remoteIgnored
                                                        || VideoFilters.hasLocalExcluding(
                                                                definitions,
                                                                selections,
                                                                satisfiedDim));
                                boolean sawMetadata =
                                        VideoFilters.hasAnyFilterableMetadata(list.videos);
                                int scanned = 1;
                                int targetMin = Math.max(COLUMNS, Math.min(12, COLUMNS * 2));
                                while (localScan
                                        && matching.size() < targetMin
                                        && received > 0
                                        && resolvedPage < resolvedPageCount
                                        && scanned < 6) {
                                    if (engine == null) engine = a.engine(reqSite);
                                    int nextPage = resolvedPage + 1;
                                    String extraRaw =
                                            engine.category(
                                                    effectiveCategory, nextPage, remoteFilters);
                                    RequestScope.checkCurrent();
                                    Cms.Listing extra = Cms.listing(extraRaw);
                                    clean(extra.videos);
                                    if (extra.videos.isEmpty()) {
                                        resolvedPageCount = resolvedPage;
                                        break;
                                    }
                                    if (!sawMetadata) {
                                        sawMetadata =
                                                VideoFilters.hasAnyFilterableMetadata(extra.videos);
                                    }
                                    resolvedPage = nextPage;
                                    resolvedPageCount =
                                            resolveEffectivePageCount(
                                                    resolvedPage,
                                                    extra.pageCount,
                                                    extra.pageCountExplicit,
                                                    extra.videos.size(),
                                                    MIN_IMPLICIT_PAGE_PROBE_ITEMS);
                                    matching.addAll(
                                            remoteIgnored
                                                    ? VideoFilters.applyAll(
                                                            extra.videos,
                                                            definitions,
                                                            selections,
                                                            satisfiedDim)
                                                    : VideoFilters.applyExcluding(
                                                            extra.videos,
                                                            definitions,
                                                            selections,
                                                            satisfiedDim));
                                    scanned++;
                                }
                                final int finalPage = resolvedPage;
                                final int finalPageCount = resolvedPageCount;
                                final boolean finalPageCountExplicit = list.pageCountExplicit;
                                final boolean finalLocalFallback = localScan;
                                final String filterNote;
                                if (selections.isEmpty()) {
                                    filterNote = "";
                                } else if (subMatch != null && !localScan) {
                                    filterNote = "已切换至「" + subMatch.categoryName + "」子分类筛选";
                                } else if (remoteIgnored && !sawMetadata && matching.isEmpty()) {
                                    filterNote = "当前片源未响应筛选且列表缺少年代/地区信息，建议切换分类或全局搜索";
                                } else if (remoteIgnored) {
                                    filterNote = "片源未响应服务端筛选，已按影片资料本地筛选（已扫描至第 " + finalPage + " 页）";
                                } else if (localScan && !sawMetadata && matching.isEmpty()) {
                                    filterNote = "当前片源列表未返回类型/地区/年份字段，建议切换分类或使用全局搜索";
                                } else if (localScan) {
                                    filterNote =
                                            (subMatch != null
                                                            ? "已按「"
                                                                    + subMatch.categoryName
                                                                    + "」与影片资料筛选"
                                                            : "已按影片资料本地筛选")
                                                    + "（已扫描至第 "
                                                    + finalPage
                                                    + " 页）";
                                } else {
                                    filterNote = "已按片源筛选条件加载";
                                }
                                timing.parsed = android.os.SystemClock.elapsedRealtime();
                                catWatchdog.cancel(false);
                                if (!catSettled.compareAndSet(false, true)) return;
                                a.ui.post(
                                        () -> {
                                            if (token != request || reqSite != site) {
                                                if (traceLoadMore) {
                                                    a.logHomePerfBg(
                                                            "load_more",
                                                            "end",
                                                            Math.max(
                                                                    0L,
                                                                    (System.nanoTime()
                                                                                    - loadMoreStartNs)
                                                                            / 1_000_000L),
                                                            0L);
                                                }
                                                return;
                                            }
                                            if (!active()) {
                                                busy = false;
                                                if (traceLoadMore) {
                                                    a.logHomePerfBg(
                                                            "load_more",
                                                            "end",
                                                            Math.max(
                                                                    0L,
                                                                    (System.nanoTime()
                                                                                    - loadMoreStartNs)
                                                                            / 1_000_000L),
                                                            0L);
                                                }
                                                return;
                                            }
                                            final Runnable applyLoadedPage =
                                                    () -> {
                                                        if (token == request) busy = false;
                                                        if (!active()
                                                                || token != request
                                                                || reqSite != site) {
                                                            if (traceLoadMore) {
                                                                a.logHomePerfBg(
                                                                        "load_more",
                                                                        "end",
                                                                        Math.max(
                                                                                0L,
                                                                                (System.nanoTime()
                                                                                                - loadMoreStartNs)
                                                                                        / 1_000_000L),
                                                                        0L);
                                                            }
                                                            return;
                                                        }
                                                        final long applyUiStartNs =
                                                                traceLoadMore
                                                                        ? System.nanoTime()
                                                                        : 0L;
                                                        int previous = state.videos.size();
                                                        boolean focusMore = more.hasFocus();
                                                        Set<String> ids = new HashSet<>();
                                                        for (Cms.Video v : state.videos)
                                                            ids.add(v.id);
                                                        int added = 0;
                                                        for (Cms.Video v : matching)
                                                            if (ids.add(v.id)) {
                                                                state.videos.add(v);
                                                                added++;
                                                            }
                                                        int oldWindow = state.windowStart;
                                                        state.windowStart =
                                                                computeNextWindowStart(
                                                                        oldWindow,
                                                                        windowSize(),
                                                                        previous,
                                                                        state.videos.size(),
                                                                        explicitWindowAdvance
                                                                                || focusMore);
                                                        boolean changedWindow =
                                                                oldWindow != state.windowStart;
                                                        int focusIndex =
                                                                changedWindow
                                                                        ? state.windowStart
                                                                        : previous;
                                                        int changedPageCount =
                                                                (!first
                                                                                && added == 0
                                                                                && selections
                                                                                        .isEmpty())
                                                                        ? finalPage
                                                                        : finalPageCount;
                                                        state.page = finalPage;
                                                        state.pages = changedPageCount;
                                                        state.activeFilterNote = filterNote;
                                                        state.activeFilterLocalFallback =
                                                                finalLocalFallback;
                                                        state.ready = true;
                                                        if (first
                                                                && selections.isEmpty()
                                                                && !state.videos.isEmpty()) {
                                                            Cms.Listing cached = new Cms.Listing();
                                                            cached.videos.addAll(state.videos);
                                                            cached.pageCount = state.pages;
                                                            cached.pageCountExplicit =
                                                                    finalPageCountExplicit;
                                                            state.categoryCache.put(
                                                                    category, cached);
                                                            state.categoryCacheTimes.put(
                                                                    category,
                                                                    System.currentTimeMillis());
                                                            categoryPrefetchFailed.remove(category);
                                                        }
                                                        // Keep focus on the button until the first
                                                        // new card exists, and restore focus to the
                                                        // start of a flipped window so focus never
                                                        // falls back to top tabs.
                                                        pendingFocus =
                                                                !first
                                                                                && (focusMore
                                                                                        || changedWindow)
                                                                        ? "home-video:" + focusIndex
                                                                        : null;
                                                        drawGrid(!first && !changedWindow);
                                                        if (first
                                                                && a.isTvDevice()
                                                                && state.filtersExpanded
                                                                && inlineFilters != null) {
                                                            inlineFilters.render();
                                                            wireNavigation();
                                                        }
                                                        if (first
                                                                && selections.isEmpty()
                                                                && state.videos.isEmpty()
                                                                && (panSearchWorkbench == null
                                                                        || panSearchWorkbench
                                                                                        .getVisibility()
                                                                                != View.VISIBLE)) {
                                                            more.setText("重新加载");
                                                            more.setVisibility(View.VISIBLE);
                                                            wireNavigation();
                                                        }
                                                        if (activeHeroFromSubscription
                                                                && (activeHeroList == null
                                                                        || activeHeroList
                                                                                .isEmpty())) {
                                                            refreshSubscriptionHeroIfNeeded();
                                                        }
                                                        if (changedWindow) {
                                                            a.smoothHomeScroll(0);
                                                        }
                                                        content.postOnAnimation(timing::ready);
                                                        if (pendingSwitchAnchor != null
                                                                && pendingSwitchAnchor
                                                                        .canApplyFocus(
                                                                                ticket,
                                                                                sourceSwitchSerial,
                                                                                site == null
                                                                                        ? ""
                                                                                        : site.key,
                                                                                hasModalDialogOpen())) {
                                                            alignSwitchAnchorIfActive(true);
                                                        } else if (first
                                                                && a.current != null
                                                                && a.current.focus != null
                                                                && a.current.focus.startsWith(
                                                                        "home-video:")) {
                                                            restoreFocus();
                                                        }
                                                        if (first) {
                                                            scheduleCategoryPrefetch(750L);
                                                        }
                                                        if (traceLoadMore) {
                                                            long uiUs =
                                                                    Math.max(
                                                                            0L,
                                                                            (System.nanoTime()
                                                                                            - applyUiStartNs)
                                                                                    / 1000L);
                                                            long wallMs =
                                                                    Math.max(
                                                                            0L,
                                                                            (System.nanoTime()
                                                                                            - loadMoreStartNs)
                                                                                    / 1_000_000L);
                                                            a.logHomePerfBg(
                                                                    "load_more",
                                                                    "end",
                                                                    wallMs,
                                                                    uiUs);
                                                        }
                                                    };
                                            boolean willChangeWindow =
                                                    !first
                                                            && state != null
                                                            && state.videos.size()
                                                                    >= state.windowStart
                                                                            + windowSize()
                                                            && (explicitWindowAdvance
                                                                    || (more != null
                                                                            && more.hasFocus()));
                                            if (!first
                                                    && a.isTvDevice()
                                                    && (rapidNavBurstActive
                                                            || (willChangeWindow && navigationBusy))
                                                    && (more == null || !more.hasFocus())) {
                                                pendingLoadedPageTask = applyLoadedPage;
                                                if (!navigationBusy) {
                                                    flushPendingLoadedPageTask();
                                                }
                                            } else {
                                                pendingLoadedPageTask = null;
                                                applyLoadedPage.run();
                                            }
                                        });
                            } catch (Throwable e) {
                                catWatchdog.cancel(false);
                                if (!catSettled.compareAndSet(false, true)) return;
                                AppLog.w("HomeScreen", "loadCategory failed for " + reqSite.key, e);
                                a.ui.post(
                                        () -> {
                                            if (traceLoadMore) {
                                                a.logHomePerfBg(
                                                        "load_more",
                                                        "end",
                                                        Math.max(
                                                                0L,
                                                                (System.nanoTime()
                                                                                - loadMoreStartNs)
                                                                        / 1_000_000L),
                                                        0L);
                                            }
                                            if (token == request) busy = false;
                                            if (!active() || token != request || reqSite != site)
                                                return;
                                            state.categoryFailed = true;
                                            status.setVisibility(View.VISIBLE);
                                            status.setText(a.message(e));
                                            more.setText("重新加载");
                                            more.setVisibility(View.VISIBLE);
                                            wireNavigation();
                                            if (pendingSwitchAnchor != null
                                                    && pendingSwitchAnchor.canApplyFocus(
                                                            ticket,
                                                            sourceSwitchSerial,
                                                            site == null ? "" : site.key,
                                                            hasModalDialogOpen())) {
                                                alignSwitchAnchorIfActive(true);
                                            }
                                        });
                            } finally {
                                catWatchdog.cancel(false);
                                catWorker.set(null);
                                java.util.concurrent.ScheduledFuture<?> wc =
                                        catWedgeCheckRef.getAndSet(null);
                                if (wc != null) wc.cancel(false);
                            }
                        });
        catFutureRef.set(catFuture);
    }

    static void clean(List<Cms.Video> videos) {
        Set<String> ids = new HashSet<>();
        Iterator<Cms.Video> it = videos.iterator();
        while (it.hasNext()) {
            Cms.Video v = it.next();
            if (v == null || v.id == null || v.id.trim().isEmpty() || !ids.add(v.id)) {
                it.remove();
            }
        }
    }

    void cancelGrid() {
        gridEpoch++;
        pendingGridPausedForNav = false;
        if (pendingGrid != null) {
            a.ui.removeCallbacks(pendingGrid);
            content.removeCallbacks(pendingGrid);
        }
        pendingGrid = null;
    }

    void clearGrid() {
        for (int i = 0; i < content.getChildCount(); i++) {
            android.view.ViewGroup row = (android.view.ViewGroup) content.getChildAt(i);
            for (int j = 0; j < row.getChildCount(); j++)
                if (row.getChildAt(j) instanceof android.view.ViewGroup) {
                    android.view.ViewGroup card = (android.view.ViewGroup) row.getChildAt(j);
                    if (card.getChildCount() > 0) card.getChildAt(0).setTag(null);
                }
        }
        content.removeAllViews();
        rows.clear();
    }

    static int resolveWindowCap(boolean tvDevice, boolean lowRamTv) {
        if (!tvDevice) return MAX_RETAINED_CARDS;
        return lowRamTv ? LOW_RAM_TV_RETAINED_CARDS : MAX_RETAINED_CARDS;
    }

    int windowSize() {
        int cap = resolveWindowCap(a != null && a.isTvDevice(), a != null && a.isLowRamTv());
        return Math.max(COLUMNS, (cap / COLUMNS) * COLUMNS);
    }

    int windowEnd() {
        return Math.min(state.videos.size(), state.windowStart + windowSize());
    }

    int totalWindowRows() {
        if (state == null) return rows.size();
        int count = Math.max(0, windowEnd() - state.windowStart);
        int cols = Math.max(1, COLUMNS);
        return Math.max(rows.size(), (count + cols - 1) / cols);
    }

    static int computeNextWindowStart(
            int oldWindowStart,
            int windowSize,
            int previousSize,
            int newSize,
            boolean allowWindowAdvance) {
        int safeOld = Math.max(0, oldWindowStart);
        int safeWindow = Math.max(1, windowSize);
        if (!allowWindowAdvance || newSize <= previousSize) return safeOld;
        int currentWindowEnd = safeOld + safeWindow;
        if (previousSize < currentWindowEnd) return safeOld;
        return currentWindowEnd;
    }

    static boolean shouldProactivelyPrefetchNextPage(
            boolean tvDevice,
            int focusedRow,
            int totalWindowRows,
            int distanceToBottomPx,
            int thresholdPx) {
        if (totalWindowRows <= 0) return false;
        if (focusedRow >= 1 && focusedRow >= Math.max(1, totalWindowRows - 4)) return true;
        if (tvDevice) return false;
        return focusedRow != 0 && distanceToBottomPx >= 0 && distanceToBottomPx <= thresholdPx;
    }

    static int resolveEffectivePageCount(
            int page,
            int reportedPageCount,
            boolean pageCountExplicit,
            int received,
            int minFullPageItems) {
        int safePage = Math.max(1, page);
        if (received <= 0) return safePage;
        int effective = Math.max(safePage, reportedPageCount);
        if (!pageCountExplicit
                && effective <= safePage
                && received >= Math.max(1, minFullPageItems)) {
            return safePage + 1;
        }
        return effective;
    }

    void showWindow(int start) {
        if (busy || start < 0 || start >= state.videos.size()) return;
        state.windowStart = start;
        pendingFocus = "home-video:" + start;
        if (a.current != null) a.current.focus = pendingFocus;
        drawGrid(false);
        a.smoothHomeScroll(0);
    }

    void drawGrid(boolean append) {
        cancelGrid();
        int existing = state.windowStart;
        for (List<View> row : rows) existing += row.size();
        if (!append) {
            clearGrid();
            existing = state.windowStart;
        }
        updateEarlier();
        if (existing < windowEnd()) a.learnTitles(state.videos.subList(existing, windowEnd()));
        boolean hasFilters = !state.selectedFilters.isEmpty();
        boolean showPanWorkbench =
                !hasFilters
                        && state.videos.isEmpty()
                        && PanSearchSupport.isSearchOnlyEmptyState(
                                site, snapshot != null ? snapshot.categories : null, state.videos);
        if (showPanWorkbench && panSearchWorkbench != null) {
            status.setVisibility(View.GONE);
            renderPanSearchWorkbench();
        } else {
            if (panSearchWorkbench != null) {
                panSearchWorkbench.setVisibility(View.GONE);
                panSearchWorkbench.removeAllViews();
            }
            if (!hasFilters) {
                status.setText("这个分类暂无内容，可切换其他分类或使用全局搜索。");
                status.setVisibility(state.videos.isEmpty() ? View.VISIBLE : View.GONE);
            } else if (state.videos.isEmpty()) {
                String note = state.activeFilterNote == null ? "" : state.activeFilterNote.trim();
                status.setText(
                        note.isEmpty()
                                ? "当前已读取的影片没有匹配结果，可继续加载下一页或调整筛选条件。"
                                : note + " · 暂无匹配影片，可点击下方继续筛选或调整条件。");
                status.setVisibility(View.VISIBLE);
            } else {
                String note = state.activeFilterNote == null ? "" : state.activeFilterNote.trim();
                status.setText(
                        note.isEmpty()
                                ? "已筛选出 " + state.videos.size() + " 部影片"
                                : note + " · 已匹配 " + state.videos.size() + " 部影片");
                status.setVisibility(View.VISIBLE);
            }
        }
        // Hiding the focused button would hand focus to the first tab and jump to the top.
        if (pendingFocus == null || !more.hasFocus()) more.setVisibility(View.GONE);
        appendCards(existing, gridEpoch, !append);
    }

    /**
     * Renders a 10-foot TV D-pad focusable in-site search workbench when the user opens a
     * search-only pan-search source (盘搜 / 剧搜 / 聚搜 / 网盘搜索) that has no static home feed.
     */
    private void renderPanSearchWorkbench() {
        if (panSearchWorkbench == null || site == null) return;
        panSearchWorkbench.removeAllViews();
        panSearchWorkbench.setVisibility(View.VISIBLE);

        LinearLayout card = a.vertical();
        card.setClipChildren(false);
        card.setClipToPadding(false);
        card.setPadding(a.dp(24), a.dp(22), a.dp(24), a.dp(22));
        card.setBackground(TvV17Surface.rounded(TvV17Theme.SURFACE_CARD, a.dp(18), 0, 0));

        TextView heading = a.text("网盘搜索源 · " + site.name, 20f, TvV17Theme.TEXT);
        heading.setTypeface(null, Typeface.BOLD);
        card.addView(heading);

        TextView desc = a.text("该片源不展示固定首页片单，按确认键直接在此片源内搜索片名即可解析播放。", 13.5f, TvV17Theme.MUTED);
        desc.setPadding(0, a.dp(6), 0, a.dp(16));
        card.addView(desc);

        LinearLayout actionRow = a.row();
        actionRow.setClipChildren(false);
        actionRow.setClipToPadding(false);

        final TextView primarySearch =
                pill("在此源内搜索", "pan-search-primary", () -> a.openSiteSearch(site, ""));
        primarySearch.setId(View.generateViewId());
        primarySearch.setPadding(a.dp(20), a.dp(11), a.dp(20), a.dp(11));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(-2, -2);
        pLp.rightMargin = a.dp(12);
        actionRow.addView(primarySearch, pLp);

        final TextView globalSearch =
                pill("全站聚合搜索", "pan-search-global", () -> a.globalSearchDialog());
        globalSearch.setId(View.generateViewId());
        globalSearch.setPadding(a.dp(18), a.dp(11), a.dp(18), a.dp(11));
        actionRow.addView(globalSearch, new LinearLayout.LayoutParams(-2, -2));

        primarySearch.setNextFocusRightId(globalSearch.getId());
        globalSearch.setNextFocusLeftId(primarySearch.getId());
        card.addView(actionRow, new LinearLayout.LayoutParams(-1, -2));

        TextView hotLabel = a.text("快捷搜片", 12.5f, TvV17Theme.MUTED);
        hotLabel.setPadding(0, a.dp(16), 0, a.dp(8));
        card.addView(hotLabel);

        List<String> suggestions = new ArrayList<>();
        try {
            if (a.prefs != null) {
                org.json.JSONArray arr =
                        new org.json.JSONArray(
                                a.prefs.getString(Prefs.GLOBAL_SEARCH_HISTORY, "[]"));
                for (int i = 0; i < arr.length() && suggestions.size() < 4; i++) {
                    String r = arr.optString(i, "").trim();
                    if (!r.isEmpty() && !suggestions.contains(r)) suggestions.add(r);
                }
            }
        } catch (Throwable ignored) {
        }
        for (String term : PanSearchSupport.defaultSearchSuggestions()) {
            if (!suggestions.contains(term)) suggestions.add(term);
            if (suggestions.size() >= 6) break;
        }

        LinearLayout chipRow = a.row();
        chipRow.setClipChildren(false);
        chipRow.setClipToPadding(false);
        List<View> chipViews = new ArrayList<>(suggestions.size());
        for (int i = 0; i < suggestions.size(); i++) {
            final String term = suggestions.get(i);
            TextView chip = pill(term, "pan-search-chip:" + i, () -> a.openSiteSearch(site, term));
            chip.setId(View.generateViewId());
            chip.setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
            if (i + 1 < suggestions.size()) cLp.rightMargin = a.dp(10);
            chipRow.addView(chip, cLp);
            chipViews.add(chip);
        }
        for (int i = 0; i < chipViews.size(); i++) {
            View cur = chipViews.get(i);
            if (i > 0) cur.setNextFocusLeftId(chipViews.get(i - 1).getId());
            if (i + 1 < chipViews.size()) cur.setNextFocusRightId(chipViews.get(i + 1).getId());
            cur.setNextFocusUpId(primarySearch.getId());
        }
        if (!chipViews.isEmpty()) {
            primarySearch.setNextFocusDownId(chipViews.get(0).getId());
            globalSearch.setNextFocusDownId(chipViews.get(0).getId());
        }
        card.addView(chipRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = a.dp(12);
        cardLp.bottomMargin = a.dp(16);
        panSearchWorkbench.addView(card, cardLp);
    }

    /** Moves focus to the card awaited after "加载更多", once it is laid out. */
    void resolvePendingFocus(boolean finished) {
        if (pendingFocus == null) return;
        View target = a.root.findViewWithTag(pendingFocus);
        if (target == null && finished && !rows.isEmpty()) {
            List<View> last = rows.get(rows.size() - 1);
            target = last.isEmpty() ? null : last.get(0);
        }
        if (target == null) return;
        pendingFocus = null;
        final View card = target;
        if (card.isLaidOut()) card.requestFocus();
        else
            card.addOnLayoutChangeListener(
                    new View.OnLayoutChangeListener() {
                        public void onLayoutChange(
                                View v,
                                int l,
                                int t,
                                int r,
                                int b,
                                int ol,
                                int ot,
                                int or,
                                int ob) {
                            v.removeOnLayoutChangeListener(this);
                            if (active() && v.isAttachedToWindow()) v.requestFocus();
                            if (pendingGrid == null) updateMore();
                        }
                    });
    }

    void updateEarlier() {
        if (state == null) return;
        // Hiding the pressed button before its destination receives focus can select a category.
        if (state.windowStart > 0) earlier.setVisibility(View.VISIBLE);
        else if (!earlier.hasFocus()) earlier.setVisibility(View.GONE);
    }

    /** Keeps "加载更多" hidden during normal browsing (only shown as retry on failure). */
    void updateMore() {
        updateEarlier();
        if (state != null
                && (state.categoryFailed
                        || (!state.ready && "重新加载".equals(String.valueOf(more.getText()))))) {
            if (!"重新加载".equals(String.valueOf(more.getText()))) more.setText("重新加载");
            if (more.getVisibility() != View.VISIBLE) more.setVisibility(View.VISIBLE);
            return;
        }
        if (!more.hasFocus() && more.getVisibility() != View.GONE) {
            more.setVisibility(View.GONE);
        }
    }

    /** Shows an explicit "继续筛选下一页" action when active filtering has more server pages. */
    void updateFilterContinueButton() {
        if (state == null || more == null || state.categoryFailed) return;
        if (state.ready
                && !state.selectedFilters.isEmpty()
                && state.page < state.pages
                && state.videos.size() < Math.max(COLUMNS, Math.min(12, COLUMNS * 2))) {
            more.setText("继续筛选下一页");
            more.setVisibility(View.VISIBLE);
        }
    }

    boolean renderedWindowComplete() {
        int rendered = 0;
        for (List<View> row : rows) rendered += row.size();
        return rendered >= windowEnd() - state.windowStart;
    }

    void maybeAutoLoadMore() {
        if (!active()
                || busy
                || state == null
                || !state.ready
                || state.categoryFailed
                || snapshot == null
                || !renderedWindowComplete()) return;
        if (windowEnd() < state.videos.size()) {
            showWindow(state.windowStart + windowSize());
            return;
        }
        if (state.page < state.pages) {
            loadCategory(false);
        }
    }

    void maybePrefetchNextPage() {
        if (!active()
                || busy
                || state == null
                || !state.ready
                || state.categoryFailed
                || snapshot == null
                || pendingGrid != null
                || !renderedWindowComplete()) return;
        // Proactive background prefetch never wipes or flips the current window while browsing.
        if (windowEnd() < state.videos.size()) return;
        if (state.videos.size() >= state.windowStart + windowSize()) return;
        if (state.page < state.pages) {
            nextLoadExplicitWindowAdvance = false;
            loadCategory(false);
        }
    }

    static boolean shouldDeferGridCardPosterLoad(
            boolean tvDevice, int localRow, boolean navigating) {
        if (!tvDevice) return false;
        return localRow >= 4 || (navigating && localRow >= 3);
    }

    static boolean shouldPauseIncrementalGridAppend(
            boolean tvDevice,
            boolean navigating,
            int focusedRow,
            int renderedRows,
            int minInitialRows) {
        if (!tvDevice || !navigating) return false;
        if (renderedRows < Math.max(1, minInitialRows)) return false;
        return focusedRow < 0 || renderedRows >= focusedRow + 3;
    }

    private int focusedLibraryRowIndex() {
        View cur = a.getCurrentFocus();
        if (cur == null) return -1;
        for (int r = 0; r < rows.size(); r++) {
            if (rows.get(r).contains(cur)) return r;
        }
        return -1;
    }

    private void resumePausedGridIfNeeded() {
        if (!pendingGridPausedForNav || pendingGrid == null || navigationBusy || !active()) return;
        resumePausedGridNow();
    }

    private void resumePausedGridIfNearFocus(int focusedRow) {
        if (!pendingGridPausedForNav || pendingGrid == null || !active()) return;
        if (shouldPauseIncrementalGridAppend(
                a.isTvDevice(), navigationBusy, focusedRow, rows.size(), 5)) {
            return;
        }
        resumePausedGridNow();
    }

    private void resumePausedGridNow() {
        pendingGridPausedForNav = false;
        final Runnable nextBatch = pendingGrid;
        final int epoch = gridEpoch;
        if (content != null && content.isAttachedToWindow()) {
            content.postOnAnimation(
                    () -> {
                        if (active() && epoch == gridEpoch && !pendingGridPausedForNav) {
                            a.ui.post(nextBatch);
                        }
                    });
        } else {
            a.ui.post(nextBatch);
        }
    }

    private boolean flushNextGridRowForFocus() {
        if (pendingGrid == null || !active()) return false;
        int beforeRows = rows.size();
        pendingGridPausedForNav = false;
        forceGridRowAppend = true;
        try {
            int guard = 0;
            while (pendingGrid != null && rows.size() <= beforeRows && guard < 4) {
                Runnable next = pendingGrid;
                pendingGrid = null;
                next.run();
                guard++;
            }
        } finally {
            forceGridRowAppend = false;
        }
        return rows.size() > beforeRows;
    }

    void appendCards(int start, int epoch, boolean restore) {
        pendingGrid = null;
        if (!active() || epoch != gridEpoch) return;
        int end = start;
        boolean tvOffscreenInitial =
                a.isTvDevice() && start == 0 && (a.scroll == null || a.scroll.getScrollY() == 0);
        int batchCount =
                forceGridRowAppend
                        ? Math.max(COLUMNS, COLUMNS - (start % COLUMNS))
                        : (tvOffscreenInitial
                                ? Math.min(COLUMNS, 3)
                                : (start == 0 ? Math.max(COLUMNS * 2, 10) : Math.max(COLUMNS, 5)));
        long budgetNs =
                forceGridRowAppend
                        ? Long.MAX_VALUE
                        : (tvOffscreenInitial ? 4000000L : (start == 0 ? 12000000L : 5000000L));
        int atomicRowCap = a.isLowRamTv() ? Math.min(COLUMNS, 4) : COLUMNS;
        int minAtomicEnd =
                (!tvOffscreenInitial && start == 0) ? Math.min(windowEnd(), atomicRowCap) : start;
        long batchStarted = System.nanoTime();
        for (int index = start; index < windowEnd() && index < start + batchCount; index++) {
            int column = (index - state.windowStart) % COLUMNS;
            LinearLayout row;
            List<View> focusRow;
            if (column == 0) {
                row = a.row();
                row.setGravity(Gravity.TOP);
                row.setClipChildren(false);
                row.setClipToPadding(false);
                row.setPadding(0, a.dp(6), 0, a.dp(22));
                content.addView(row);
                focusRow = new ArrayList<>();
                rows.add(focusRow);
                for (int c = 0; c < COLUMNS; c++) {
                    LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -2, 1);
                    cell.rightMargin = a.dp(c == COLUMNS - 1 ? 0 : 14);
                    row.addView(new View(a), cell);
                }
            } else {
                row = (LinearLayout) content.getChildAt(content.getChildCount() - 1);
                focusRow = rows.get(rows.size() - 1);
            }
            android.view.ViewGroup.LayoutParams size = row.getChildAt(column).getLayoutParams();
            row.removeViewAt(column);
            View card = card(state.videos.get(index), index);
            row.addView(card, column, size);
            focusRow.add(card);
            end = index + 1;
            if (!forceGridRowAppend
                    && end >= minAtomicEnd
                    && System.nanoTime() - batchStarted >= budgetNs) break;
        }
        if (MainActivity.isHomePerfLogEnabled()) {
            long nowNs = System.nanoTime();
            long relMs = a.perfHomeElapsedMs(nowNs);
            android.util.Log.d(
                    "MarcoHomePerf",
                    "grid_batch t_ms="
                            + relMs
                            + " start="
                            + start
                            + " end="
                            + end
                            + " rows="
                            + rows.size()
                            + " cost_us="
                            + ((nowNs - batchStarted) / 1000L)
                            + " nav="
                            + navigationBusy
                            + " forced="
                            + forceGridRowAppend);
        }
        if (end < windowEnd()) {
            wireGridRowsFrom(Math.max(0, (start - state.windowStart) / COLUMNS - 1));
            resolvePendingFocus(false);
            if (restore
                    && a.current != null
                    && a.current.focus != null
                    && a.current.focus.startsWith("home-video:")
                    && a.root != null
                    && a.root.findViewWithTag(a.current.focus) != null) {
                restoreFocus();
            }
            final int next = end;
            pendingGrid = () -> appendCards(next, epoch, restore);
            Runnable nextBatch = pendingGrid;
            if (!forceGridRowAppend
                    && shouldPauseIncrementalGridAppend(
                            a.isTvDevice(),
                            navigationBusy,
                            focusedLibraryRowIndex(),
                            rows.size(),
                            5)) {
                pendingGridPausedForNav = true;
            } else {
                pendingGridPausedForNav = false;
                if (!forceGridRowAppend) {
                    content.postOnAnimation(
                            () -> {
                                if (active() && epoch == gridEpoch && !pendingGridPausedForNav) {
                                    a.ui.post(nextBatch);
                                }
                            });
                } else {
                    pendingGridPausedForNav = navigationBusy;
                }
            }
        } else {
            pendingGridPausedForNav = false;
            int wireStartRow = Math.max(0, (start - state.windowStart) / Math.max(1, COLUMNS) - 1);
            wireNavigation(wireStartRow);
            resolvePendingFocus(true);
            boolean moreShownBefore = more.isShown();
            updateMore();
            updateFilterContinueButton();
            if (more.isShown() != moreShownBefore) {
                wireNavigation(rows.isEmpty() ? 0 : rows.size() - 1);
            }
            if (restore
                    && a.current != null
                    && a.current.focus != null
                    && a.current.focus.startsWith("home-video:")) restoreFocus();
            if (a.isTvDevice()
                    && shouldProactivelyPrefetchNextPage(
                            true,
                            focusedLibraryRowIndex(),
                            totalWindowRows(),
                            -1,
                            autoLoadMoreThresholdPx)) {
                maybePrefetchNextPage();
            }
        }
    }

    View card(Cms.Video video, int index) {
        return card(video, index, false);
    }

    private View card(Cms.Video video, int index, boolean homeModule) {
        LinearLayout card = a.vertical();
        int cardWPx = a.dp(posterWidth);
        int cardHPx = a.dp(posterWidth * 1.5f);
        if (a.isTvDevice()) TvV17PosterCard.padHomePoster(a, card, cardWPx, cardHPx);
        else card.setPadding(a.dp(4), a.dp(4), a.dp(4), a.dp(4));
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setClipChildren(false);
        card.setClipToPadding(false);
        ImageView art = new AmbientPoster();
        if (a.isTvDevice()) TvV17PosterCard.artwork(a, art);
        else {
            art.setScaleType(ImageView.ScaleType.CENTER_CROP);
            art.setBackground(a.bg(0xff25252d, 10));
            art.setClipToOutline(true);
        }
        boolean showDoubanBadge =
                homeModule || !SourceController.isConfigOrNetdiskActionCard(site, video);
        FrameLayout artWrap =
                TvV17PosterCard.wrapArtworkWithDoubanBadge(a, art, video, showDoubanBadge);
        android.view.ViewGroup.LayoutParams artLp = art.getLayoutParams();
        if (artLp != null) {
            artLp.width = cardWPx;
            artLp.height = cardHPx;
            art.setLayoutParams(artLp);
        }
        card.addView(artWrap, new LinearLayout.LayoutParams(cardWPx, cardHPx));
        int cardLocalRow = Math.max(0, (index - state.windowStart) / Math.max(1, COLUMNS));
        if (!homeModule
                && shouldDeferGridCardPosterLoad(a.isTvDevice(), cardLocalRow, navigationBusy)) {
            String normalizedPoster = ImageLoader.normalizeArtworkAddress(video.poster);
            android.graphics.Bitmap memHit =
                    ImageLoader.peekMemoryCachedPoster(a, normalizedPoster, cardWPx, cardHPx);
            if (memHit != null && !memHit.isRecycled()) {
                art.setTag(normalizedPoster);
                art.setImageBitmap(memHit);
                if (a.isTvDevice()) TvV17PosterCard.onPosterBitmapBound(art, memHit);
            } else {
                art.setTag(normalizedPoster);
                backfillState.markViewportChanged();
                viewportPostersDeferred = true;
            }
        } else {
            a.poster(video.poster, art);
        }
        TextView title = a.text(video.title, 13, 0xffc8c8d0);
        int titleHeightPx = TvV17PosterCard.applyHomeCardTitleStyle(a, title);
        single(title);
        title.setPadding(a.dp(2), a.dp(7), a.dp(2), 0);
        card.addView(title, new LinearLayout.LayoutParams(-1, titleHeightPx));
        if (homeModule) {
            focusable(card, "home-module-video:" + index);
            TvV17PosterCard.focus(a, card, title, false);
            card.setContentDescription(video.title);
            card.setOnFocusChangeListener(
                    (v, focused) -> TvV17PosterCard.focus(a, card, title, focused));
            card.setOnClickListener(v -> openCuratedCard(video));
            return card;
        }
        focusable(card, "home-video:" + index);
        if (a.isTvDevice()) {
            TvV17PosterCard.focus(a, card, title, false);
        } else outline(card, false, 13, Color.TRANSPARENT);
        card.setContentDescription(video.title);
        card.setOnClickListener(
                v ->
                        TvEpisodeFirstPaint.fromClick(
                                () -> {
                                    ImmersivePoster.primePendingDetailArtwork(a, video);
                                    a.openListing(site, video);
                                }));
        final int cardLocalRowStatic =
                Math.max(0, (index - state.windowStart) / Math.max(1, COLUMNS));
        card.setOnFocusChangeListener(
                (v, f) -> {
                    if (a.isTvDevice()) TvV17PosterCard.focus(a, card, title, f);
                    else {
                        outline(card, f, 13, Color.TRANSPARENT);
                        title.setTextColor(f ? Color.WHITE : 0xffc8c8d0);
                    }
                    if (f) {
                        if (posterNeedsLoad(art)) {
                            triggerFocusedPosterOnFocus(v, art);
                        }
                        if (!(isRapidKeyNavigating() && a.isTvDevice())) {
                            maybeFollowCardAmbient(art);
                        }
                        collapseFiltersForBrowsing();
                        if (fullBleedTvHero
                                && heroBackdropStageHeightPx > 0
                                && cardLocalRowStatic == 0
                                && (a.scroll == null
                                        || a.scroll.getScrollY() < heroBackdropStageHeightPx)
                                && !SourceController.isConfigOrNetdiskActionCard(site, video)) {
                            String libEyebrow =
                                    (site != null
                                                    && site.name != null
                                                    && !site.name.trim().isEmpty())
                                            ? ("片库 · " + site.name.trim())
                                            : "片库";
                            scheduleHeroPreview(v, video, libEyebrow, true);
                        }
                        resumePausedGridIfNearFocus(cardLocalRowStatic);
                        if (shouldProactivelyPrefetchNextPage(
                                a.isTvDevice(),
                                cardLocalRowStatic,
                                totalWindowRows(),
                                -1,
                                autoLoadMoreThresholdPx)) {
                            maybePrefetchNextPage();
                            if ((busy || pendingGrid != null) && a.isTvDevice()) {
                                pendingAutoLoadMoreOnSettle = true;
                            }
                        }
                        if (!(a.scroll instanceof TvScrollView)) {
                            v.requestRectangleOnScreen(
                                    new Rect(0, -a.dp(8), v.getWidth(), v.getHeight() + a.dp(10)),
                                    false);
                        }
                        if (!a.reduced) {
                            finishFocusedWork(
                                    v,
                                    () -> {
                                        if (v.hasFocus() && active() && !navigationBusy) {
                                            SourceController.prefetchDetail(a, site, video);
                                        }
                                    });
                        }
                    } else if (heroPreviewAnchorView == v) {
                        cancelHeroPreview();
                    }
                });
        if (index == 0
                && ambient != null
                && (ambient.wanted == null || !ambient.wanted.isAttachedToWindow()))
            maybeFollowCardAmbient(art);
        return card;
    }

    void outline(View view, boolean focused, int radius, int color) {
        FocusMotion.style(
                a,
                view,
                focused,
                color,
                color,
                radius,
                MainActivity.WHITE,
                MainActivity.WHITE,
                true,
                view instanceof TextView ? 1.02f : 1.035f);
    }

    void single(TextView text) {
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.END);
    }

    void focusable(View view, String tag) {
        view.setTag(tag);
        view.setId(View.generateViewId());
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.setClickable(true);
        a.pressFeedback(view);
    }

    TextView pill(String label, String tag, Runnable action) {
        TextView b = a.text(label, 12f * navScale, MainActivity.WHITE);
        single(b);
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        int padH = a.dp(Math.round(15 * navScale));
        int radius = Math.round(18 * navScale);
        b.setPadding(padH, 0, padH, 0);
        focusable(b, tag);
        b.setOnClickListener(v -> action.run());
        if (a.isTvDevice()) {
            boolean rt = isReducedTransparency();
            int idleBg = rt ? 0xff222a36 : 0x26ffffff;
            int focusBg = rt ? 0xff354353 : TV_FILTER_TOGGLE_FOCUS_FILL;
            FocusMotion.style(
                    a, b, false, idleBg, focusBg, radius, 0xffe8eef7, Color.WHITE, true, 1f);
            b.setOnFocusChangeListener(
                    (v, f) -> {
                        boolean curRt = isReducedTransparency();
                        FocusMotion.style(
                                a,
                                b,
                                f,
                                curRt ? 0xff222a36 : 0x26ffffff,
                                curRt ? 0xff354353 : TV_FILTER_TOGGLE_FOCUS_FILL,
                                radius,
                                0xffe8eef7,
                                Color.WHITE,
                                true,
                                1f);
                    });
        } else {
            b.setBackground(a.bg(0xff24242b, radius));
            b.setOnFocusChangeListener((v, f) -> outline(b, f, radius, 0xff24242b));
        }
        return b;
    }

    void horizontal(List<View> line) {
        for (int i = 0; i < line.size(); i++) {
            line.get(i).setNextFocusLeftId(line.get(Math.max(0, i - 1)).getId());
            line.get(i).setNextFocusRightId(line.get(Math.min(line.size() - 1, i + 1)).getId());
        }
    }

    /** A visible target for three-Up and return restoration. */
    View topTarget() {
        String[] tags =
                new String[] {
                    "home-curated-hero-play",
                    "home-curated-history:0",
                    "home-history:0",
                    "home-curated-drama:0",
                    "home-tab:0",
                    "source-switcher"
                };
        for (String tag : tags) {
            View target = a.root.findViewWithTag(tag);
            if (target != null && target.isShown() && target.isFocusable() && target.isEnabled())
                return target;
        }
        return null;
    }

    void wireGridRowsFrom(int firstRow) {
        boolean tvLeftDock = a.homeDock != null && a.homeDock.tvLeft;
        boolean inlineExpanded = inlineFilters != null && inlineFilters.expanded();
        boolean inlineSummary = inlineFilters != null && inlineFilters.summaryShown();
        int lastInlineRow = inlineExpanded ? inlineFilters.rows.size() - 1 : -1;
        for (int r = Math.max(0, firstRow); r < rows.size(); r++) {
            List<View> row = rows.get(r);
            horizontal(row);
            for (int c = 0; c < row.size(); c++) {
                View card = row.get(c);
                card.setNextFocusUpId(
                        r == 0
                                ? (earlier.isShown()
                                        ? earlier.getId()
                                        : inlineExpanded
                                                ? inlineFilters
                                                        .nearest(
                                                                inlineFilters.rows.get(
                                                                        lastInlineRow),
                                                                card)
                                                        .getId()
                                                : inlineSummary
                                                        ? inlineFilters.expandButton.getId()
                                                        : selectedTab().getId())
                                : rows.get(r - 1)
                                        .get(Math.min(c, rows.get(r - 1).size() - 1))
                                        .getId());
                card.setNextFocusDownId(
                        r + 1 < rows.size()
                                ? rows.get(r + 1)
                                        .get(Math.min(c, rows.get(r + 1).size() - 1))
                                        .getId()
                                : more.isShown() ? more.getId() : card.getId());
            }
            if (tvLeftDock && !row.isEmpty()) a.homeDock.leftEdge(row.get(0), false);
        }
        int aboveGridId =
                inlineExpanded
                        ? inlineFilters.rows.get(lastInlineRow).get(0).getId()
                        : inlineSummary
                                ? inlineFilters.expandButton.getId()
                                : selectedTab().getId();
        earlier.setNextFocusUpId(aboveGridId);
        earlier.setNextFocusDownId(rows.isEmpty() ? more.getId() : rows.get(0).get(0).getId());
        more.setNextFocusUpId(
                rows.isEmpty() ? aboveGridId : rows.get(rows.size() - 1).get(0).getId());
    }

    private List<List<View>> activeCuratedShelfRows() {
        List<List<View>> shelfRows = new ArrayList<>(4);
        boolean firstRowAdded = false;
        for (String secId : TvHomeSections.loadOrder(a)) {
            if ((TvHomeSections.ID_CONTINUE_WATCHING.equals(secId)
                            || TvHomeSections.ID_HOT_DRAMAS.equals(secId))
                    && !firstRowAdded) {
                firstRowAdded = true;
                if (!curatedHistoryCards.isEmpty() || !curatedDramaCards.isEmpty()) {
                    List<View> firstRow =
                            new ArrayList<>(curatedHistoryCards.size() + curatedDramaCards.size());
                    firstRow.addAll(curatedHistoryCards);
                    firstRow.addAll(curatedDramaCards);
                    shelfRows.add(firstRow);
                }
            } else if (TvHomeSections.ID_HOT_MOVIES.equals(secId) && !curatedMovieCards.isEmpty()) {
                shelfRows.add(curatedMovieCards);
            } else if (TvHomeSections.ID_HOT_ANIME.equals(secId) && !curatedAnimeCards.isEmpty()) {
                shelfRows.add(curatedAnimeCards);
            } else if (TvHomeSections.ID_HOT_VARIETY.equals(secId)
                    && !curatedVarietyCards.isEmpty()) {
                shelfRows.add(curatedVarietyCards);
            }
        }
        return shelfRows;
    }

    private View firstVisibleCuratedFocusTarget() {
        if (curatedHeroBtn != null && curatedHeroBtn.isShown()) return curatedHeroBtn;
        List<List<View>> rows = activeCuratedShelfRows();
        if (!rows.isEmpty() && !rows.get(0).isEmpty()) return rows.get(0).get(0);
        if (!curatedHistoryCards.isEmpty()) return curatedHistoryCards.get(0);
        if (!curatedDramaCards.isEmpty()) return curatedDramaCards.get(0);
        if (!curatedMovieCards.isEmpty()) return curatedMovieCards.get(0);
        if (!curatedAnimeCards.isEmpty()) return curatedAnimeCards.get(0);
        if (!curatedVarietyCards.isEmpty()) return curatedVarietyCards.get(0);
        if (!historyCards.isEmpty()) return historyCards.get(0);
        boolean sourceLibraryVisible =
                sourceLibraryHost == null || sourceLibraryHost.getVisibility() == View.VISIBLE;
        if (sourceLibraryVisible) {
            return tabs.isEmpty() ? source : selectedTab();
        }
        return null;
    }

    void wireNavigation() {
        wireNavigation(0);
    }

    void wireNavigation(int firstRow) {
        View nav = a.root.findViewWithTag("nav-home");
        if (nav != null && nav.getId() == View.NO_ID) nav.setId(View.generateViewId());
        boolean tvLeftDock = a.homeDock != null && a.homeDock.tvLeft;
        boolean topDockActive = !tvLeftDock && a.useTopDock() && a.homeDock != null;
        boolean topLabeledDock = topDockActive && a.homeDock.tvTopLabeled;
        int topDockHomeIdx =
                (topDockActive && a.homeDock.items.length > 0)
                        ? Math.max(0, Math.min(a.homeDock.homeIndex, a.homeDock.items.length - 1))
                        : 0;
        int topDockHomeId =
                (topDockActive && a.homeDock.items.length > 0)
                        ? a.homeDock.items[topDockHomeIdx].getId()
                        : View.NO_ID;
        final View.OnKeyListener revealTopBarOnUp =
                topLabeledDock
                        ? (v, keyCode, ev) -> {
                            if (ev.getAction() == android.view.KeyEvent.ACTION_DOWN
                                    && keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP
                                    && a.homeDock != null) {
                                a.homeDock.revealTopBarFromUp();
                                return true;
                            }
                            return false;
                        }
                        : null;
        boolean stackedHistory = !tvLeftDock && a.useBottomDock();
        boolean sourceLibraryVisible =
                sourceLibraryHost == null || sourceLibraryHost.getVisibility() == View.VISIBLE;

        List<List<View>> curatedShelfRows = activeCuratedShelfRows();
        int afterAllCuratedId =
                !historyCards.isEmpty()
                        ? historyCards.get(0).getId()
                        : (sourceLibraryVisible ? source.getId() : View.NO_ID);
        int firstAfterHeroId =
                !curatedShelfRows.isEmpty()
                        ? curatedShelfRows.get(0).get(0).getId()
                        : afterAllCuratedId;

        if (curatedHeroBtn != null) {
            curatedHeroBtn.setNextFocusUpId(
                    topDockHomeId != View.NO_ID ? topDockHomeId : curatedHeroBtn.getId());
            curatedHeroBtn.setNextFocusDownId(
                    firstAfterHeroId != View.NO_ID ? firstAfterHeroId : curatedHeroBtn.getId());
            if (tvLeftDock && curatedHeroIndex <= 0) {
                a.homeDock.leftEdge(curatedHeroBtn, false);
            } else {
                curatedHeroBtn.setNextFocusLeftId(View.NO_ID);
            }
            curatedHeroBtn.setNextFocusRightId(View.NO_ID);
        }
        boolean firstRowExists = !curatedHistoryCards.isEmpty() || !curatedDramaCards.isEmpty();
        for (int s = 0; s < curatedShelfRows.size(); s++) {
            List<View> shelfRow = curatedShelfRows.get(s);
            horizontal(shelfRow);
            boolean hasUpperShelf = s > 0;
            boolean hasLowerShelf =
                    s + 1 < curatedShelfRows.size()
                            || (s == 0 && firstRowExists && pendingColdMovieShelf != null);
            boolean isTopContentRow = s == 0 && curatedHeroBtn == null;
            for (int i = 0; i < shelfRow.size(); i++) {
                View c = shelfRow.get(i);
                c.setNextFocusUpId(
                        hasUpperShelf
                                ? View.NO_ID
                                : curatedHeroBtn != null
                                        ? curatedHeroBtn.getId()
                                        : (topDockActive
                                                ? a.homeDock
                                                        .items[
                                                        Math.min(i, a.homeDock.items.length - 1)]
                                                        .getId()
                                                : c.getId()));
                c.setOnKeyListener(isTopContentRow ? revealTopBarOnUp : null);
                // Each shelf scrolls independently. The key handler resolves UP/DOWN at key time.
                c.setNextFocusDownId(
                        hasLowerShelf
                                ? View.NO_ID
                                : (afterAllCuratedId != View.NO_ID
                                        ? afterAllCuratedId
                                        : c.getId()));
            }
            if (tvLeftDock && !shelfRow.isEmpty()) {
                a.homeDock.leftEdge(shelfRow.get(0), false);
            }
        }

        int aboveHistoryId =
                !curatedShelfRows.isEmpty()
                        ? curatedShelfRows.get(curatedShelfRows.size() - 1).get(0).getId()
                        : (curatedHeroBtn != null ? curatedHeroBtn.getId() : View.NO_ID);

        horizontal(historyCards);
        for (int i = 0; i < historyCards.size(); i++) {
            View card = historyCards.get(i);
            card.setNextFocusUpId(
                    stackedHistory
                            ? (i == 0 ? allHistory : historyCards.get(i - 1)).getId()
                            : aboveHistoryId != View.NO_ID
                                    ? aboveHistoryId
                                    : topDockActive
                                            ? a.homeDock
                                                    .items[Math.min(i, a.homeDock.items.length - 1)]
                                                    .getId()
                                            : card.getId());
            card.setOnKeyListener(
                    aboveHistoryId == View.NO_ID && (!stackedHistory || i == 0)
                            ? revealTopBarOnUp
                            : null);
            card.setNextFocusDownId(
                    stackedHistory && i + 1 < historyCards.size()
                            ? historyCards.get(i + 1).getId()
                            : source.getId());
            if (stackedHistory) {
                card.setNextFocusLeftId(card.getId());
                card.setNextFocusRightId(card.getId());
            }
        }
        if (!historyCards.isEmpty()) {
            View lastHistory = historyCards.get(historyCards.size() - 1);
            if (!stackedHistory) lastHistory.setNextFocusRightId(allHistory.getId());
            allHistory.setNextFocusLeftId(
                    stackedHistory ? allHistory.getId() : lastHistory.getId());
            allHistory.setNextFocusDownId(
                    stackedHistory ? historyCards.get(0).getId() : source.getId());
            if (aboveHistoryId != View.NO_ID) {
                allHistory.setNextFocusUpId(aboveHistoryId);
                allHistory.setOnKeyListener(null);
            } else if (topDockActive) {
                allHistory.setNextFocusUpId(a.homeDock.items[a.homeDock.items.length - 1].getId());
                allHistory.setOnKeyListener(revealTopBarOnUp);
            }
        }
        int sourceUpId =
                historyCards.isEmpty()
                        ? (aboveHistoryId != View.NO_ID
                                ? aboveHistoryId
                                : (topDockHomeId != View.NO_ID ? topDockHomeId : source.getId()))
                        : historyCards.get(stackedHistory ? historyCards.size() - 1 : 0).getId();
        source.setNextFocusUpId(sourceUpId);
        source.setOnKeyListener(
                historyCards.isEmpty() && aboveHistoryId == View.NO_ID ? revealTopBarOnUp : null);
        source.setNextFocusDownId(selectedTab().getId());
        boolean filterToggleShown = filterToggle != null && filterToggle.isShown();
        if (filterToggleShown) {
            source.setNextFocusRightId(filterToggle.getId());
            filterToggle.setNextFocusLeftId(source.getId());
            filterToggle.setNextFocusRightId(filterToggle.getId());
            filterToggle.setNextFocusUpId(sourceUpId);
            filterToggle.setOnKeyListener(
                    historyCards.isEmpty() && aboveHistoryId == View.NO_ID
                            ? revealTopBarOnUp
                            : null);
        } else {
            source.setNextFocusRightId(source.getId());
        }
        if (libraryAction != null && libraryAction.getVisibility() == View.VISIBLE) {
            View previous = filterToggleShown ? filterToggle : source;
            previous.setNextFocusRightId(libraryAction.getId());
            libraryAction.setNextFocusLeftId(previous.getId());
            libraryAction.setNextFocusRightId(libraryAction.getId());
            libraryAction.setNextFocusUpId(sourceUpId);
            libraryAction.setNextFocusDownId(
                    tabs.isEmpty() ? libraryAction.getId() : selectedTab().getId());
            if (tabs.isEmpty()) source.setNextFocusDownId(libraryAction.getId());
        }
        if (homeModules != null) {
            homeModules.wire(source, sourceUpId);
        }
        View panPrimaryBtn =
                panSearchWorkbench != null && panSearchWorkbench.isShown()
                        ? panSearchWorkbench.findViewWithTag("pan-search-primary")
                        : null;
        int contentDownId =
                earlier.isShown()
                        ? earlier.getId()
                        : rows.isEmpty()
                                ? (more.isShown()
                                        ? more.getId()
                                        : (panPrimaryBtn != null && panPrimaryBtn.isShown()
                                                ? panPrimaryBtn.getId()
                                                : -1))
                                : rows.get(0).get(0).getId();
        boolean inlineExpanded = inlineFilters != null && inlineFilters.expanded();
        boolean inlineSummary = inlineFilters != null && inlineFilters.summaryShown();
        View firstFilterChip = inlineExpanded ? inlineFilters.entryChip(0) : null;
        if (filterToggleShown) {
            filterToggle.setNextFocusDownId(
                    firstFilterChip != null ? firstFilterChip.getId() : selectedTab().getId());
        }
        for (int r = 0; r < filters.lines.size(); r++) {
            List<View> line = filters.lines.get(r);
            horizontal(line);
            if (!line.isEmpty() && r + 1 < filters.lines.size()) {
                List<View> nextLine = filters.lines.get(r + 1);
                if (!nextLine.isEmpty()) {
                    line.get(line.size() - 1).setNextFocusRightId(nextLine.get(0).getId());
                }
            }
            if (!line.isEmpty() && r > 0) {
                List<View> prevLine = filters.lines.get(r - 1);
                if (!prevLine.isEmpty()) {
                    line.get(0).setNextFocusLeftId(prevLine.get(prevLine.size() - 1).getId());
                }
            }
            for (View tab : line) {
                tab.setNextFocusUpId(
                        r == 0
                                ? source.getId()
                                : filters.nearest(filters.lines.get(r - 1), tab).getId());
                int downId =
                        firstFilterChip != null
                                ? firstFilterChip.getId()
                                : inlineSummary
                                        ? inlineFilters.expandButton.getId()
                                        : contentDownId != -1 ? contentDownId : tab.getId();
                if (r + 1 < filters.lines.size()) {
                    View below = filters.nearest(filters.lines.get(r + 1), tab);
                    boolean overlaps =
                            below != null
                                    && below.getRight() > tab.getLeft()
                                    && below.getLeft() < tab.getRight();
                    if (overlaps) {
                        downId = below.getId();
                    }
                }
                tab.setNextFocusDownId(downId);
            }
        }
        if (inlineExpanded) {
            for (int r = 0; r < inlineFilters.rows.size(); r++) {
                List<View> line = inlineFilters.rows.get(r);
                horizontal(line);
                for (View option : line) {
                    View filterButton = filters.findViewWithTag("home-filters");
                    option.setNextFocusUpId(
                            r == 0
                                    ? (filterButton == null ? selectedTab() : filterButton).getId()
                                    : inlineFilters
                                            .nearest(inlineFilters.rows.get(r - 1), option)
                                            .getId());
                    option.setNextFocusDownId(
                            r + 1 < inlineFilters.rows.size()
                                    ? inlineFilters
                                            .nearest(inlineFilters.rows.get(r + 1), option)
                                            .getId()
                                    : !rows.isEmpty() && !earlier.isShown()
                                            ? inlineFilters.nearest(rows.get(0), option).getId()
                                            : contentDownId == -1 ? option.getId() : contentDownId);
                }
            }
        } else if (inlineSummary) {
            List<View> actions =
                    Arrays.asList(inlineFilters.expandButton, inlineFilters.resetButton);
            horizontal(actions);
            int summaryUpId = selectedTab().getId();
            inlineFilters.expandButton.setNextFocusUpId(summaryUpId);
            inlineFilters.expandButton.setNextFocusDownId(
                    contentDownId != -1 ? contentDownId : inlineFilters.expandButton.getId());
            inlineFilters.resetButton.setNextFocusUpId(summaryUpId);
            inlineFilters.resetButton.setNextFocusDownId(
                    contentDownId != -1 ? contentDownId : inlineFilters.resetButton.getId());
        }
        int lastInlineRow = inlineExpanded ? inlineFilters.rows.size() - 1 : -1;
        for (int r = Math.max(0, firstRow); r < rows.size(); r++) {
            List<View> row = rows.get(r);
            horizontal(row);
            for (int c = 0; c < row.size(); c++) {
                View card = row.get(c);
                card.setNextFocusUpId(
                        r == 0
                                ? (earlier.isShown()
                                        ? earlier.getId()
                                        : inlineExpanded
                                                ? inlineFilters
                                                        .nearest(
                                                                inlineFilters.rows.get(
                                                                        lastInlineRow),
                                                                card)
                                                        .getId()
                                                : inlineSummary
                                                        ? inlineFilters.expandButton.getId()
                                                        : selectedTab().getId())
                                : rows.get(r - 1)
                                        .get(Math.min(c, rows.get(r - 1).size() - 1))
                                        .getId());
                card.setNextFocusDownId(
                        r + 1 < rows.size()
                                ? rows.get(r + 1)
                                        .get(Math.min(c, rows.get(r + 1).size() - 1))
                                        .getId()
                                : more.isShown() ? more.getId() : card.getId());
            }
        }
        if (tvLeftDock) {
            a.homeDock.leftEdge(source, false);
            if (!historyCards.isEmpty()) a.homeDock.leftEdge(historyCards.get(0), false);
            for (List<View> line : filters.lines)
                if (!line.isEmpty()) a.homeDock.leftEdge(line.get(0), false);
            if (inlineExpanded) {
                for (List<View> line : inlineFilters.rows)
                    if (!line.isEmpty()) a.homeDock.leftEdge(line.get(0), false);
            } else if (inlineSummary) a.homeDock.leftEdge(inlineFilters.expandButton, false);
            for (List<View> row : rows) if (!row.isEmpty()) a.homeDock.leftEdge(row.get(0), false);
            a.homeDock.leftEdge(earlier, false);
            a.homeDock.leftEdge(more, false);
        }
        int aboveGridId =
                inlineExpanded
                        ? inlineFilters.rows.get(lastInlineRow).get(0).getId()
                        : inlineSummary
                                ? inlineFilters.expandButton.getId()
                                : selectedTab().getId();
        earlier.setNextFocusUpId(aboveGridId);
        earlier.setNextFocusDownId(rows.isEmpty() ? more.getId() : rows.get(0).get(0).getId());
        more.setNextFocusUpId(
                rows.isEmpty() ? aboveGridId : rows.get(rows.size() - 1).get(0).getId());
        if (panPrimaryBtn != null && panPrimaryBtn.isShown()) {
            panPrimaryBtn.setNextFocusUpId(aboveGridId);
        }
    }

    private static class CuratedShelfViewport extends android.widget.HorizontalScrollView {
        Runnable holdPosition, pendingCards;

        void completePendingCards() {
            Runnable fill = pendingCards;
            pendingCards = null;
            if (fill != null) fill.run();
        }

        CuratedShelfViewport(MainActivity activity) {
            super(activity);
        }
    }

    private static CuratedShelfViewport shelfViewport(View card) {
        android.view.ViewParent parent = card.getParent();
        while (parent instanceof View) {
            if (parent instanceof CuratedShelfViewport) return (CuratedShelfViewport) parent;
            parent = parent.getParent();
        }
        return null; // The short history strip is fixed beside the drama shelf.
    }

    // Pure horizontal geometry. The destination row can be vertically below the screen;
    // intersecting with its actual horizontal viewport keeps offscreen posters out of the search.
    static final class ShelfColumn<T> {
        final int left, right;
        T target;
        private int bestDistance = Integer.MAX_VALUE, bestOverlap = -1;
        private boolean bestReadable;

        ShelfColumn(int left, int right, int clipLeft, int clipRight) {
            this.left = Math.max(clipLeft, Math.min(clipRight, left));
            this.right = Math.max(clipLeft, Math.min(clipRight, right));
        }

        void consider(T candidate, int left, int right, int clipLeft, int clipRight) {
            int visibleLeft = Math.max(left, clipLeft);
            int visibleRight = Math.min(right, clipRight);
            if (visibleLeft >= visibleRight) return;
            boolean readable = (visibleRight - visibleLeft) * 2 >= right - left;
            int distance = Math.abs((this.left + this.right) - (visibleLeft + visibleRight));
            int overlap =
                    Math.max(
                            0,
                            Math.min(this.right, visibleRight) - Math.max(this.left, visibleLeft));
            boolean nearer =
                    distance < bestDistance || (distance == bestDistance && overlap > bestOverlap);
            if (target == null
                    || (readable && !bestReadable)
                    || (readable == bestReadable && nearer)) {
                target = candidate;
                bestReadable = readable;
                bestDistance = distance;
                bestOverlap = overlap;
            }
        }
    }

    private void considerShelf(
            List<View> cards,
            ShelfColumn<View> column,
            int viewportLeft,
            int viewportRight,
            int[] xy) {
        if (cards.isEmpty()) return;
        CuratedShelfViewport viewport = shelfViewport(cards.get(0));
        if (viewport != null) {
            viewport.getLocationOnScreen(xy);
            viewportLeft = Math.max(viewportLeft, xy[0]);
            viewportRight = Math.min(viewportRight, xy[0] + viewport.getWidth());
        }
        for (View card : cards) {
            if (card.getWidth() == 0 || !card.isShown() || !card.isEnabled() || !card.isFocusable())
                continue;
            card.getLocationOnScreen(xy);
            column.consider(card, xy[0], xy[0] + card.getWidth(), viewportLeft, viewportRight);
        }
    }

    private boolean moveBetweenShelves(View focus, int key) {
        if (key != android.view.KeyEvent.KEYCODE_DPAD_DOWN
                && key != android.view.KeyEvent.KEYCODE_DPAD_UP) return false;
        final int sequence = ++shelfKeySequence;
        boolean down = key == android.view.KeyEvent.KEYCODE_DPAD_DOWN;
        if (down && (curatedHistoryCards.contains(focus) || curatedDramaCards.contains(focus))) {
            completeColdMovieShelf();
        }
        List<List<View>> shelfRows = activeCuratedShelfRows();
        int currentIdx = -1;
        for (int i = 0; i < shelfRows.size(); i++) {
            if (shelfRows.get(i).contains(focus)) {
                currentIdx = i;
                break;
            }
        }
        if (currentIdx < 0) return false;
        int targetIdx = down ? (currentIdx + 1) : (currentIdx - 1);
        if (targetIdx < 0 || targetIdx >= shelfRows.size()) return false;

        final List<View> targetRow = shelfRows.get(targetIdx);
        if (targetRow.isEmpty()) return false;
        final boolean targetIsSplitFirstRow =
                targetIdx == 0 && !curatedHistoryCards.isEmpty() && !curatedDramaCards.isEmpty();
        View first = targetRow.get(0);
        if (first.getWidth() == 0) {
            // A fast DOWN can create the deferred movie shelf before its first layout.
            // Immediately move focus to the matching column index if attached so a rapid follow-up
            // key never drops the move before pre-draw completes.
            int curCol = Math.max(0, shelfRows.get(currentIdx).indexOf(focus));
            View fallbackTarget = targetRow.get(Math.min(curCol, targetRow.size() - 1));
            if (fallbackTarget != null
                    && fallbackTarget.isAttachedToWindow()
                    && fallbackTarget.isFocusable()) {
                crossShelfTarget = fallbackTarget;
                try {
                    fallbackTarget.requestFocus();
                } finally {
                    crossShelfTarget = null;
                }
            } else {
                android.view.ViewTreeObserver tree = first.getViewTreeObserver();
                tree.addOnPreDrawListener(
                        new android.view.ViewTreeObserver.OnPreDrawListener() {
                            @Override
                            public boolean onPreDraw() {
                                android.view.ViewTreeObserver currentTree =
                                        first.getViewTreeObserver();
                                if (tree.isAlive()) tree.removeOnPreDrawListener(this);
                                else if (currentTree.isAlive())
                                    currentTree.removeOnPreDrawListener(this);
                                if (sequence == shelfKeySequence
                                        && active()
                                        && a.current != null
                                        && a.current.retainedHome == HomeScreen.this
                                        && focus.hasFocus()
                                        && first.isAttachedToWindow()) {
                                    focusAdjacentShelfRow(focus, targetRow, targetIsSplitFirstRow);
                                }
                                return true;
                            }
                        });
            }
        } else focusAdjacentShelfRow(focus, targetRow, targetIsSplitFirstRow);
        return true;
    }

    private void focusAdjacentShelfRow(
            View focus, List<View> targetRow, boolean targetIsSplitFirstRow) {
        int[] xy = new int[2];
        a.scroll.getLocationOnScreen(xy);
        int left = xy[0], right = left + a.scroll.getWidth();
        int sourceLeft = left, sourceRight = right;
        CuratedShelfViewport from = shelfViewport(focus);
        if (from != null) {
            from.getLocationOnScreen(xy);
            sourceLeft = Math.max(left, xy[0]);
            sourceRight = Math.min(right, xy[0] + from.getWidth());
        }
        focus.getLocationOnScreen(xy);
        ShelfColumn<View> column =
                new ShelfColumn<>(xy[0], xy[0] + focus.getWidth(), sourceLeft, sourceRight);
        if (targetIsSplitFirstRow) {
            considerShelf(curatedHistoryCards, column, left, right, xy);
            considerShelf(curatedDramaCards, column, left, right, xy);
        } else {
            considerShelf(targetRow, column, left, right, xy);
        }
        View target = column.target;
        if (target == null) return;
        if (from != null && from.holdPosition != null) from.holdPosition.run();
        CuratedShelfViewport to = shelfViewport(target);
        if (to != null && to.holdPosition != null) to.holdPosition.run();
        crossShelfTarget = target;
        final boolean tracePerf = MainActivity.isHomePerfLogEnabled();
        final long beforeFocusNs = tracePerf ? System.nanoTime() : 0L;
        final long entryNs =
                tracePerf ? (a.perfKeyEntryNs > 0L ? a.perfKeyEntryNs : beforeFocusNs) : 0L;
        final String fromTag = tracePerf ? String.valueOf(focus.getTag()) : null;
        try {
            if (target.requestFocus() && !(a.scroll instanceof TvScrollView)) {
                target.requestRectangleOnScreen(
                        new Rect(0, -a.dp(12), target.getWidth(), target.getHeight() + a.dp(12)),
                        false);
            }
        } finally {
            crossShelfTarget = null;
        }
        if (tracePerf) {
            final long afterFocusNs = System.nanoTime();
            final int seq = ++perfKeySeq;
            logKeyAndObserveTargetDraw(
                    a,
                    this,
                    seq,
                    "shelf_key",
                    "S",
                    fromTag,
                    String.valueOf(target.getTag()),
                    target == focus,
                    target,
                    entryNs,
                    beforeFocusNs,
                    afterFocusNs);
        }
    }

    static boolean shouldTriggerAutoLoadMoreOnSettle(
            int focusedRow, int totalRows, int distanceToBottomPx, int thresholdPx) {
        if (totalRows <= 0) return false;
        if (focusedRow >= 0 && focusedRow >= Math.max(1, totalRows - 2)) return true;
        return distanceToBottomPx >= 0 && distanceToBottomPx <= thresholdPx;
    }

    static boolean isTargetRectInViewport(int top, int bottom, int viewportHeight) {
        if (viewportHeight <= 0 || bottom <= top) return false;
        return bottom > 0 && top < viewportHeight;
    }

    private void ensureFrameMetricsHook() {
        if (frameMetricsHook != null || android.os.Build.VERSION.SDK_INT < 24) return;
        if (!MainActivity.isHomePerfLogEnabled() || a.getWindow() == null) return;
        try {
            frameMetricsHook = Api24FrameMetricsHook.attach(a, this);
        } catch (Throwable ignored) {
        }
    }

    private void detachFrameMetricsHook() {
        if (frameMetricsHook == null) return;
        Object hook = frameMetricsHook;
        frameMetricsHook = null;
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            try {
                Api24FrameMetricsHook.detach(a, hook);
            } catch (Throwable ignored) {
            }
        }
    }

    private void logScrollSettled() {
        long nowNs = System.nanoTime();
        long relMs = a.perfHomeElapsedMs(nowNs);
        long settleUs =
                lastPerfKeyEntryNs > 0L ? Math.max(0L, (nowNs - lastPerfKeyEntryNs) / 1000L) : -1L;
        int syNow = a.scroll != null ? a.scroll.getScrollY() : 0;
        int goalY = a.scroll instanceof TvScrollView ? ((TvScrollView) a.scroll).goal : syNow;
        View focused = a.getCurrentFocus();
        String focusTag = focused == null ? "null" : String.valueOf(focused.getTag());
        int[] loc = new int[2];
        int w = 0, h = 0;
        if (focused != null && focused.isAttachedToWindow()) {
            focused.getLocationOnScreen(loc);
            w = focused.getWidth();
            h = focused.getHeight();
        }
        int screenH = a.windowHeight();
        boolean inViewport = isTargetRectInViewport(loc[1], loc[1] + h, screenH);
        android.util.Log.d(
                "MarcoHomePerf",
                "scroll_settle t_ms="
                        + relMs
                        + " key_seq="
                        + lastPerfKeySeq
                        + " settle_us="
                        + settleUs
                        + " sy="
                        + syNow
                        + " goal="
                        + goalY
                        + " focus="
                        + focusTag
                        + " rect=["
                        + loc[0]
                        + ","
                        + loc[1]
                        + ","
                        + (loc[0] + w)
                        + ","
                        + (loc[1] + h)
                        + "] in_viewport="
                        + inViewport);
    }

    private static final class Api24FrameMetricsHook {
        private static android.os.Handler metricsHandler;

        private static synchronized android.os.Handler obtainHandler(MainActivity a) {
            if (metricsHandler == null) {
                try {
                    android.os.HandlerThread t =
                            new android.os.HandlerThread(
                                    "marco-frame-metrics",
                                    android.os.Process.THREAD_PRIORITY_BACKGROUND);
                    t.setDaemon(true);
                    t.start();
                    metricsHandler = new android.os.Handler(t.getLooper());
                } catch (Throwable ignored) {
                    return a.ui;
                }
            }
            return metricsHandler;
        }

        static Object attach(final MainActivity a, final HomeScreen home) {
            if (a == null || a.getWindow() == null || home == null) return null;
            android.view.Window.OnFrameMetricsAvailableListener listener =
                    (window, frameMetrics, dropCountSinceLastInvocation) -> {
                        if (!MainActivity.isHomePerfLogEnabled() || !home.active()) return;
                        long nowNs = System.nanoTime();
                        long relMs = a.perfHomeElapsedMs(nowNs);
                        double totalMs =
                                frameMetrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
                                        / 1_000_000.0;
                        double inputMs =
                                frameMetrics.getMetric(
                                                android.view.FrameMetrics.INPUT_HANDLING_DURATION)
                                        / 1_000_000.0;
                        double animMs =
                                frameMetrics.getMetric(android.view.FrameMetrics.ANIMATION_DURATION)
                                        / 1_000_000.0;
                        double layoutMs =
                                frameMetrics.getMetric(
                                                android.view.FrameMetrics.LAYOUT_MEASURE_DURATION)
                                        / 1_000_000.0;
                        double drawMs =
                                frameMetrics.getMetric(android.view.FrameMetrics.DRAW_DURATION)
                                        / 1_000_000.0;
                        double syncMs =
                                frameMetrics.getMetric(android.view.FrameMetrics.SYNC_DURATION)
                                        / 1_000_000.0;
                        double cmdMs =
                                frameMetrics.getMetric(
                                                android.view.FrameMetrics.COMMAND_ISSUE_DURATION)
                                        / 1_000_000.0;
                        double swapMs =
                                frameMetrics.getMetric(
                                                android.view.FrameMetrics.SWAP_BUFFERS_DURATION)
                                        / 1_000_000.0;
                        double vsyncDelayMs = 0.0;
                        if (android.os.Build.VERSION.SDK_INT >= 26) {
                            long intended =
                                    frameMetrics.getMetric(
                                            android.view.FrameMetrics.INTENDED_VSYNC_TIMESTAMP);
                            long actual =
                                    frameMetrics.getMetric(
                                            android.view.FrameMetrics.VSYNC_TIMESTAMP);
                            if (intended > 0L && actual >= intended) {
                                vsyncDelayMs = (actual - intended) / 1_000_000.0;
                            }
                        }
                        long firstDraw =
                                frameMetrics.getMetric(android.view.FrameMetrics.FIRST_DRAW_FRAME);
                        if (home.pendingPresentSeq > 0) {
                            int seq = home.pendingPresentSeq;
                            String prefix = home.pendingPresentPrefix;
                            long entryNs = home.pendingPresentEntryNs;
                            home.pendingPresentSeq = 0;
                            long presentUs =
                                    entryNs > 0L ? Math.max(0L, (nowNs - entryNs) / 1000L) : -1L;
                            android.util.Log.d(
                                    "MarcoHomePerf",
                                    String.format(
                                            java.util.Locale.US,
                                            "%s_present#%d t_ms=%d present_us=%d total_ms=%.2f"
                                                    + " vsync_delay_ms=%.2f input_ms=%.2f"
                                                    + " anim_ms=%.2f layout_ms=%.2f draw_ms=%.2f"
                                                    + " sync_ms=%.2f cmd_ms=%.2f swap_ms=%.2f"
                                                    + " first_draw=%d drops=%d",
                                            prefix,
                                            seq,
                                            relMs,
                                            presentUs,
                                            totalMs,
                                            vsyncDelayMs,
                                            inputMs,
                                            animMs,
                                            layoutMs,
                                            drawMs,
                                            syncMs,
                                            cmdMs,
                                            swapMs,
                                            firstDraw,
                                            dropCountSinceLastInvocation));
                        } else if (totalMs >= 16.0) {
                            double uiMs = inputMs + animMs + layoutMs + drawMs;
                            android.util.Log.d(
                                    "MarcoHomePerf",
                                    String.format(
                                            java.util.Locale.US,
                                            "frame_slow t_ms=%d total_ms=%.2f vsync_delay_ms=%.2f"
                                                    + " ui_ms=%.2f sync_ms=%.2f cmd_ms=%.2f"
                                                    + " swap_ms=%.2f nav=%s drops=%d",
                                            relMs,
                                            totalMs,
                                            vsyncDelayMs,
                                            uiMs,
                                            syncMs,
                                            cmdMs,
                                            swapMs,
                                            home.navigationBusy,
                                            dropCountSinceLastInvocation));
                        }
                    };
            a.getWindow().addOnFrameMetricsAvailableListener(listener, obtainHandler(a));
            return listener;
        }

        static void detach(MainActivity a, Object listenerObj) {
            if (a == null
                    || a.getWindow() == null
                    || !(listenerObj
                            instanceof android.view.Window.OnFrameMetricsAvailableListener)) {
                return;
            }
            a.getWindow()
                    .removeOnFrameMetricsAvailableListener(
                            (android.view.Window.OnFrameMetricsAvailableListener) listenerObj);
        }
    }

    /**
     * Records per-key timing from {@link MainActivity#dispatchKeyEvent} entry through focus
     * transfer, observes the actual {@link android.view.ViewTreeObserver.OnDrawListener} pass on
     * the focused target view, and arms API 24+ {@link android.view.FrameMetrics} presentation
     * reporting.
     */
    private static void logKeyAndObserveTargetDraw(
            final MainActivity a,
            final HomeScreen perfHome,
            final int seq,
            final String prefix,
            final String keyCodeName,
            final String fromTag,
            final String toTag,
            final boolean clamped,
            final View movedTarget,
            final long entryNs,
            final long beforeFocusNs,
            final long afterFocusNs) {
        perfHome.ensureFrameMetricsHook();
        perfHome.lastPerfKeySeq = seq;
        perfHome.lastPerfKeyEntryNs = entryNs;
        final int[] loc = new int[2];
        movedTarget.getLocationOnScreen(loc);
        final int syNow = a.scroll != null ? a.scroll.getScrollY() : 0;
        final int goalY = a.scroll instanceof TvScrollView ? ((TvScrollView) a.scroll).goal : syNow;
        final long relMs = a.perfHomeElapsedMs(entryNs);
        final long preUs = Math.max(0L, (beforeFocusNs - entryNs) / 1000L);
        final long focusUs = Math.max(0L, (afterFocusNs - beforeFocusNs) / 1000L);
        final long handleUs = Math.max(0L, (afterFocusNs - entryNs) / 1000L);
        android.util.Log.d(
                "MarcoHomePerf",
                prefix
                        + "#"
                        + seq
                        + " t_ms="
                        + relMs
                        + " k="
                        + keyCodeName
                        + " from="
                        + fromTag
                        + " to="
                        + toTag
                        + " clamped="
                        + clamped
                        + " rows="
                        + perfHome.rows.size()
                        + " pendingGrid="
                        + (perfHome.pendingGrid != null)
                        + " sy="
                        + syNow
                        + " goal="
                        + goalY
                        + " rect=["
                        + loc[0]
                        + ","
                        + loc[1]
                        + ","
                        + (loc[0] + movedTarget.getWidth())
                        + ","
                        + (loc[1] + movedTarget.getHeight())
                        + "] pre_us="
                        + preUs
                        + " focus_us="
                        + focusUs
                        + " handle_us="
                        + handleUs);
        if (movedTarget.isAttachedToWindow()) {
            final android.view.ViewTreeObserver vto = movedTarget.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                final boolean[] done = {false};
                final android.view.ViewTreeObserver.OnDrawListener drawObserver =
                        new android.view.ViewTreeObserver.OnDrawListener() {
                            @Override
                            public void onDraw() {
                                if (done[0]) return;
                                done[0] = true;
                                long drawNowNs = System.nanoTime();
                                long drawRelMs = a.perfHomeElapsedMs(drawNowNs);
                                long drawUs = Math.max(0L, (drawNowNs - entryNs) / 1000L);
                                int[] drawLoc = new int[2];
                                movedTarget.getLocationOnScreen(drawLoc);
                                int drawSy = a.scroll != null ? a.scroll.getScrollY() : 0;
                                boolean inViewport =
                                        isTargetRectInViewport(
                                                drawLoc[1],
                                                drawLoc[1] + movedTarget.getHeight(),
                                                a.windowHeight());
                                perfHome.pendingPresentPrefix = prefix;
                                perfHome.pendingPresentEntryNs = entryNs;
                                perfHome.pendingPresentSeq = seq;
                                android.util.Log.d(
                                        "MarcoHomePerf",
                                        prefix
                                                + "#"
                                                + seq
                                                + " t_ms="
                                                + drawRelMs
                                                + " draw_us="
                                                + drawUs
                                                + " draw_sy="
                                                + drawSy
                                                + " draw_rect=["
                                                + drawLoc[0]
                                                + ","
                                                + drawLoc[1]
                                                + ","
                                                + (drawLoc[0] + movedTarget.getWidth())
                                                + ","
                                                + (drawLoc[1] + movedTarget.getHeight())
                                                + "] in_viewport="
                                                + inViewport);
                                final android.view.ViewTreeObserver.OnDrawListener self = this;
                                movedTarget.post(
                                        () -> {
                                            android.view.ViewTreeObserver cur =
                                                    movedTarget.getViewTreeObserver();
                                            if (cur != null && cur.isAlive()) {
                                                cur.removeOnDrawListener(self);
                                            }
                                        });
                            }
                        };
                vto.addOnDrawListener(drawObserver);
            }
        }
    }

    static boolean navigationKey(MainActivity a, android.view.KeyEvent event) {
        int key = event.getKeyCode();
        if (key != android.view.KeyEvent.KEYCODE_DPAD_UP
                && key != android.view.KeyEvent.KEYCODE_DPAD_DOWN
                && key != android.view.KeyEvent.KEYCODE_DPAD_LEFT
                && key != android.view.KeyEvent.KEYCODE_DPAD_RIGHT) return false;
        View focus = a.getCurrentFocus();
        if (focus == null || a.scroll == null) return false;
        android.view.ViewParent parent = focus.getParent();
        while (parent != null && parent != a.scroll) parent = parent.getParent();
        if (parent != a.scroll) return false;
        if (event.getAction() == android.view.KeyEvent.ACTION_DOWN
                && a.current != null
                && a.current.retainedHome != null) {
            HomeScreen home = a.current.retainedHome;
            if (focus == home.curatedHeroBtn
                    && home.activeHeroList != null
                    && carouselHandlesKey(
                            key,
                            home.activeHeroList.size(),
                            home.curatedHeroIndex,
                            a.homeDock != null && a.homeDock.tvLeft)) {
                // This key changes a carousel item in place. Shelf-scroll settlement is unrelated.
                return false;
            }
            home.recordNavKeyDown(event.getRepeatCount());
            home.beginNavigation();
            if (key == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                    && home.pendingTabSwitch != null
                    && home.tabIds.containsKey(focus)) {
                String targetId = home.tabIds.get(focus);
                if (targetId != null
                        && home.state != null
                        && !targetId.equals(home.state.category)) {
                    boolean cached = home.isCategoryTabCached(targetId);
                    a.ui.removeCallbacks(home.pendingTabSwitch);
                    home.pendingTabSwitch = null;
                    home.choose(targetId, true);
                    if (!cached) {
                        return true;
                    }
                }
            }
            if (home.moveBetweenShelves(focus, key)) return true;
        }
        int id =
                key == android.view.KeyEvent.KEYCODE_DPAD_UP
                        ? focus.getNextFocusUpId()
                        : key == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                                ? focus.getNextFocusDownId()
                                : key == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                                        ? focus.getNextFocusLeftId()
                                        : focus.getNextFocusRightId();
        if (id == View.NO_ID) return false;
        if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) return true;
        View target = a.root.findViewById(id);
        if (target == null || !target.isShown() || !target.isFocusable()) return false;
        if (key == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                && target == focus
                && a.current != null
                && a.current.retainedHome != null) {
            HomeScreen home = a.current.retainedHome;
            int prevWindowStart = home.state != null ? home.state.windowStart : 0;
            boolean updatedGrid = false;
            if (home.pendingLoadedPageTask != null) {
                home.flushPendingLoadedPageTask();
                updatedGrid = true;
                if ((home.state != null && home.state.windowStart != prevWindowStart)
                        || !focus.isAttachedToWindow()) {
                    return true;
                }
            }
            if (updatedGrid) {
                int refreshedId = focus.getNextFocusDownId();
                if (refreshedId != View.NO_ID && refreshedId != focus.getId()) {
                    View refreshed = a.root.findViewById(refreshedId);
                    if (refreshed != null && refreshed.isShown() && refreshed.isFocusable()) {
                        target = refreshed;
                    }
                }
            }
            if (target == focus && home.pendingGrid != null && home.flushNextGridRowForFocus()) {
                int refreshedId = focus.getNextFocusDownId();
                if (refreshedId != View.NO_ID && refreshedId != focus.getId()) {
                    View refreshed = a.root.findViewById(refreshedId);
                    if (refreshed != null && refreshed.isShown() && refreshed.isFocusable()) {
                        target = refreshed;
                    }
                }
            }
            if (target == focus) {
                home.nextLoadExplicitWindowAdvance = true;
                home.maybeAutoLoadMore();
                home.nextLoadExplicitWindowAdvance = false;
            }
        }
        final boolean tracePerf = MainActivity.isHomePerfLogEnabled();
        final long beforeFocusNs = tracePerf ? System.nanoTime() : 0L;
        final long entryNs =
                tracePerf ? (a.perfKeyEntryNs > 0L ? a.perfKeyEntryNs : beforeFocusNs) : 0L;
        final String fromTag = tracePerf ? String.valueOf(focus.getTag()) : null;
        target.requestFocus();
        if (target == focus
                && a.isTvDevice()
                && a.current != null
                && a.current.retainedHome != null
                && !a.current.retainedHome.isRapidKeyNavigating()) {
            ImageView edgePoster = TvV17PosterCard.findPosterView(target);
            if (edgePoster instanceof AmbientPoster) {
                a.current.retainedHome.maybeFollowCardAmbient(edgePoster);
            }
        }
        final long afterFocusNs = tracePerf ? System.nanoTime() : 0L;
        String tag = String.valueOf(target.getTag());
        if (key == android.view.KeyEvent.KEYCODE_DPAD_UP
                && (tag.equals("home-curated-hero-play")
                        || ((tag.startsWith("home-history:") || tag.equals("home-history-all"))
                                && a.root.findViewWithTag("home-curated-hero-play") == null)
                        || (target == focus && a.scroll.getScrollY() < a.dp(120)))) {
            a.smoothHomeScroll(0);
        } else if (!(a.scroll instanceof TvScrollView))
            target.requestRectangleOnScreen(
                    new Rect(0, -a.dp(12), target.getWidth(), target.getHeight() + a.dp(12)),
                    false);
        if (tracePerf && a.current != null && a.current.retainedHome != null) {
            final HomeScreen perfHome = a.current.retainedHome;
            final int seq = ++perfHome.perfKeySeq;
            final String keyCodeName =
                    key == android.view.KeyEvent.KEYCODE_DPAD_UP
                            ? "U"
                            : key == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                                    ? "D"
                                    : key == android.view.KeyEvent.KEYCODE_DPAD_LEFT ? "L" : "R";
            logKeyAndObserveTargetDraw(
                    a,
                    perfHome,
                    seq,
                    "key",
                    keyCodeName,
                    fromTag,
                    tag,
                    target == focus,
                    target,
                    entryNs,
                    beforeFocusNs,
                    afterFocusNs);
        }
        return true;
    }

    void styleSource(boolean focused) {
        boolean tv = a.isTvDevice();
        boolean rt = tv && isReducedTransparency();
        FocusMotion.style(
                a,
                source,
                focused,
                tv ? (rt ? 0xff222a36 : 0x28ffffff) : 0x66344352,
                tv ? (rt ? 0xff354353 : TV_FILTER_TOGGLE_FOCUS_FILL) : 0xff344452,
                // Fully rounded capsule matching the 34dp pill height.
                17,
                tv ? 0xfff5f7fa : 0xffd7e2ed,
                Color.WHITE,
                true,
                tv ? 1.035f : 1.02f);
        android.graphics.drawable.Drawable[] cds = source.getCompoundDrawables();
        if (cds != null && cds.length > 2 && cds[2] instanceof SourceChevron) {
            ((SourceChevron) cds[2]).setFocused(tv && focused);
        }
    }

    /**
     * Independent full-bleed backdrop composite container. Renders {@link
     * HeroAmbientPlaceholderView}, {@link HeroCoverImageView}, and {@link HeroFeatherScrimView}
     * into an isolated hardware compositing layer (or {@code saveLayer} fallback on software
     * canvases) and applies a true {@link android.graphics.PorterDuff.Mode#DST_IN} vertical alpha
     * erasure gradient mask after {@code super.dispatchDraw(canvas)}, dissolving BOTH artwork and
     * readability scrim cleanly to alpha {@code 0.00} at {@code 98%} height ({@code ΔRGB = 0}
     * against {@link HomeAmbient} underneath).
     */
    static final class HeroBackdropStageView extends FrameLayout {
        static final float[] BOTTOM_FEATHER_POSITIONS = {
            0f, 0.58f, 0.66f, 0.74f, 0.82f, 0.90f, 0.98f, 1f
        };
        static final float[] BOTTOM_FEATHER_ALPHAS = {
            1.00f, 1.00f, 0.90f, 0.68f, 0.38f, 0.12f, 0.00f, 0.00f
        };

        private final boolean enableBottomFeatherMask;
        private final android.graphics.Paint featherMaskPaint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF layerBounds = new android.graphics.RectF();
        private int cachedMaskH = -1;
        private android.graphics.LinearGradient featherMaskShader;

        static float computeBottomFeatherAlpha(float yNorm) {
            if (Float.isNaN(yNorm) || yNorm <= BOTTOM_FEATHER_POSITIONS[0]) {
                return BOTTOM_FEATHER_ALPHAS[0];
            }
            int last = BOTTOM_FEATHER_POSITIONS.length - 1;
            if (yNorm >= BOTTOM_FEATHER_POSITIONS[last]) {
                return BOTTOM_FEATHER_ALPHAS[last];
            }
            for (int i = 0; i < last; i++) {
                float p0 = BOTTOM_FEATHER_POSITIONS[i];
                float p1 = BOTTOM_FEATHER_POSITIONS[i + 1];
                if (yNorm <= p1) {
                    float span = p1 - p0;
                    float t = span <= 0f ? 0f : (yNorm - p0) / span;
                    return BOTTOM_FEATHER_ALPHAS[i]
                            + (BOTTOM_FEATHER_ALPHAS[i + 1] - BOTTOM_FEATHER_ALPHAS[i]) * t;
                }
            }
            return BOTTOM_FEATHER_ALPHAS[last];
        }

        HeroBackdropStageView(android.content.Context context, boolean enableBottomFeatherMask) {
            super(context);
            this.enableBottomFeatherMask = enableBottomFeatherMask;
            setBackground(null);
            setClipChildren(true);
            setClipToPadding(true);
            setFocusable(false);
            setFocusableInTouchMode(false);
            setClickable(false);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
            featherMaskPaint.setXfermode(
                    new android.graphics.PorterDuffXfermode(
                            android.graphics.PorterDuff.Mode.DST_IN));
            if (enableBottomFeatherMask) {
                setLayerType(View.LAYER_TYPE_HARDWARE, null);
            }
        }

        void setOffscreenLayerActive(boolean active) {
            if (!enableBottomFeatherMask) return;
            int targetLayer =
                    (active && isHardwareAccelerated())
                            ? View.LAYER_TYPE_HARDWARE
                            : View.LAYER_TYPE_NONE;
            if (getLayerType() != targetLayer) {
                setLayerType(targetLayer, null);
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (enableBottomFeatherMask) {
                setOffscreenLayerActive(getVisibility() == View.VISIBLE);
            }
        }

        private void ensureFeatherShader(int h) {
            if (featherMaskShader != null && cachedMaskH == h) return;
            cachedMaskH = h;
            int[] maskColors = new int[BOTTOM_FEATHER_ALPHAS.length];
            for (int i = 0; i < BOTTOM_FEATHER_ALPHAS.length; i++) {
                int alpha = Math.max(0, Math.min(255, Math.round(BOTTOM_FEATHER_ALPHAS[i] * 255f)));
                maskColors[i] = Color.argb(alpha, 255, 255, 255);
            }
            featherMaskShader =
                    new android.graphics.LinearGradient(
                            0f,
                            0f,
                            0f,
                            h,
                            maskColors,
                            BOTTOM_FEATHER_POSITIONS,
                            android.graphics.Shader.TileMode.CLAMP);
            featherMaskPaint.setShader(featherMaskShader);
        }

        @Override
        protected void dispatchDraw(android.graphics.Canvas canvas) {
            if (!enableBottomFeatherMask) {
                super.dispatchDraw(canvas);
                return;
            }
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                super.dispatchDraw(canvas);
                return;
            }
            ensureFeatherShader(h);
            boolean hasDedicatedLayer =
                    getLayerType() == View.LAYER_TYPE_SOFTWARE
                            || (getLayerType() == View.LAYER_TYPE_HARDWARE
                                    && canvas.isHardwareAccelerated());
            int save = -1;
            if (!hasDedicatedLayer) {
                layerBounds.set(0f, 0f, w, h);
                save = canvas.saveLayer(layerBounds, null);
            }
            super.dispatchDraw(canvas);
            float fadeStartY =
                    Math.max(0f, (float) Math.floor(h * BOTTOM_FEATHER_POSITIONS[1]) - 1f);
            canvas.drawRect(0f, fadeStartY, w, h, featherMaskPaint);
            if (save >= 0) {
                canvas.restoreToCount(save);
            }
        }
    }

    static final class HeroCrossfadeDrawable extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint steadyPaint =
                new android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG
                                | android.graphics.Paint.FILTER_BITMAP_FLAG);
        private final android.graphics.Paint prevPaint =
                new android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG
                                | android.graphics.Paint.FILTER_BITMAP_FLAG);
        private final android.graphics.Paint currPaint =
                new android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG
                                | android.graphics.Paint.FILTER_BITMAP_FLAG);
        private final android.graphics.RectF dstRectF = new android.graphics.RectF();
        android.graphics.Bitmap prevBmp;
        android.graphics.Bitmap currBmp;
        float progress = 1f;
        boolean finished = true;
        boolean renderedSteadyCurrent = true;
        private int drawableAlpha = 255;
        private HomeAmbient.TvBackdropFramePacer drawPacer;

        void setDrawPacer(HomeAmbient.TvBackdropFramePacer pacer) {
            drawPacer = pacer;
        }

        boolean isFinished() {
            return finished && prevBmp == null && progress >= 0.999f;
        }

        HeroCrossfadeDrawable() {
            // Normal SRC_OVER alpha compositing: previous bitmap stays at full alpha underneath
            // while the incoming bitmap smoothly fades over it with zero overexposure flash.
            prevPaint.setXfermode(null);
            currPaint.setXfermode(null);
        }

        void snap(android.graphics.Bitmap next) {
            prevBmp = null;
            currBmp = next;
            progress = 1f;
            finished = true;
            renderedSteadyCurrent = true;
            invalidateSelf();
        }

        void transitionTo(android.graphics.Bitmap next) {
            prevBmp = (currBmp != null && !currBmp.isRecycled()) ? currBmp : null;
            currBmp = next;
            progress = prevBmp == null ? 1f : 0f;
            finished = prevBmp == null;
            renderedSteadyCurrent = prevBmp == null;
            invalidateSelf();
        }

        void finishTransition() {
            if (!finished || prevBmp != null || progress < 1f) {
                boolean needInvalidate = !renderedSteadyCurrent;
                prevBmp = null;
                progress = 1f;
                finished = true;
                if (needInvalidate) {
                    invalidateSelf();
                }
            }
        }

        void setProgress(float p) {
            setProgress(p, p >= 0.999f);
        }

        void setProgress(float visualAlpha, boolean terminal) {
            float next = Math.max(0f, Math.min(1f, visualAlpha));
            if (terminal) {
                if (finished && prevBmp == null && progress >= 0.999f) return;
                progress = 1f;
                prevBmp = null;
                finished = true;
                renderedSteadyCurrent = true;
                invalidateSelf();
                return;
            }
            if (finished) return;
            int prevByte = Math.round(drawableAlpha * progress);
            int nextByte = Math.round(drawableAlpha * next);
            if (prevByte == nextByte && Math.abs(next - progress) < 0.002f) return;
            progress = next;
            if (nextByte < drawableAlpha) {
                renderedSteadyCurrent = false;
            }
            invalidateSelf();
        }

        private void drawCenterCropped(
                android.graphics.Canvas canvas,
                android.graphics.Bitmap bmp,
                Rect bounds,
                android.graphics.Paint paint) {
            int bw = bmp.getWidth();
            int bh = bmp.getHeight();
            if (bw <= 0 || bh <= 0) return;
            float scale = Math.max(bounds.width() / (float) bw, bounds.height() / (float) bh);
            float dw = bw * scale;
            float dh = bh * scale;
            // Bias horizontal crop slightly right (away from left text column) and preserve
            // headroom.
            float dx = bounds.left + (bounds.width() - dw) * 0.36f;
            float dy = bounds.top + (bounds.height() - dh) * 0.16f;
            dstRectF.set(dx, dy, dx + dw, dy + dh);
            canvas.save();
            canvas.clipRect(bounds);
            canvas.drawBitmap(bmp, null, dstRectF, paint);
            canvas.restore();
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            android.graphics.Bitmap cur =
                    (currBmp != null && !currBmp.isRecycled()) ? currBmp : null;
            if (cur == null) return;
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;
            android.graphics.Bitmap prev =
                    (prevBmp != null && !prevBmp.isRecycled()) ? prevBmp : null;
            if (prev == null || finished) {
                renderedSteadyCurrent = true;
                steadyPaint.setAlpha(drawableAlpha);
                drawCenterCropped(canvas, cur, bounds, steadyPaint);
                return;
            }
            if (drawPacer != null) {
                drawPacer.recordSubmission(android.os.SystemClock.uptimeMillis());
            }
            int currAlpha =
                    Math.max(0, Math.min(drawableAlpha, Math.round(drawableAlpha * progress)));
            if (currAlpha >= drawableAlpha) {
                renderedSteadyCurrent = true;
                steadyPaint.setAlpha(drawableAlpha);
                drawCenterCropped(canvas, cur, bounds, steadyPaint);
                return;
            }
            renderedSteadyCurrent = false;
            prevPaint.setAlpha(drawableAlpha);
            currPaint.setAlpha(currAlpha);
            drawCenterCropped(canvas, prev, bounds, prevPaint);
            drawCenterCropped(canvas, cur, bounds, currPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            drawableAlpha = Math.max(0, Math.min(255, alpha));
            steadyPaint.setAlpha(drawableAlpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            steadyPaint.setColorFilter(colorFilter);
            prevPaint.setColorFilter(colorFilter);
            currPaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * Fixed-bounds horizontal row for Hero metadata + score pill. Keeps child text updates from
     * bubbling {@code requestLayout()} up into {@link TvScrollView} and forcing full-screen
     * DisplayList re-recording on every Hero preview switch.
     */
    static final class FixedBoundsLinearLayout extends LinearLayout {
        private boolean localRelayoutPending;
        private final Runnable localRelayoutRunnable = this::flushLocalRelayout;

        FixedBoundsLinearLayout(android.content.Context context) {
            super(context);
            setOrientation(HORIZONTAL);
        }

        void flushLocalRelayout() {
            if (!localRelayoutPending) return;
            removeCallbacks(localRelayoutRunnable);
            localRelayoutPending = false;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0 || !isAttachedToWindow()) return;
            measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
            layout(getLeft(), getTop(), getRight(), getBottom());
            invalidate();
        }

        @Override
        public void requestLayout() {
            if (isLaidOut() && getWidth() > 0 && getHeight() > 0 && isAttachedToWindow()) {
                if (!localRelayoutPending) {
                    localRelayoutPending = true;
                    post(localRelayoutRunnable);
                }
                return;
            }
            super.requestLayout();
        }

        @Override
        protected void onDetachedFromWindow() {
            removeCallbacks(localRelayoutRunnable);
            localRelayoutPending = false;
            super.onDetachedFromWindow();
        }
    }

    /**
     * Fixed-bounds Hero text view (eyebrow / description) that confines {@code setText()} relayout
     * inside its already-allocated fixed slot instead of bubbling {@code requestLayout()} up into
     * the 305-view {@link TvScrollView} on every Hero switch.
     */
    static final class FixedBoundsTextView extends TextView {
        private boolean localRelayoutPending;
        private final Runnable localRelayoutRunnable = this::flushLocalRelayout;

        FixedBoundsTextView(android.content.Context context) {
            super(context);
        }

        void flushLocalRelayout() {
            if (!localRelayoutPending) return;
            removeCallbacks(localRelayoutRunnable);
            localRelayoutPending = false;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0 || !isAttachedToWindow()) return;
            measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
            layout(getLeft(), getTop(), getRight(), getBottom());
            invalidate();
        }

        @Override
        public void requestLayout() {
            if (isLaidOut() && getWidth() > 0 && getHeight() > 0 && isAttachedToWindow()) {
                if (!localRelayoutPending) {
                    localRelayoutPending = true;
                    post(localRelayoutRunnable);
                }
                return;
            }
            super.requestLayout();
        }

        @Override
        protected void onDetachedFromWindow() {
            removeCallbacks(localRelayoutRunnable);
            localRelayoutPending = false;
            super.onDetachedFromWindow();
        }
    }

    /**
     * Single-view Hero carousel pill indicator replacing the 7-child {@code LinearLayout}. Switching
     * the active dot only calls {@link #invalidate()} with constant measured bounds (zero upward
     * {@code requestLayout()} across {@link TvScrollView}) and opts out of offscreen
     * {@code saveLayerAlpha} FBO passes when dimmed during shelf preview.
     */
    static final class HeroDotsView extends View {
        private final int idleWidthPx;
        private final int activeWidthPx;
        private final int dotHeightPx;
        private final int gapPx;
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF pillRect = new android.graphics.RectF();
        private int count;
        private int selectedIndex = -1;

        HeroDotsView(
                android.content.Context context,
                int idleWidthPx,
                int activeWidthPx,
                int dotHeightPx,
                int gapPx) {
            super(context);
            this.idleWidthPx = Math.max(1, idleWidthPx);
            this.activeWidthPx = Math.max(this.idleWidthPx, activeWidthPx);
            this.dotHeightPx = Math.max(1, dotHeightPx);
            this.gapPx = Math.max(0, gapPx);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        int getDotCount() {
            return count;
        }

        int getSelectedIndex() {
            return selectedIndex;
        }

        static int computeTotalWidthPx(int count, int idleW, int activeW, int gap) {
            if (count <= 0) return 0;
            return activeW + (count - 1) * (idleW + gap);
        }

        void setState(int index, int totalCount) {
            int safeCount = Math.max(0, totalCount);
            int safeIndex = safeCount == 0 ? -1 : Math.max(0, Math.min(safeCount - 1, index));
            boolean countChanged = safeCount != this.count;
            boolean selectionChanged = safeIndex != this.selectedIndex;
            if (!countChanged && !selectionChanged) return;
            this.count = safeCount;
            this.selectedIndex = safeIndex;
            if (countChanged) {
                requestLayout();
            }
            invalidate();
        }

        @Override
        public boolean hasOverlappingRendering() {
            return false;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = computeTotalWidthPx(count, idleWidthPx, activeWidthPx, gapPx);
            setMeasuredDimension(
                    resolveSize(w, widthMeasureSpec), resolveSize(dotHeightPx, heightMeasureSpec));
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            if (count <= 0) return;
            float top = Math.max(0f, (getHeight() - dotHeightPx) * 0.5f);
            float bottom = top + dotHeightPx;
            float radius = dotHeightPx * 0.5f;
            float x = 0f;
            for (int i = 0; i < count; i++) {
                boolean selected = i == selectedIndex;
                float w = selected ? activeWidthPx : idleWidthPx;
                paint.setColor(selected ? 0xffffffff : 0x58ffffff);
                pillRect.set(x, top, x + w, bottom);
                canvas.drawRoundRect(pillRect, radius, radius, paint);
                x += w + gapPx;
            }
        }
    }

    static final class HeroCoverImageView extends ImageView {
        interface BitmapListener {
            void onBitmapApplied(android.graphics.Bitmap bitmap);
        }

        private final HeroCrossfadeDrawable crossfade = new HeroCrossfadeDrawable();
        private final boolean reduceMotion;
        private boolean navigationBusy;
        private android.animation.ValueAnimator animator;
        private BitmapListener bitmapListener;
        private HomeAmbient.TvBackdropFramePacer backdropFramePacer;

        HeroCoverImageView(android.content.Context context, boolean reduceMotion) {
            super(context);
            this.reduceMotion = reduceMotion;
            setScaleType(ScaleType.CENTER_CROP);
            setBackground(null);
            setImageDrawable(crossfade);
        }

        void setNavigationBusy(boolean busy) {
            navigationBusy = busy;
        }

        void setBackdropFramePacer(HomeAmbient.TvBackdropFramePacer pacer) {
            backdropFramePacer = pacer;
        }

        boolean isCrossfading() {
            return animator != null && animator.isRunning();
        }

        void setBitmapListener(BitmapListener listener) {
            bitmapListener = listener;
        }

        android.graphics.Bitmap currentBitmap() {
            return (crossfade.currBmp != null && !crossfade.currBmp.isRecycled())
                    ? crossfade.currBmp
                    : null;
        }

        @Override
        public void setImageBitmap(android.graphics.Bitmap bm) {
            if (bm == null || bm.isRecycled()) return;
            if (bm == crossfade.currBmp && (crossfade.isFinished() || isCrossfading())) {
                if (getAlpha() < 1f) setAlpha(1f);
                if (bitmapListener != null) bitmapListener.onBitmapApplied(bm);
                return;
            }
            if (animator != null) {
                android.animation.ValueAnimator prevAnim = animator;
                animator = null;
                prevAnim.cancel();
            }
            boolean canAnimate =
                    !reduceMotion && !navigationBusy && isShown() && isAttachedToWindow();
            if (crossfade.currBmp == null || !canAnimate) {
                crossfade.snap(bm);
                if (canAnimate) {
                    animate().cancel();
                    setAlpha(0f);
                    animate().alpha(1f).setDuration(240L).start();
                } else {
                    setAlpha(1f);
                }
                if (bitmapListener != null) bitmapListener.onBitmapApplied(bm);
                return;
            }
            setAlpha(1f);
            crossfade.transitionTo(bm);
            final long minFrameIntervalMs =
                    heroCrossfadeFrameIntervalMs(android.os.Build.VERSION.SDK_INT);
            final HomeAmbient.TvBackdropFramePacer pacer =
                    minFrameIntervalMs > 0L
                            ? (backdropFramePacer != null
                                    ? backdropFramePacer
                                    : new HomeAmbient.TvBackdropFramePacer(minFrameIntervalMs, 6L))
                            : null;
            crossfade.setDrawPacer(pacer);
            if (pacer != null) {
                pacer.recordSubmission(android.os.SystemClock.uptimeMillis());
            }
            final android.animation.TimeInterpolator visualCurve =
                    MotionTokens.createDecelerateInterpolator();
            final boolean[] animCancelled = {false};
            android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(HERO_CROSSFADE_DURATION_MS);
            anim.setInterpolator(MotionTokens.createLinearInterpolator());
            anim.addUpdateListener(
                    a -> {
                        if (animCancelled[0] || animator != a) return;
                        float linearProgress = (Float) a.getAnimatedValue();
                        boolean terminal = linearProgress >= 0.999f;
                        float visualAlpha =
                                terminal ? 1f : visualCurve.getInterpolation(linearProgress);
                        if (!shouldAdvanceHeroCrossfadeFrame(
                                pacer,
                                android.os.SystemClock.uptimeMillis(),
                                visualAlpha,
                                linearProgress,
                                crossfade.isFinished())) {
                            return;
                        }
                        crossfade.setProgress(visualAlpha, terminal);
                    });
            anim.addListener(
                    new android.animation.AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationCancel(android.animation.Animator animation) {
                            animCancelled[0] = true;
                        }

                        @Override
                        public void onAnimationEnd(android.animation.Animator animation) {
                            boolean wasActive = (animator == animation);
                            if (wasActive) {
                                animator = null;
                            }
                            if (animCancelled[0] || !wasActive) return;
                            if (!crossfade.isFinished()) {
                                if (pacer != null) {
                                    pacer.recordSubmission(android.os.SystemClock.uptimeMillis());
                                }
                                crossfade.finishTransition();
                            }
                        }
                    });
            animator = anim;
            anim.start();
            if (bitmapListener != null) bitmapListener.onBitmapApplied(bm);
        }

        void stopCrossfade() {
            if (animator != null) {
                android.animation.ValueAnimator prevAnim = animator;
                animator = null;
                prevAnim.cancel();
            }
            crossfade.finishTransition();
        }

        @Override
        protected void onDetachedFromWindow() {
            if (animator != null) {
                android.animation.ValueAnimator prevAnim = animator;
                animator = null;
                prevAnim.cancel();
            }
            crossfade.finishTransition();
            super.onDetachedFromWindow();
        }
    }

    static final class HeroAmbientPlaceholderView extends View {
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private int c0 = 0xff162032;
        private int c1 = 0xff1f1930;
        private int cachedW = -1;
        private int cachedH = -1;
        private int cachedC0 = 0;
        private int cachedC1 = 0;
        private android.graphics.Shader glowShader;

        HeroAmbientPlaceholderView(android.content.Context context) {
            super(context);
            setBackground(null);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setPaletteForTitle(String title) {
            int base = MobileDetailScreen.defaultAmbientForTitle(title);
            int sec = HomeAmbient.harmonizeSecondary(base, 0xff283548);
            setColors(base, sec);
        }

        void setColors(int primary, int secondary) {
            if (primary == c0 && secondary == c1) return;
            c0 = primary;
            c1 = secondary;
            glowShader = null;
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (glowShader == null
                    || cachedW != w
                    || cachedH != h
                    || cachedC0 != c0
                    || cachedC1 != c1) {
                cachedW = w;
                cachedH = h;
                cachedC0 = c0;
                cachedC1 = c1;
                int core =
                        Color.argb(
                                132,
                                Math.min(255, Color.red(c0) + 28),
                                Math.min(255, Color.green(c0) + 34),
                                Math.min(255, Color.blue(c0) + 46));
                int mid =
                        Color.argb(
                                68,
                                Math.min(255, Color.red(c1) + 14),
                                Math.min(255, Color.green(c1) + 18),
                                Math.min(255, Color.blue(c1) + 26));
                int edge = Color.argb(0, Color.red(c1), Color.green(c1), Color.blue(c1));
                glowShader =
                        new android.graphics.RadialGradient(
                                w * 0.70f,
                                h * 0.34f,
                                Math.max(w, h) * 0.68f,
                                new int[] {core, mid, edge},
                                new float[] {0f, 0.48f, 1f},
                                android.graphics.Shader.TileMode.CLAMP);
            }
            paint.setShader(glowShader);
            canvas.drawRect(0f, 0f, w, h, paint);
            paint.setShader(null);
        }
    }

    static final class HeroFeatherScrimView extends View {
        static final float LEFT_SCRIM_WIDTH_RATIO = 0.48f;
        static final int LEFT_SCRIM_MAX_COLOR = 0xbe0b0e14;
        static final int TOP_SCRIM_MAX_DP = 64;

        private final android.graphics.Paint scrimPaint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private int cachedW = -1;
        private int cachedH = -1;
        private float cachedLeftW;
        private float cachedTopH;
        private android.graphics.LinearGradient leftScrim;
        private android.graphics.LinearGradient topScrim;

        HeroFeatherScrimView(android.content.Context context) {
            super(context);
            setBackground(null);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (w != cachedW || h != cachedH || leftScrim == null) {
                cachedW = w;
                cachedH = h;
                cachedLeftW = w * LEFT_SCRIM_WIDTH_RATIO;
                float density =
                        getResources() != null ? getResources().getDisplayMetrics().density : 2f;
                float topScrimPx = TOP_SCRIM_MAX_DP * Math.max(0.5f, density);
                cachedTopH = Math.min(topScrimPx, h * 0.18f);
                leftScrim =
                        new android.graphics.LinearGradient(
                                0f,
                                0f,
                                cachedLeftW,
                                0f,
                                new int[] {
                                    LEFT_SCRIM_MAX_COLOR,
                                    0x990b0e14,
                                    0x5c0b0e14,
                                    0x240b0e14,
                                    0x000b0e14
                                },
                                new float[] {0f, 0.28f, 0.56f, 0.80f, 1f},
                                android.graphics.Shader.TileMode.CLAMP);
                topScrim =
                        new android.graphics.LinearGradient(
                                0f,
                                0f,
                                0f,
                                Math.max(1f, cachedTopH),
                                new int[] {0x5c0b0e14, 0x240b0e14, 0x000b0e14},
                                new float[] {0f, 0.55f, 1f},
                                android.graphics.Shader.TileMode.CLAMP);
            }
            scrimPaint.setShader(leftScrim);
            canvas.drawRect(0f, 0f, cachedLeftW, h, scrimPaint);
            scrimPaint.setShader(topScrim);
            canvas.drawRect(0f, 0f, w, cachedTopH, scrimPaint);
            scrimPaint.setShader(null);
        }
    }

    final class AmbientPoster extends ImageView implements ImageLoader.FocusSizedPoster {
        public boolean reservesFocusPixels() {
            return curatedItem != null;
        }

        Cms.Video curatedItem;
        private int requestedGeneration = Integer.MIN_VALUE;
        private int tmdbUpgradeGeneration = Integer.MIN_VALUE;
        private long requestedAt;
        private boolean portraitFallbackDeferred;
        private final Rect visibleRect = new Rect();

        boolean needsCuratedArt() {
            return (requestedGeneration != a.generation || portraitFallbackDeferred)
                    && curatedItem != null
                    && getDrawable() == null;
        }

        boolean needsFocusedCuratedArt() {
            if (curatedItem == null || getDrawable() != null) return false;
            if (needsCuratedArt()) return true;
            return android.os.SystemClock.uptimeMillis() - requestedAt >= 10_000L;
        }

        void requestFocusedCuratedArt() {
            // Permit a fresh attempt on a later visit to an empty tile. Rebinding an in-flight
            // poster changes its bind token and discards the bitmap already being decoded.
            if (getDrawable() == null
                    && android.os.SystemClock.uptimeMillis() - requestedAt >= 10_000L)
                requestedGeneration = Integer.MIN_VALUE;
            requestCuratedArt();
        }

        void requestCuratedArt() {
            if (!needsCuratedArt()) return;
            int generation = a.generation;
            if (requestedGeneration == generation && portraitFallbackDeferred) {
                requestVisibleFallback(generation);
                return;
            }
            portraitFallbackDeferred = false;
            requestedGeneration = generation;
            requestedAt = android.os.SystemClock.uptimeMillis();
            String src = curatedItem.poster == null ? "" : curatedItem.poster.trim();
            if (!src.isEmpty()) {
                a.poster(src, this);
                if (!ImmersivePoster.isAlreadyTmdbPosterUrl(a, src)) {
                    postDelayed(() -> requestVisibleTmdbUpgrade(generation), 900);
                }
            }
            postDelayed(() -> requestVisibleFallback(generation), src.isEmpty() ? 0 : 1600);
        }

        private void requestVisibleTmdbUpgrade(int generation) {
            if (generation != a.generation
                    || curatedItem == null
                    || tmdbUpgradeGeneration == generation) {
                return;
            }
            if (navigationBusy || !isShown() || !getGlobalVisibleRect(visibleRect)) {
                return;
            }
            tmdbUpgradeGeneration = generation;
            ImmersivePoster.upgradeToPreferredTmdbPortrait(a, curatedItem, this, generation);
        }

        private void requestVisibleFallback(int generation) {
            if (generation != a.generation || getDrawable() != null) return;
            portraitFallbackDeferred =
                    navigationBusy || !isShown() || !getGlobalVisibleRect(visibleRect);
            if (portraitFallbackDeferred) {
                // A visible-range scan reopens this request on return, without restarting the
                // source image.
                if (navigationBusy) viewportPostersDeferred = true;
                return;
            }
            ImmersivePoster.loadCuratedPortrait(a, curatedItem, this, generation);
        }

        private boolean suppressingImageLayout;

        AmbientPoster() {
            super(a);
        }

        @Override
        public boolean hasOverlappingRendering() {
            return getBackground() != null;
        }

        @Override
        public void requestLayout() {
            if (suppressingImageLayout) return;
            super.requestLayout();
        }

        @Override
        public void setImageDrawable(android.graphics.drawable.Drawable drawable) {
            android.view.ViewGroup.LayoutParams lp = getLayoutParams();
            boolean canSuppress =
                    canSuppressImageRelayout(
                            isLaidOut(),
                            getWidth(),
                            getHeight(),
                            lp != null ? lp.width : 0,
                            lp != null ? lp.height : 0,
                            getScaleType());
            boolean prev = suppressingImageLayout;
            suppressingImageLayout = prev || canSuppress;
            try {
                super.setImageDrawable(drawable);
            } finally {
                suppressingImageLayout = prev;
            }
            if (canSuppress) invalidate();
        }

        @Override
        public void setImageBitmap(android.graphics.Bitmap bitmap) {
            android.view.ViewGroup.LayoutParams lp = getLayoutParams();
            boolean canSuppress =
                    canSuppressImageRelayout(
                            isLaidOut(),
                            getWidth(),
                            getHeight(),
                            lp != null ? lp.width : 0,
                            lp != null ? lp.height : 0,
                            getScaleType());
            boolean prev = suppressingImageLayout;
            suppressingImageLayout = prev || canSuppress;
            try {
                super.setImageBitmap(bitmap);
            } finally {
                suppressingImageLayout = prev;
            }
            if (canSuppress) invalidate();
            if (ambient != null) ambient.posterReady(this);
        }
    }

    /**
     * Pure-JVM predicate determining whether an {@link AmbientPoster} has non-{@code WRAP_CONTENT}
     * bounds with {@code CENTER_CROP}, allowing {@code setImageBitmap} to skip a full-window {@code
     * requestLayout()} traversal during active TV scrolling.
     */
    static boolean canSuppressImageRelayout(
            boolean laidOut,
            int viewWidth,
            int viewHeight,
            int lpWidth,
            int lpHeight,
            ImageView.ScaleType scaleType) {
        return laidOut
                && viewWidth > 0
                && viewHeight > 0
                && lpWidth != 0
                && lpHeight != 0
                && lpWidth != android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                && lpHeight != android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                && scaleType == ImageView.ScaleType.CENTER_CROP;
    }

    static final class SourceChevron extends android.graphics.drawable.Drawable {
        final android.graphics.Paint paint = new android.graphics.Paint(3);
        final android.graphics.Path path = new android.graphics.Path();
        final MainActivity a;

        SourceChevron(MainActivity a) {
            this.a = a;
            paint.setColor(0xe6e8eff8);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(a.dp(1.4f));
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            setBounds(0, 0, a.dp(10), a.dp(10));
        }

        void setFocused(boolean focused) {
            paint.setColor(focused ? 0xffffffff : 0xe6e8eff8);
            invalidateSelf();
        }

        @Override
        protected void onBoundsChange(android.graphics.Rect b) {
            path.rewind();
            path.moveTo(b.left + b.width() * .15f, b.top + b.height() * .35f);
            path.lineTo(b.exactCenterX(), b.top + b.height() * .65f);
            path.lineTo(b.left + b.width() * .85f, b.top + b.height() * .35f);
        }

        public void draw(android.graphics.Canvas canvas) {
            canvas.drawPath(path, paint);
        }

        public void setAlpha(int value) {
            paint.setAlpha(value);
        }

        public void setColorFilter(android.graphics.ColorFilter value) {
            paint.setColorFilter(value);
        }

        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    /** Late home data must not pull focus back once the user has moved it (dock, account panel). */
    void restoreFocus() {
        a.ui.post(
                () -> {
                    if (!active() || a.current == null) return;
                    if (pendingSwitchAnchor != null && pendingSwitchAnchor.userMovedFocus) {
                        return;
                    }
                    if (pendingSwitchAnchor != null
                            && pendingSwitchAnchor.canApplyFocus(
                                    ticket,
                                    sourceSwitchSerial,
                                    site == null ? "" : site.key,
                                    hasModalDialogOpen())) {
                        alignSwitchAnchorIfActive(false);
                        return;
                    }
                    View saved =
                            a.current.focus == null
                                    ? null
                                    : a.root.findViewWithTag(a.current.focus);
                    View now = a.getCurrentFocus();
                    if (saved != null
                            && saved.isShown()
                            && saved.isFocusable()
                            && (now == null || now == a.autoFocus || now == saved)) {
                        saved.requestFocus();
                        a.autoFocus = saved;
                        a.scroll.scrollTo(0, a.current.scroll);
                        syncBackdropScrollState(a.current.scroll);
                        if (ambient != null) {
                            ambient.setScrollReveal(
                                    HomeAmbient.computeScrollReveal(
                                            a.current.scroll, curatedHeroHeightPx));
                            ImageView savedPoster = TvV17PosterCard.findPosterView(saved);
                            if (savedPoster instanceof AmbientPoster) {
                                maybeFollowCardAmbient(savedPoster);
                            }
                        }
                    }
                });
    }
}
