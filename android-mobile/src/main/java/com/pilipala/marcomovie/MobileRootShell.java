package com.pilipala.marcomovie;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Modular Android Mobile & Tablet root shell using Android 16 / Material 3 Expressive floating
 * navigation bar + Apple-grade interruptible {@link MotionSpring} physics:
 *
 * <ul>
 *   <li>{@code 4 + 1} Material 3 Expressive floating stadium bar ({@code 发现 · 直播 · 片库 · 设置}) with
 *       icon-hugging elastic spring pill indicator + detached circular Search FAB that morphs into
 *       a rounded squircle when active; unified full-width 5-tab bar in style 1; vertical tonal
 *       side rail on landscape tablets.
 *   <li>Fixed-bounds {@link FrameLayout} dock stage with single-spring strictly non-overlapping
 *       two-phase cross-morph ({@link #computeDockMorphAlphas(float)}) and hysteresis scroll
 *       tracker ({@link DockScrollTracker}) — mathematically guaranteeing zero layout jitter and
 *       zero ghost icons while scrolling.
 *   <li>Top immersive status-bar fade veil + live {@link WindowInsets} syncing for true Android
 *       15/16 Edge-to-Edge across all 5 tabs.
 * </ul>
 */
final class MobileRootShell {
    static final int TAB_HOME = 0;
    static final int TAB_LIVE = 1;
    static final int TAB_LIBRARY = 2;
    static final int TAB_SETTINGS = 3;
    static final int TAB_SEARCH = 4;

    static final int DOCK_POS_AUTO = 0;
    static final int DOCK_POS_BOTTOM = 1;
    static final int DOCK_POS_TOP = 2;
    static final int DOCK_POS_LEFT = 3;
    static final int DOCK_POS_RIGHT = 4;

    static final int SHELL_STYLE_EDITORIAL = 0;
    static final int SHELL_STYLE_CLASSIC = 1;

    static int clampShellChromeStyle(int raw) {
        return raw == SHELL_STYLE_CLASSIC ? SHELL_STYLE_CLASSIC : SHELL_STYLE_EDITORIAL;
    }

    static int resolveShellChromeStyle(MainActivity a) {
        if (a == null) return SHELL_STYLE_EDITORIAL;
        return clampShellChromeStyle(
                a.mobilePrefs().getInt(Prefs.SHELL_CHROME_STYLE, SHELL_STYLE_EDITORIAL));
    }

    static boolean isClassicChromeStyle(MainActivity a) {
        return resolveShellChromeStyle(a) == SHELL_STYLE_CLASSIC;
    }

    static int toggledShellChromeStyle(int current) {
        return clampShellChromeStyle(current) == SHELL_STYLE_CLASSIC
                ? SHELL_STYLE_EDITORIAL
                : SHELL_STYLE_CLASSIC;
    }

    static String shellChromeStyleLabel(int style) {
        return clampShellChromeStyle(style) == SHELL_STYLE_CLASSIC ? "经典悬浮" : "灵动胶囊";
    }

    static String shellChromeToggleMenuLabel(int currentStyle) {
        return clampShellChromeStyle(currentStyle) == SHELL_STYLE_CLASSIC
                ? "切换灵动胶囊样式"
                : "切换经典顶栏与底栏";
    }

    private static final String FEATURE_HINGE_ANGLE = "android.hardware.sensor.hinge_angle";

    private static final String[] TAB_NAMES = {"发现", "直播", "我的", "设置", "搜索"};
    private static final int[] TAB_ICON_IDS = {
        MobileIcons.IC_DISCOVER,
        MobileIcons.IC_LIVE,
        MobileIcons.IC_LIBRARY,
        MobileIcons.IC_SETTINGS,
        MobileIcons.IC_SEARCH
    };

    static volatile int activeTab = TAB_HOME;
    static int lastPrimaryTab = TAB_HOME;
    static int librarySubTab = 0;
    static int settingsSubPage = 0;
    static String settingsHighlightKey = "";
    static String pendingSearchKeyword = "";
    private static int pendingRelayoutTab = -1;
    private static int pendingRelayoutScrollY = -1;

    static void recordRelayoutScrollState(int tab, int scrollY) {
        pendingRelayoutTab = tab;
        pendingRelayoutScrollY = Math.max(0, scrollY);
    }

    static int peekPendingRelayoutTab() {
        return pendingRelayoutTab;
    }

    static int consumeRelayoutScrollForTab(int tab) {
        if (pendingRelayoutTab != tab) return -1;
        int y = pendingRelayoutScrollY;
        pendingRelayoutTab = -1;
        pendingRelayoutScrollY = -1;
        return y;
    }

    static void clearPendingRelayoutScrollState() {
        pendingRelayoutTab = -1;
        pendingRelayoutScrollY = -1;
    }

    final MainActivity a;
    boolean destroyed;
    FrameLayout shellRoot;
    MobileEditorialChrome.HorizontalTabSwipeContainer swipeHost;
    FrameLayout overlayPageHost;
    FrameLayout contentContainer;
    AmbientCanvasView ambientCanvas;
    View statusBarVeil;
    View bottomCollapsedMist;
    MobileEditorialChrome.PersistentTopBarView persistentTopBar;
    MobileDynamicPill.Controller dynamicPill;
    FrameLayout floatingDockWrap;

    private static final class PrimaryTabChrome {
        boolean overDarkHero;
        boolean scrolled;
        boolean useBrandHub;
        Runnable brandTap;
        Runnable brandLongPress;
        List<MobileEditorialChrome.TopActionSpec> actionSpecs;
    }

    private final boolean[] primaryPageRendered = new boolean[3];
    private final FrameLayout[] classicTabSlots = new FrameLayout[5];
    private final PrimaryTabChrome[] tabChrome = {
        new PrimaryTabChrome(), new PrimaryTabChrome(), new PrimaryTabChrome()
    };
    private int renderingPrimaryIdx = -1;
    private String cachedHomeSiteKey = null;
    private int cachedHomeSectionsRev = -1;
    private long cachedHomeHistoryRev = -1L;
    private long cachedLibraryHistoryRev = -1L;
    private long cachedLibraryDownloadRev = -1L;
    private int cachedLibrarySubTab = -1;
    private int cachedLibraryLayoutMode = -1;
    private int cachedLiveCatalogRev = -1;
    private FrameLayout cachedSettingsRootSlot;
    private boolean cachedSettingsRootReady;
    private static volatile Boolean sCachedHasHingeFeature;
    LinearLayout expandedDockLayer;
    LinearLayout collapsedDockLayer;
    LinearLayout mainCapsule;
    View collapsedPill;
    View searchBubble;
    View collapsedSearchBubble;
    boolean dockCollapsed;
    boolean renderedPortrait;
    private boolean renderedDark;
    private int renderedAccent;
    boolean isSideRailLayout;
    int activeDockPosition = DOCK_POS_BOTTOM;
    private int renderedDockPref = DOCK_POS_AUTO;
    private int hiddenDockTab;
    private boolean unifiedDock;
    boolean classicChromeStyle;

    boolean isClassicChromeStyle() {
        return classicChromeStyle;
    }

    /** Stable tab IDs in display order. Detached search is rendered separately. */
    static int[] dockTabs(int hidden, boolean includeSearch) {
        int end = includeSearch ? TAB_SEARCH + 1 : TAB_SEARCH;
        boolean hideOne = hidden >= TAB_HOME && hidden < TAB_SEARCH;
        int[] tabs = new int[end - (hideOne ? 1 : 0)];
        int pos = 0;
        for (int tab = TAB_HOME; tab < end; tab++) {
            if (!hideOne || tab != hidden) tabs[pos++] = tab;
        }
        return tabs;
    }

    private FrameLayout sideRailWrap;
    private boolean inSystemPip;
    private final List<View> pipHiddenShellViews = new ArrayList<>();
    private final List<Integer> pipHiddenShellVis = new ArrayList<>();
    private android.graphics.drawable.Drawable pipSavedShellBg;
    private int[] pipSavedContentPadding;
    private int lastRenderedTab = -1;
    private int lastInsetTop;
    private int lastInsetBottom;
    private int lastInsetLeft;
    private int lastInsetRight;

    /**
     * Pure-JVM check determining whether a layout change requires rebuilding the shell and Hero
     * carousel (handles orientation switches, Dock-edge changes, AND same-orientation foldable
     * fold/unfold or split-screen width changes).
     */
    static boolean shouldRelayoutForResize(
            boolean prevPortrait,
            int prevWidthPx,
            int prevDockPos,
            int nextW,
            int nextH,
            int nextDockPos,
            int widthThresholdPx) {
        if (nextW <= 0 || nextH <= 0) return false;
        boolean orientChanged = (nextW < nextH) != prevPortrait;
        boolean dockChanged = nextDockPos != prevDockPos;
        boolean widthChanged =
                prevWidthPx > 0 && Math.abs(nextW - prevWidthPx) >= Math.max(1, widthThresholdPx);
        return orientChanged || dockChanged || widthChanged;
    }

    /** Pure-JVM viewport-clamped box &amp; scrollability plan for the Dock quick-action menu. */
    static final class QuickMenuLayout {
        final int left;
        final int top;
        final int width;
        final int height;
        final boolean scrollable;

        QuickMenuLayout(int left, int top, int width, int height, boolean scrollable) {
            this.left = left;
            this.top = top;
            this.width = width;
            this.height = height;
            this.scrollable = scrollable;
        }
    }

    static QuickMenuLayout computeQuickMenuLayout(
            int dockPos,
            int rootW,
            int rootH,
            int insetL,
            int insetT,
            int insetR,
            int insetB,
            int ancLeft,
            int ancTop,
            int ancW,
            int ancH,
            int contentW,
            int contentH,
            int padPx,
            int gapPx) {
        int safePad = Math.max(0, padPx);
        int maxW = Math.max(1, rootW - Math.max(0, insetL) - Math.max(0, insetR) - safePad * 2);
        int maxH = Math.max(1, rootH - Math.max(0, insetT) - Math.max(0, insetB) - safePad * 2);
        int menuW = Math.min(maxW, Math.max(1, contentW));
        boolean scrollable = contentH > maxH;
        int menuH = scrollable ? maxH : Math.max(1, contentH);
        int[] origin =
                computeQuickMenuOrigin(
                        dockPos, rootW, rootH, insetL, insetT, insetR, insetB, ancLeft, ancTop,
                        ancW, ancH, menuW, menuH, safePad, gapPx);
        return new QuickMenuLayout(origin[0], origin[1], menuW, menuH, scrollable);
    }

    /**
     * Pure-JVM viewport-clamped anchor math for the Dock quick-action menu across all four Dock
     * edges (Top / Bottom / Left / Right), guaranteed to stay strictly within real viewport bounds
     * and system insets regardless of menu height or split-screen compactness.
     */
    static int[] computeQuickMenuOrigin(
            int dockPos,
            int rootW,
            int rootH,
            int insetL,
            int insetT,
            int insetR,
            int insetB,
            int ancLeft,
            int ancTop,
            int ancW,
            int ancH,
            int menuW,
            int menuH,
            int padPx,
            int gapPx) {
        int minLeft = Math.max(0, insetL) + Math.max(0, padPx);
        int maxLeft = Math.max(minLeft, rootW - Math.max(0, insetR) - menuW - Math.max(0, padPx));
        int minTop = Math.max(0, insetT) + Math.max(0, padPx);
        int maxTop = Math.max(minTop, rootH - Math.max(0, insetB) - menuH - Math.max(0, padPx));

        int rawLeft;
        int rawTop;
        if (dockPos == DOCK_POS_LEFT) {
            rawLeft = ancLeft + ancW + gapPx;
            rawTop = ancTop;
        } else if (dockPos == DOCK_POS_RIGHT) {
            rawLeft = ancLeft - menuW - gapPx;
            rawTop = ancTop;
        } else if (dockPos == DOCK_POS_TOP) {
            rawLeft = (ancLeft + ancW / 2) - menuW / 2;
            rawTop = ancTop + ancH + gapPx;
        } else {
            rawLeft = (ancLeft + ancW / 2) - menuW / 2;
            rawTop = ancTop - menuH - gapPx;
        }
        int clampedLeft = Math.max(minLeft, Math.min(maxLeft, rawLeft));
        int clampedTop = Math.max(minTop, Math.min(maxTop, rawTop));
        return new int[] {clampedLeft, clampedTop};
    }

    /**
     * Pure-JVM large-screen tablet &amp; foldable detector.
     *
     * <p>Returns {@code true} for Android tablets, unfolded book-style foldables, and devices
     * advertising {@code android.hardware.sensor.hinge_angle} (even while folded on the outer cover
     * screen), while staying {@code false} for ordinary bar phones in both portrait and landscape
     * orientations.
     */
    static boolean isTabletOrFoldableDevice(
            int smallestScreenWidthDp,
            int screenLayoutSize,
            float windowWidthDp,
            float windowHeightDp,
            boolean hasHingeAngleFeature) {
        if (hasHingeAngleFeature) return true;
        if (smallestScreenWidthDp >= 580) return true;
        if (screenLayoutSize >= android.content.res.Configuration.SCREENLAYOUT_SIZE_LARGE) {
            return true;
        }
        return Math.min(windowWidthDp, windowHeightDp) >= 540f;
    }

    static boolean isTabletOrFoldable(MainActivity a) {
        if (a == null || a.isTvDevice()) return false;
        int swDp = 0;
        int layoutSize = 0;
        float density = 1f;
        try {
            android.content.res.Resources res = a.getResources();
            if (res != null) {
                if (res.getDisplayMetrics() != null && res.getDisplayMetrics().density > 0f) {
                    density = res.getDisplayMetrics().density;
                }
                android.content.res.Configuration cfg = res.getConfiguration();
                if (cfg != null) {
                    swDp = cfg.smallestScreenWidthDp;
                    layoutSize =
                            cfg.screenLayout
                                    & android.content.res.Configuration.SCREENLAYOUT_SIZE_MASK;
                }
            }
            android.content.res.Configuration sysCfg =
                    android.content.res.Resources.getSystem().getConfiguration();
            if (sysCfg != null) {
                swDp = Math.max(swDp, sysCfg.smallestScreenWidthDp);
                int sysSize =
                        sysCfg.screenLayout
                                & android.content.res.Configuration.SCREENLAYOUT_SIZE_MASK;
                layoutSize = Math.max(layoutSize, sysSize);
            }
        } catch (Throwable ignored) {
        }
        boolean hasHinge = false;
        Boolean cachedHinge = sCachedHasHingeFeature;
        if (cachedHinge != null) {
            hasHinge = cachedHinge;
        } else {
            try {
                if (a.getPackageManager() != null) {
                    hasHinge = a.getPackageManager().hasSystemFeature(FEATURE_HINGE_ANGLE);
                    sCachedHasHingeFeature = hasHinge;
                }
            } catch (Throwable ignored) {
            }
        }
        float winWDp = a.windowWidth() / density;
        float winHDp = a.windowHeight() / density;
        return isTabletOrFoldableDevice(swDp, layoutSize, winWDp, winHDp, hasHinge);
    }

    /**
     * Pure-JVM resolver turning the saved {@link Prefs#TABLET_DOCK_POSITION} preference into one of
     * the four concrete edges ({@link #DOCK_POS_TOP}, {@link #DOCK_POS_BOTTOM}, {@link
     * #DOCK_POS_LEFT}, {@link #DOCK_POS_RIGHT}).
     */
    static int resolveDockPosition(
            int savedPref, boolean isTabletOrFoldable, float windowWidthDp, boolean portrait) {
        if (isTabletOrFoldable) {
            if (savedPref == DOCK_POS_BOTTOM
                    || savedPref == DOCK_POS_TOP
                    || savedPref == DOCK_POS_LEFT
                    || savedPref == DOCK_POS_RIGHT) {
                return savedPref;
            }
        }
        return (windowWidthDp >= 640f && !portrait) ? DOCK_POS_LEFT : DOCK_POS_BOTTOM;
    }

    static int resolveDockPositionForSnapshot(
            int preference, boolean largeDevice, MobileWindowState.WindowSnapshot snapshot) {
        MobilePostureLayout.Spec layout = MobilePostureLayout.compute(snapshot, 0, 0, 0, 0);
        float widthDp = layout.safeRectPx.width() / layout.density;
        float heightDp = layout.safeRectPx.height() / layout.density;
        if (largeDevice
                && widthDp >= 600f
                && heightDp >= 480f
                && preference >= DOCK_POS_BOTTOM
                && preference <= DOCK_POS_RIGHT) {
            return preference;
        }
        // The unfolded near-square layout gets its width back for both cabins. A tablet in
        // a narrow split window (or a foldable cover) must not inherit the wide device rail.
        return layout.posture == MobilePostureLayout.Posture.TABLET_LANDSCAPE
                        && widthDp >= 760f
                        && heightDp >= 480f
                ? DOCK_POS_LEFT
                : DOCK_POS_BOTTOM;
    }

    private static MobileWindowState.WindowSnapshot reconciledWindowSnapshot(MainActivity a) {
        if (a == null || a.windowTracker == null) return null;
        MobileWindowState.WindowSnapshot snap = a.windowTracker.currentSnapshot();
        if (snap == null || snap.widthPx <= 0 || snap.heightPx <= 0) return null;
        int uw = a.usableWidth;
        int uh = a.usableHeight;
        if (uw > 0
                && uh > 0
                && !snap.foldFeature.present
                && ((uw < uh) != (snap.widthPx < snap.heightPx))) {
            return new MobileWindowState.WindowSnapshot(
                    uw,
                    uh,
                    snap.density,
                    snap.fontScale,
                    snap.systemBars,
                    snap.displayCutout,
                    snap.cutoutBounds,
                    snap.foldFeature,
                    snap.inMultiWindow,
                    snap.reducedMotion);
        }
        return snap;
    }

    private static int currentEffectiveDockPosition(MainActivity a) {
        MobileWindowState.WindowSnapshot snap = reconciledWindowSnapshot(a);
        if (snap != null) {
            float widthDp = snap.widthDp();
            float heightDp = snap.heightDp();
            int pref = a.mobilePrefs().getInt(Prefs.TABLET_DOCK_POSITION, DOCK_POS_AUTO);
            boolean tabletOrFold =
                    isTabletOrFoldable(a)
                            || Math.min(widthDp, heightDp) >= 540f
                            || snap.foldFeature.present;
            return resolveDockPositionForSnapshot(pref, tabletOrFold, snap);
        }
        float density =
                a.getResources() != null && a.getResources().getDisplayMetrics() != null
                        ? Math.max(1f, a.getResources().getDisplayMetrics().density)
                        : 1f;
        float widthDp = a.windowWidth() / density;
        int pref = a.mobilePrefs().getInt(Prefs.TABLET_DOCK_POSITION, DOCK_POS_AUTO);
        return resolveDockPosition(pref, isTabletOrFoldable(a), widthDp, a.isPortrait());
    }

    private static int effectiveDockPositionForCurrentStyle(MainActivity a) {
        if (!isClassicChromeStyle(a)) return DOCK_POS_BOTTOM;
        return currentEffectiveDockPosition(a);
    }

    int getSideRailLeftPx() {
        if (activeDockPosition != DOCK_POS_LEFT) return 0;
        if (sideRailWrap != null && sideRailWrap.getWidth() > 0) {
            return sideRailWrap.getWidth();
        }
        return Math.max(0, lastInsetLeft) + a.dp(94);
    }

    int getSideRailRightPx() {
        if (activeDockPosition != DOCK_POS_RIGHT) return 0;
        if (sideRailWrap != null && sideRailWrap.getWidth() > 0) {
            return sideRailWrap.getWidth();
        }
        return Math.max(0, lastInsetRight) + a.dp(94);
    }

    /**
     * Effective stage width available to page content after deducting any active side rail and
     * horizontal contentContainer insets (cutout / gesture / side navigation bar).
     */
    int getContentStageWidthPx() {
        int rawW = a != null ? Math.max(1, a.windowWidth()) : 1080;
        int railLeft = getSideRailLeftPx();
        int railRight = getSideRailRightPx();
        int extraInsetH = 0;
        if (activeDockPosition == DOCK_POS_LEFT) {
            extraInsetH = Math.max(0, lastInsetRight);
        } else if (activeDockPosition == DOCK_POS_RIGHT) {
            extraInsetH = Math.max(0, lastInsetLeft);
        } else {
            extraInsetH = Math.max(0, lastInsetLeft) + Math.max(0, lastInsetRight);
        }
        return Math.max(a != null ? a.dp(240) : 240, rawW - railLeft - railRight - extraInsetH);
    }

    MobilePostureLayout.AdaptiveShellSpec currentAdaptiveSpec() {
        MobileWindowState.WindowSnapshot snap = reconciledWindowSnapshot(a);
        if (snap != null) {
            return MobilePostureLayout.computeAdaptiveShell(snap);
        }
        float density =
                a != null
                                && a.getResources() != null
                                && a.getResources().getDisplayMetrics() != null
                        ? Math.max(1f, a.getResources().getDisplayMetrics().density)
                        : 1f;
        int w = a != null ? Math.max(1, a.windowWidth()) : 1080;
        int h = a != null ? Math.max(1, a.windowHeight()) : 2400;
        MobileWindowState.WindowSnapshot fallback =
                new MobileWindowState.WindowSnapshot(
                        w,
                        h,
                        density,
                        1f,
                        MobileWindowState.InsetsPx.EMPTY,
                        MobileWindowState.InsetsPx.EMPTY,
                        null,
                        MobileWindowState.FoldFeatureInfo.NONE,
                        false,
                        false);
        return MobilePostureLayout.computeAdaptiveShell(fallback);
    }

    int getPersistentTopBarHeightPx() {
        if (classicChromeStyle) {
            return Math.max(a.statusBarHeight(), lastInsetTop);
        }
        if (persistentTopBar != null && persistentTopBar.getVisibility() == View.VISIBLE) {
            return persistentTopBar.getBarHeightPx();
        }
        MobilePostureLayout.AdaptiveShellSpec adaptive = currentAdaptiveSpec();
        return Math.max(a.statusBarHeight(), lastInsetTop) + a.dp(adaptive.topBarHeightDp);
    }

    private int resolveTargetChromeSlot() {
        if (renderingPrimaryIdx >= 0 && renderingPrimaryIdx < tabChrome.length) {
            return renderingPrimaryIdx;
        }
        return MobileEditorialChrome.indexOfPrimaryTab(activeTab);
    }

    private void applyPrimaryTabChrome(int primaryIdx) {
        if (persistentTopBar == null || primaryIdx < 0 || primaryIdx >= tabChrome.length) return;
        PrimaryTabChrome st = tabChrome[primaryIdx];
        if (st.useBrandHub) {
            persistentTopBar.setRightBrandHub(st.brandTap, st.brandLongPress);
        } else {
            persistentTopBar.setRightActions(st.actionSpecs);
        }
        persistentTopBar.setOverHero(st.overDarkHero);
        persistentTopBar.setScrolled(st.scrolled);
        a.updateMobileStatusBarIconPolarity(st.overDarkHero);
    }

    boolean isHomeTabActive() {
        return activeTab == TAB_HOME && a != null && !a.isFinishing() && a.root == shellRoot;
    }

    void updateTopBarOverHero(int targetTab, boolean overHero) {
        int slot = MobileEditorialChrome.indexOfPrimaryTab(targetTab);
        if (slot >= 0) {
            tabChrome[slot].overDarkHero = overHero;
        }
        if (persistentTopBar != null
                && activeTab == targetTab
                && a != null
                && !a.isFinishing()
                && a.root == shellRoot) {
            persistentTopBar.setOverHero(overHero);
        }
    }

    void updateTopBarScrolled(int targetTab, boolean scrolled) {
        int slot = MobileEditorialChrome.indexOfPrimaryTab(targetTab);
        if (slot >= 0) {
            tabChrome[slot].scrolled = scrolled;
        }
        if (persistentTopBar != null
                && activeTab == targetTab
                && a != null
                && !a.isFinishing()
                && a.root == shellRoot) {
            persistentTopBar.setScrolled(scrolled);
        }
    }

    void updateTopBarOverHero(boolean overHero) {
        int slot = resolveTargetChromeSlot();
        if (slot >= 0) {
            tabChrome[slot].overDarkHero = overHero;
        }
        if (persistentTopBar != null
                && slot == MobileEditorialChrome.indexOfPrimaryTab(activeTab)) {
            persistentTopBar.setOverHero(overHero);
        }
    }

    void updateTopBarScrolled(boolean scrolled) {
        int slot = resolveTargetChromeSlot();
        if (slot >= 0) {
            tabChrome[slot].scrolled = scrolled;
        }
        if (persistentTopBar != null
                && slot == MobileEditorialChrome.indexOfPrimaryTab(activeTab)) {
            persistentTopBar.setScrolled(scrolled);
        }
    }

    void setTopBarActions(List<MobileEditorialChrome.TopActionSpec> specs) {
        int slot = resolveTargetChromeSlot();
        if (slot >= 0) {
            tabChrome[slot].useBrandHub = false;
            tabChrome[slot].actionSpecs = specs;
        }
        if (persistentTopBar != null
                && slot == MobileEditorialChrome.indexOfPrimaryTab(activeTab)) {
            persistentTopBar.setRightActions(specs);
        }
    }

    void setTopBarBrandHub(Runnable onTap, Runnable onLongPress) {
        int slot = resolveTargetChromeSlot();
        if (slot >= 0) {
            tabChrome[slot].useBrandHub = true;
            tabChrome[slot].brandTap = onTap;
            tabChrome[slot].brandLongPress = onLongPress;
        }
        if (persistentTopBar != null
                && slot == MobileEditorialChrome.indexOfPrimaryTab(activeTab)) {
            persistentTopBar.setRightBrandHub(onTap, onLongPress);
        }
    }

    void toggleOverlayTab(int overlayTab) {
        if (overlayTab == TAB_SEARCH) {
            if (MobileFloatingSearchOverlay.isShowing(this)) {
                MobileFloatingSearchOverlay.dismissIfShowing(this, true);
                return;
            }
            if (activeTab == TAB_SEARCH) {
                returnFromOverlayTab();
                return;
            }
            if (pendingSearchKeyword == null || pendingSearchKeyword.trim().isEmpty()) {
                MobileFloatingSearchOverlay.show(this);
                return;
            }
        }
        if (activeTab == overlayTab) {
            returnFromOverlayTab();
        } else {
            if (MobileEditorialChrome.indexOfPrimaryTab(activeTab) >= 0) {
                lastPrimaryTab = activeTab;
            }
            if (overlayTab == TAB_SETTINGS) {
                settingsSubPage = 0;
            }
            switchTab(overlayTab);
        }
    }

    /** Promotes the floating search bar into the full Search tab without duplicate slide-in. */
    void promoteFromFloatingSearchToFullTab() {
        if (MobileEditorialChrome.indexOfPrimaryTab(activeTab) >= 0) {
            lastPrimaryTab = activeTab;
        }
        switchTab(TAB_SEARCH);
    }

    /** Mounts the full Search tab underneath the upward-morphing floating search card. */
    View mountFullSearchForFloatingMorph() {
        if (MobileEditorialChrome.indexOfPrimaryTab(activeTab) >= 0) {
            lastPrimaryTab = activeTab;
        }
        suppressNextSearchOverlaySwapAnim = true;
        try {
            switchTab(TAB_SEARCH);
        } finally {
            suppressNextSearchOverlaySwapAnim = false;
        }
        return getActivePageContainer();
    }

    void returnFromOverlayTab() {
        int target =
                MobileEditorialChrome.indexOfPrimaryTab(lastPrimaryTab) >= 0
                        ? lastPrimaryTab
                        : TAB_HOME;
        switchTab(target);
    }

    void refreshDynamicPill(boolean animateIfSwitched) {
        if (dynamicPill != null) {
            dynamicPill.refreshState(animateIfSwitched);
        }
    }

    private View getActivePageContainer() {
        int primaryIdx = MobileEditorialChrome.indexOfPrimaryTab(activeTab);
        if (primaryIdx >= 0 && swipeHost != null) {
            return swipeHost.getPageHost(primaryIdx);
        }
        if (overlayPageHost != null && overlayPageHost.getVisibility() == View.VISIBLE) {
            return overlayPageHost;
        }
        if (classicChromeStyle
                && activeTab >= 0
                && activeTab < classicTabSlots.length
                && classicTabSlots[activeTab] != null) {
            return classicTabSlots[activeTab];
        }
        return contentContainer;
    }

    private boolean scrollAllVisibleScrollViewsToTop(View root) {
        if (root == null || root.getVisibility() != View.VISIBLE) return false;
        boolean scrolled = false;
        if (root instanceof ScrollView) {
            ScrollView sv = (ScrollView) root;
            if (sv.getScrollY() > a.dp(2)) {
                sv.smoothScrollTo(0, 0);
                scrolled = true;
            }
            return scrolled;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (scrollAllVisibleScrollViewsToTop(vg.getChildAt(i))) {
                    scrolled = true;
                }
            }
        }
        return scrolled;
    }

    boolean scrollActivePageToTop() {
        return scrollAllVisibleScrollViewsToTop(getActivePageContainer());
    }

    int getTopDockClearancePx() {
        if (classicChromeStyle) {
            int topInset = Math.max(a.statusBarHeight(), lastInsetTop);
            return activeDockPosition == DOCK_POS_TOP ? (topInset + a.dp(74)) : topInset;
        }
        return getPersistentTopBarHeightPx();
    }

    int getBottomDockClearancePx() {
        int botInset = Math.max(a.navigationBarHeight(), lastInsetBottom);
        if (classicChromeStyle) {
            if (isSideRailLayout || activeDockPosition == DOCK_POS_TOP) {
                return botInset + a.dp(18);
            }
            return botInset + a.dp(82);
        }
        MobilePostureLayout.AdaptiveShellSpec adaptive = currentAdaptiveSpec();
        int dockH =
                floatingDockWrap != null && floatingDockWrap.getHeight() > 0
                        ? floatingDockWrap.getHeight()
                        : a.dp(adaptive.dynamicPillHeightDp);
        return botInset + dockH + a.dp(12);
    }

    private boolean pendingPostureRebuild;
    private String lastAdaptiveLayoutSig = "";

    private static String adaptiveLayoutSignature(MobilePostureLayout.AdaptiveShellSpec spec) {
        if (spec == null) return "";
        return spec.posture.name()
                + "|"
                + spec.settingsColumns
                + "|"
                + spec.gridHistoryCols
                + "|"
                + spec.cardsHistoryCols
                + "|"
                + spec.liveTwoPaneLandscape
                + "|"
                + spec.libraryWideHeader
                + "|"
                + spec.contentMaxWidthDp;
    }

    void onPostureSnapshotChanged(MobileWindowState.WindowSnapshot snapshot) {
        if (a == null
                || a.isFinishing()
                || (Build.VERSION.SDK_INT >= 17 && a.isDestroyed())
                || shellRoot == null
                || a.root != shellRoot) {
            return;
        }
        int nextDockPos = effectiveDockPositionForCurrentStyle(a);
        String nextSig = adaptiveLayoutSignature(currentAdaptiveSpec());
        boolean postureTierChanged =
                !lastAdaptiveLayoutSig.isEmpty() && !lastAdaptiveLayoutSig.equals(nextSig);
        lastAdaptiveLayoutSig = nextSig;
        if (nextDockPos != activeDockPosition || postureTierChanged) {
            if (pendingPostureRebuild) return;
            pendingPostureRebuild = true;
            MobileHomePage.captureHeroStateForRelayout();
            final boolean walletOverlayWasOpen = MobileWalletCardDeck.isOverlayActive();
            a.ui.post(
                    () -> {
                        pendingPostureRebuild = false;
                        if (!a.isFinishing()
                                && (Build.VERSION.SDK_INT < 17 || !a.isDestroyed())
                                && a.root == shellRoot
                                && a.current != null
                                && a.current.home) {
                            show(a);
                            if (walletOverlayWasOpen) {
                                MobileWalletCardDeck.remountOverlayForShellRebuild(a);
                            }
                        }
                    });
            return;
        }
        if (activeTab == TAB_HOME) {
            MobileHomePage.relayoutForCurrentPosture(a);
        }
    }

    private boolean dockCollapseFullHide;
    private MotionSpring dockCollapseSpring;
    private MotionLoop.Step dockCollapseStep;
    private FrameLayout activeQuickMenuOverlay;
    private LinearLayout activeQuickMenuCard;
    private int activeQuickMenuDockPos = DOCK_POS_BOTTOM;

    /** Pure-JVM descriptor of a floating quick action surfaced on Dock long-press / slide. */
    static final class DockQuickAction {
        final String id;
        final String label;
        final int iconId;

        DockQuickAction(String id, String label, int iconId) {
            this.id = id;
            this.label = label;
            this.iconId = iconId;
        }
    }

    /** Pure-JVM quick-action menu catalog per bottom Dock tab. */
    static List<DockQuickAction> quickActionsForTab(int tabIndex) {
        List<DockQuickAction> out = new ArrayList<>();
        switch (tabIndex) {
            case TAB_LIVE:
                out.add(new DockQuickAction("import_live", "导入直播源", MobileIcons.IC_PLUS));
                out.add(new DockQuickAction("live_epg", "节目单设置", MobileIcons.IC_BELL));
                out.add(new DockQuickAction("refresh_live", "刷新频道", MobileIcons.IC_REFRESH));
                break;
            case TAB_LIBRARY:
                out.add(new DockQuickAction("lib_history", "观看历史", MobileIcons.IC_HISTORY));
                out.add(new DockQuickAction("lib_favorites", "我的收藏", MobileIcons.IC_HEART_FILLED));
                out.add(new DockQuickAction("lib_downloads", "下载管理", MobileIcons.IC_DOWNLOAD));
                out.add(new DockQuickAction("lib_sync", "云同步", MobileIcons.IC_CLOUD_SYNC));
                break;
            case TAB_SETTINGS:
                out.add(new DockQuickAction("mode_library", "资源库模式", MobileIcons.IC_FOLDER));
                out.add(new DockQuickAction("mode_subscription", "订阅源模式", MobileIcons.IC_DISCOVER));
                out.add(new DockQuickAction("open_wallet_hub", "源与资源卡包", MobileIcons.IC_FOLDER));
                out.add(new DockQuickAction("toggle_theme", "切换日夜模式", MobileIcons.IC_MOON));
                out.add(
                        new DockQuickAction(
                                "toggle_shell_style", "切换顶栏与底栏样式", MobileIcons.IC_SLIDERS));
                out.add(new DockQuickAction("settings_playback", "播放与画质", MobileIcons.IC_PLAY));
                out.add(new DockQuickAction("replay_onboarding", "新手引导", MobileIcons.IC_SPARKLE));
                break;
            case TAB_SEARCH:
                out.add(new DockQuickAction("clipboard_search", "剪贴板搜索", MobileIcons.IC_CLIPBOARD));
                out.add(new DockQuickAction("clipboard_import", "剪贴板导入源", MobileIcons.IC_LINK));
                out.add(new DockQuickAction("fresh_search", "全站搜索", MobileIcons.IC_SEARCH));
                break;
            case TAB_HOME:
            default:
                out.add(new DockQuickAction("switch_source", "切换片源", MobileIcons.IC_SWITCH_SOURCE));
                out.add(new DockQuickAction("import_source", "导入片源", MobileIcons.IC_PLUS));
                out.add(new DockQuickAction("manage_sources", "片源管理", MobileIcons.IC_FOLDER));
                out.add(new DockQuickAction("scroll_top", "回到顶部", MobileIcons.IC_DISCOVER));
                break;
        }
        return out;
    }

    /**
     * Pure-JVM slide-to-select hit-tester mapping a live finger coordinate onto the floating Dock
     * quick-action menu rows (returns {@code -1} when outside horizontal/vertical menu bounds).
     */
    static int hitTestQuickAction(
            float fingerX,
            float fingerY,
            float menuLeft,
            float menuRight,
            float[] itemTops,
            float[] itemBottoms,
            float slopPx) {
        if (itemTops == null || itemBottoms == null || itemTops.length == 0) return -1;
        float pad = Math.max(0f, slopPx);
        if (fingerX < menuLeft - pad || fingerX > menuRight + pad) return -1;
        int n = Math.min(itemTops.length, itemBottoms.length);
        for (int i = 0; i < n; i++) {
            if (fingerY >= itemTops[i] - 2f && fingerY <= itemBottoms[i] + 2f) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Viewport-clipped hit-tester for scrollable low-height Dock quick menus: releasing outside the
     * visible card/scroll viewport or over an item scrolled out of view ALWAYS returns {@code -1}.
     */
    static int hitTestQuickAction(
            float fingerX,
            float fingerY,
            float menuLeft,
            float menuRight,
            float viewportTop,
            float viewportBottom,
            float[] itemTops,
            float[] itemBottoms,
            float slopPx) {
        if (itemTops == null || itemBottoms == null || itemTops.length == 0) return -1;
        if (viewportBottom <= viewportTop) return -1;
        if (fingerX < menuLeft || fingerX > menuRight) return -1;
        if (fingerY < viewportTop || fingerY > viewportBottom) return -1;
        int n = Math.min(itemTops.length, itemBottoms.length);
        for (int i = 0; i < n; i++) {
            float visTop = Math.max(itemTops[i], viewportTop);
            float visBottom = Math.min(itemBottoms[i], viewportBottom);
            if (visBottom <= visTop) continue;
            if (fingerY >= visTop && fingerY <= visBottom) {
                return i;
            }
        }
        return -1;
    }

    interface TextAction {
        void run(String text);
    }

    Cms.Site activeSite;
    Runnable reloadCategory;
    TextAction onSourceRejected;

    private final View[] tabItemViews = new View[5];
    private final MobileIcons.IconView[] tabIconViews = new MobileIcons.IconView[5];
    private final TextView[] tabLabelViews = new TextView[5];
    private SpringNavTrackView activeNavTrack;
    private MobileIcons.IconView collapsedPillIcon;
    private TextView collapsedPillLabel;
    private MobileIcons.IconView searchBubbleIcon;
    private View searchBubbleMedallion;
    private MobileIcons.IconView collapsedSearchIcon;
    private View collapsedSearchMedallion;
    private int renderedHomeSectionsRev = -1;
    private long renderedHistoryRev = -1L;
    private int lastRenderedSettingsSub = 0;
    private boolean suppressNextSearchOverlaySwapAnim = false;
    private View exitingPageView;
    private Runnable pendingCrossSwapCancel;

    MobileRootShell(MainActivity activity) {
        this.a = activity;
    }

    static void resetStaticState() {
        activeTab = TAB_HOME;
        lastPrimaryTab = TAB_HOME;
        MobileDynamicPill.resetStaticState();
        MobileLivePage.clearRelayoutState();
        MobileHomePage.clearHeroRelayoutState();
        librarySubTab = 0;
        settingsSubPage = 0;
        settingsHighlightKey = "";
        pendingSearchKeyword = "";
        clearPendingRelayoutScrollState();
        MobileSearchPage.invalidateSession();
        MobileSearchPage.resetScopeMemory();
        LiveController.clearPrivateMemoryCaches();
        MobilePosterTransition.clearSavedState(null);
    }

    /**
     * Pure-JVM strictly non-overlapping two-phase cross-morph alpha schedule for collapsed dock
     * transitions.
     *
     * <p>Returns {@code [expandedAlpha, collapsedAlpha]} with a clean dead-band on {@code [0.42,
     * 0.48]} so the expanded dock and collapsed pill are NEVER visible in the same frame —
     * mathematically eliminating ghosting ("虚影").
     */
    static float[] computeDockMorphAlphas(float progress) {
        float p = Math.max(0f, Math.min(1f, Float.isNaN(progress) ? 0f : progress));
        float expanded = p < 0.42f ? (1f - p / 0.42f) : 0f;
        float collapsed = p > 0.48f ? ((p - 0.48f) / 0.52f) : 0f;
        return new float[] {expanded, collapsed};
    }

    /**
     * Pure-JVM directional scroll accumulator with hysteresis, bottom-overscroll protection, and
     * cooldown to prevent 120Hz micro-delta dock jitter in both collapse and auto-hide modes.
     */
    static final class DockScrollTracker {
        static final int ACTION_NONE = 0;
        static final int ACTION_COLLAPSE = 1;
        static final int ACTION_EXPAND = -1;
        static final long COOLDOWN_MS = 120L;

        private int lastY = -1;
        private int accumDy = 0;
        private boolean collapsed = false;
        private long lastToggleMs = -10_000L;

        void reset(boolean isCollapsed) {
            this.lastY = -1;
            this.accumDy = 0;
            this.collapsed = isCollapsed;
        }

        void syncCollapsed(boolean isCollapsed, long nowMs) {
            if (this.collapsed != isCollapsed) {
                this.collapsed = isCollapsed;
                this.accumDy = 0;
            }
        }

        int onScroll(
                int scrollY,
                boolean canScrollDown,
                long nowMs,
                int collapseDistPx,
                int expandDistPx,
                int topAutoExpandPx,
                int minCollapseYPx) {
            int y = Math.max(0, scrollY);
            if (lastY < 0) {
                lastY = y;
                return ACTION_NONE;
            }
            int dy = y - lastY;
            lastY = y;

            if (collapsed && y <= topAutoExpandPx) {
                collapsed = false;
                accumDy = 0;
                lastToggleMs = nowMs;
                return ACTION_EXPAND;
            }
            if (dy == 0) return ACTION_NONE;

            if ((dy > 0 && accumDy < 0) || (dy < 0 && accumDy > 0)) {
                accumDy = 0;
            }
            accumDy += dy;

            if (!collapsed) {
                if (y >= minCollapseYPx
                        && accumDy >= collapseDistPx
                        && (nowMs - lastToggleMs >= COOLDOWN_MS)) {
                    collapsed = true;
                    accumDy = 0;
                    lastToggleMs = nowMs;
                    return ACTION_COLLAPSE;
                }
            } else {
                if (accumDy <= -expandDistPx && (nowMs - lastToggleMs >= COOLDOWN_MS)) {
                    collapsed = false;
                    accumDy = 0;
                    lastToggleMs = nowMs;
                    return ACTION_EXPAND;
                }
            }
            return ACTION_NONE;
        }
    }

    void invalidateCachedSourcePages() {
        resolveActiveSite();
        java.util.Arrays.fill(primaryPageRendered, false);
        java.util.Arrays.fill(classicTabSlots, null);
        cachedHomeSiteKey = null;
        cachedHomeSectionsRev = -1;
        cachedHomeHistoryRev = -1L;
        cachedLibraryDownloadRev = -1L;
        cachedLiveCatalogRev = -1;
        cachedSettingsRootReady = false;
        if (cachedSettingsRootSlot != null) {
            ImageLoader.detachImageViews(cachedSettingsRootSlot);
            cachedSettingsRootSlot.removeAllViews();
        }
        lastRenderedTab = -1;
    }

    /**
     * Reloads the active Mobile shell (or marks an occluded back-stack shell dirty) after a
     * subscription refresh so {@code warmShell.resume()} never short-circuits with stale site
     * references, home listings, or settings status rows.
     */
    static void refreshAfterSubscriptionUpdate(MainActivity a) {
        if (a == null || a.isFinishing()) return;
        for (MainActivity.Screen s : a.back) {
            if (s != null && s.mobileHome != null && !s.mobileHome.destroyed) {
                s.mobileHome.invalidateCachedSourcePages();
            }
        }
        if (a.mobileShell != null && !a.mobileShell.destroyed) {
            a.mobileShell.invalidateCachedSourcePages();
            if (a.current != null && a.current.home) {
                show(a);
                return;
            }
        }
        if (a.current != null && a.current.home) {
            a.refresh();
        }
    }

    static void show(MainActivity a) {
        if (a != null && a.mobileShell != null) {
            a.mobileShell.destroyed = true;
            if (a.mobileShell.pendingCrossSwapCancel != null) {
                Runnable cancelPrev = a.mobileShell.pendingCrossSwapCancel;
                a.mobileShell.pendingCrossSwapCancel = null;
                cancelPrev.run();
            }
            a.mobileShell.stopDockSpring();
            a.mobileShell.dismissQuickMenu(false);
        }
        if (a != null && !a.isTvDevice()) {
            a.back.clear();
            MobilePosterTransition.clearSavedState(a);
            if (a.current != null) {
                a.current.mobileDetail = false;
                a.current.player = false;
            }
        }
        if (a != null && a.mobileShell != null && a.mobileShell.contentContainer != null) {
            if (activeTab == TAB_HOME) {
                MobileHomePage.captureHeroStateForRelayout();
            }
            if (activeTab == TAB_LIVE) {
                MobileLivePage.captureForRelayout();
                MobileLivePage.onPageExit();
            }
            int curScroll = captureScrollForTab(activeTab, a.mobileShell.getActivePageContainer());
            if (curScroll > 0) {
                recordRelayoutScrollState(activeTab, curScroll);
                if (activeTab == TAB_SETTINGS && a.pendingSettingsScrollY < 0) {
                    a.pendingSettingsScrollY = curScroll;
                }
            }
            ImageLoader.detachImageViews(a.mobileShell.contentContainer);
            a.mobileShell.contentContainer.removeAllViews();
            if (a.mobileShell.overlayPageHost != null) {
                ImageLoader.detachImageViews(a.mobileShell.overlayPageHost);
                a.mobileShell.overlayPageHost.removeAllViews();
            }
        }
        MobileRootShell shell = new MobileRootShell(a);
        a.mobileShell = shell;
        shell.render();
    }

    static void openTab(MainActivity a, int tab) {
        // Programmatic navigation may replace detail without ever remounting the search view.
        if (activeTab == TAB_SEARCH && tab != TAB_SEARCH) MobileSearchPage.onPageExit();
        if (activeTab == TAB_LIVE && tab != TAB_LIVE) {
            MobileLivePage.onPageExit();
            MobileLivePage.releasePendingReturnHandoff();
        }
        activeTab = tab;
        MobileShell.syncFromRootTab(tab);
        if (tab == TAB_SETTINGS) settingsSubPage = 0;
        if (a.current != null
                && a.current.home
                && a.mobileShell != null
                && !a.mobileShell.destroyed) {
            a.mobileShell.switchTab(tab);
        } else {
            a.back.clear();
            MobilePosterTransition.clearSavedState(a);
            final MobileRootShell warmShell =
                    (a.mobileShell != null && !a.mobileShell.destroyed) ? a.mobileShell : null;
            MainActivity.Screen rootScreen =
                    new MainActivity.Screen(
                            () -> {
                                if (warmShell != null
                                        && warmShell == a.mobileShell
                                        && !warmShell.destroyed
                                        && warmShell.resume()) {
                                    return;
                                }
                                show(a);
                            });
            rootScreen.home = true;
            rootScreen.mobileHome = warmShell;
            a.open(rootScreen, false);
        }
    }

    static void openSearch(MainActivity a, String initialKeyword) {
        if (initialKeyword != null && !initialKeyword.trim().isEmpty()) {
            pendingSearchKeyword = initialKeyword.trim();
            openTab(a, TAB_SEARCH);
            return;
        }
        if (a != null
                && a.mobileShell != null
                && !a.mobileShell.destroyed
                && a.root == a.mobileShell.shellRoot
                && activeTab != TAB_SEARCH) {
            MobileFloatingSearchOverlay.show(a.mobileShell);
            return;
        }
        openTab(a, TAB_SEARCH);
    }

    boolean resume() {
        if (destroyed
                || this != a.mobileShell
                || shellRoot == null
                || contentContainer == null
                || contentContainer.getChildCount() == 0
                || (!classicChromeStyle && (swipeHost == null || swipeHost.getChildCount() == 0))
                || a.isPortrait() != renderedPortrait
                || MobileTheme.isDark(a) != renderedDark
                || a.mobileAccentColor() != renderedAccent
                || (a.mobilePrefs().getInt(Prefs.NAV_STYLE, 0) == 1) != unifiedDock
                || isClassicChromeStyle(a) != classicChromeStyle
                || a.mobilePrefs().getInt(Prefs.TABLET_DOCK_POSITION, DOCK_POS_AUTO)
                        != renderedDockPref
                || effectiveDockPositionForCurrentStyle(a) != activeDockPosition
                || a.isFinishing()) {
            return false;
        }
        if (a.inlinePlayer != null) {
            a.inlinePlayer.detach();
            a.inlinePlayer = null;
        }
        a.updateScreen = null;
        a.applyMobileSystemBars(false);
        a.root = shellRoot;
        if (a.current != null) {
            a.current.home = true;
            a.current.mobileDetail = false;
            a.current.player = false;
            a.current.mobileHome = this;
        }
        MobileSettingsScreen.refreshUpdateBadges(a);
        ViewGroup content = a.findViewById(android.R.id.content);
        if (shellRoot.getParent() != content || content == null) {
            if (shellRoot.getParent() instanceof ViewGroup) {
                ((ViewGroup) shellRoot.getParent()).removeView(shellRoot);
            }
            a.setContentView(shellRoot);
        }
        a.watchRootLayout(shellRoot);
        if (ambientCanvas != null) {
            ambientCanvas.resetWallpaper();
        }
        expandDock();
        if (persistentTopBar != null) {
            persistentTopBar.setActiveTab(activeTab, false);
        }
        if (dynamicPill != null) {
            dynamicPill.syncActiveTab(activeTab);
            dynamicPill.refreshState(true);
        }
        boolean hasPendingTabIntent =
                (activeTab == TAB_SEARCH && !pendingSearchKeyword.isEmpty())
                        || (activeTab == TAB_SETTINGS && !settingsHighlightKey.isEmpty());
        if (lastRenderedTab != activeTab
                || hasPendingTabIntent
                || !hasVisibleRenderedContentForTab(activeTab)) {
            switchTab(
                    activeTab,
                    lastRenderedTab == activeTab && !hasVisibleRenderedContentForTab(activeTab));
            return true;
        }
        if (activeTab == TAB_HOME && renderedHomeSectionsRev != MobileHomeSections.revision()) {
            renderedHomeSectionsRev = MobileHomeSections.revision();
            renderedHistoryRev = WatchHistory.revision();
            switchTab(TAB_HOME);
            return true;
        }
        if ((activeTab == TAB_HOME || activeTab == TAB_LIBRARY)
                && renderedHistoryRev != WatchHistory.revision()) {
            long curHistRev = WatchHistory.revision();
            if (!refreshTabHistoryInPlace(activeTab)) {
                renderedHistoryRev = curHistRev;
                switchTab(activeTab);
                return true;
            }
            renderedHistoryRev = curHistRev;
        }
        if (activeTab == TAB_LIBRARY && librarySubTab == 3) {
            FrameLayout libSlot = slotForTab(TAB_LIBRARY);
            if (libSlot != null) {
                if (!MobileDownloads.refreshIfAttached(libSlot)) {
                    MobileLibraryPage.refreshContentIfAttached(libSlot);
                }
                cachedLibraryDownloadRev = DownloadManager.revision();
            }
        }
        if (activeTab == TAB_LIVE && cachedLiveCatalogRev != LiveController.catalogRevision()) {
            switchTab(TAB_LIVE);
            return true;
        }
        if (activeTab == TAB_LIVE) {
            MobileLivePage.onPageEnter();
        }
        int resumedPrimaryIdx = MobileEditorialChrome.indexOfPrimaryTab(activeTab);
        if (resumedPrimaryIdx >= 0) {
            if (!classicChromeStyle) {
                hideOverlayPreservingWarmSettingsRoot();
                if (swipeHost != null && swipeHost.getVisibility() != View.VISIBLE) {
                    swipeHost.setVisibility(View.VISIBLE);
                }
                applyPrimaryTabChrome(resumedPrimaryIdx);
            }
            a.updateMobileStatusBarIconPolarity(tabChrome[resumedPrimaryIdx].overDarkHero);
        }
        ImageLoader.resumeMissingPosters(a, shellRoot);
        a.syncAutoPip();
        return true;
    }

    void setSystemPipMode(boolean inPip) {
        if (shellRoot == null || this.inSystemPip == inPip) return;
        this.inSystemPip = inPip;
        if (inPip) {
            dismissQuickMenu(false);
            pipHiddenShellViews.clear();
            pipHiddenShellVis.clear();
            pipSavedShellBg = shellRoot.getBackground();
            shellRoot.setBackgroundColor(Color.BLACK);
            if (contentContainer != null) {
                pipSavedContentPadding =
                        new int[] {
                            contentContainer.getPaddingLeft(),
                            contentContainer.getPaddingTop(),
                            contentContainer.getPaddingRight(),
                            contentContainer.getPaddingBottom()
                        };
                contentContainer.setPadding(0, 0, 0, 0);
            } else {
                pipSavedContentPadding = null;
            }
            View[] chromeViews = {
                persistentTopBar,
                floatingDockWrap,
                sideRailWrap,
                statusBarVeil,
                overlayPageHost,
                ambientCanvas
            };
            for (View v : chromeViews) {
                if (v != null && v.getVisibility() != View.GONE) {
                    pipHiddenShellViews.add(v);
                    pipHiddenShellVis.add(v.getVisibility());
                    v.setVisibility(View.GONE);
                }
            }
        } else {
            shellRoot.setBackground(pipSavedShellBg);
            pipSavedShellBg = null;
            if (contentContainer != null && pipSavedContentPadding != null) {
                contentContainer.setPadding(
                        pipSavedContentPadding[0],
                        pipSavedContentPadding[1],
                        pipSavedContentPadding[2],
                        pipSavedContentPadding[3]);
            }
            pipSavedContentPadding = null;
            for (int i = 0; i < pipHiddenShellViews.size(); i++) {
                View v = pipHiddenShellViews.get(i);
                int vis = pipHiddenShellVis.get(i);
                if (v != null) {
                    v.setVisibility(vis);
                }
            }
            pipHiddenShellViews.clear();
            pipHiddenShellVis.clear();
            if (Build.VERSION.SDK_INT >= 20 && shellRoot != null) {
                shellRoot.requestApplyInsets();
            }
        }
    }

    void showSourceRejectedRecovery(String reason) {
        if (onSourceRejected != null) {
            onSourceRejected.run(reason);
        }
    }

    boolean handleBack() {
        if (MobileFloatingSearchOverlay.dismissIfShowing(this, true)) {
            return true;
        }
        if (MobileWalletCardDeck.handleBackPressed(this)) {
            return true;
        }
        if (dynamicPill != null && dynamicPill.dismissArcFan(true)) {
            return true;
        }
        if (dismissQuickMenu(true)) {
            return true;
        }
        if (activeTab == TAB_SETTINGS && settingsSubPage != 0) {
            a.pendingSettingsScrollY = -1;
            settingsSubPage = 0;
            settingsHighlightKey = "";
            switchTab(TAB_SETTINGS);
            return true;
        }
        if (!classicChromeStyle && (activeTab == TAB_SETTINGS || activeTab == TAB_SEARCH)) {
            returnFromOverlayTab();
            return true;
        }
        int landingTab = TAB_HOME;
        if (activeTab != landingTab) {
            switchTab(landingTab);
            return true;
        }
        return false;
    }

    void resolveActiveSite() {
        String prevActiveKey = activeSite != null && activeSite.key != null ? activeSite.key : "";
        activeSite = null;
        int contentMode =
                Prefs.clampAppContentMode(
                        a.mobilePrefs()
                                .getInt(Prefs.APP_CONTENT_MODE, Prefs.CONTENT_MODE_SUBSCRIPTION));
        String saved = a.prefs != null ? a.prefs.getString(Prefs.SELECTED_SITE, "") : "";
        if (contentMode == Prefs.CONTENT_MODE_LIBRARY) {
            List<Cms.Site> libs = collectMediaLibrarySites(a);
            for (Cms.Site lib : libs) {
                if (lib != null && lib.key.equals(saved)) {
                    activeSite = lib;
                    return;
                }
            }
            if (!prevActiveKey.isEmpty()) {
                for (Cms.Site lib : libs) {
                    if (lib != null && lib.key.equals(prevActiveKey)) {
                        activeSite = lib;
                        return;
                    }
                }
            }
            if (!libs.isEmpty()) {
                activeSite = libs.get(0);
            }
            return;
        }
        if (a.config == null || a.config.sites.isEmpty()) return;
        String rawSkip = a.prefs.getString(Prefs.RECOVERED_SKIP_SITE, "");
        String skipSite = rawSkip == null ? "" : rawSkip.trim();
        for (Cms.Site s : a.config.sites) {
            if (!isMediaLibrarySite(s) && s.key.equals(saved) && a.available(s)) {
                activeSite = s;
                if (!skipSite.isEmpty()) {
                    a.prefs.edit().putString(Prefs.RECOVERED_SKIP_SITE, "").apply();
                }
                return;
            }
        }
        // After startup crash recovery clears a faulty site, skip that site on fallback selection
        // even when it is the first entry in config.sites so Home opens the next healthy site.
        // If no alternative site exists, leave activeSite null so MobileHomePage offers manual
        // switch-source and manual retry controls instead of looping back into the crashed site.
        // Prefer genuine VOD media sites over utility/config pseudo-sites on cold import fallback.
        for (Cms.Site s : a.config.sites) {
            if (!isMediaLibrarySite(s)
                    && a.available(s)
                    && (skipSite.isEmpty() || !s.key.equals(skipSite))
                    && !MobileSearchPage.isNonMediaUtilitySite(s)) {
                activeSite = s;
                android.content.SharedPreferences.Editor ed =
                        a.prefs.edit().putString(Prefs.SELECTED_SITE, s.key);
                if (!skipSite.isEmpty()) {
                    ed.putString(Prefs.RECOVERED_SKIP_SITE, "");
                }
                ed.apply();
                return;
            }
        }
        for (Cms.Site s : a.config.sites) {
            if (!isMediaLibrarySite(s)
                    && a.available(s)
                    && (skipSite.isEmpty() || !s.key.equals(skipSite))) {
                activeSite = s;
                android.content.SharedPreferences.Editor ed =
                        a.prefs.edit().putString(Prefs.SELECTED_SITE, s.key);
                if (!skipSite.isEmpty()) {
                    ed.putString(Prefs.RECOVERED_SKIP_SITE, "");
                }
                ed.apply();
                return;
            }
        }
    }

    void setAmbientColor(int color) {
        if (ambientCanvas != null && a.mobilePrefs().getBoolean(Prefs.COVER_AMBIENT, true)) {
            ambientCanvas.setDynamicTint(color);
        }
    }

    void setStatusBarVeilAlpha(float alpha) {
        if (statusBarVeil != null) {
            float clamped = Math.max(0f, Math.min(1f, alpha));
            statusBarVeil.setAlpha(clamped);
            statusBarVeil.setVisibility(clamped > 0.01f ? View.VISIBLE : View.INVISIBLE);
        }
    }

    void bindReturnToTop(FrameLayout host, ScrollView scroll, Runnable onScrollExtra) {
        // Floating return-to-top button removed: tapping the Brand Logo card inside the bottom
        // Dynamic Pill now smoothly scrolls any active page back to the top.
        bindScrollBehavior(scroll, onScrollExtra);
    }

    void bindScrollBehavior(final ScrollView sv) {
        bindScrollBehavior(sv, null);
    }

    void bindScrollBehavior(final ScrollView sv, final Runnable onScrollExtra) {
        if (sv == null) return;
        final int boundTab =
                (renderingPrimaryIdx >= 0
                                && renderingPrimaryIdx
                                        < MobileEditorialChrome.PRIMARY_SWIPE_TABS.length)
                        ? MobileEditorialChrome.PRIMARY_SWIPE_TABS[renderingPrimaryIdx]
                        : activeTab;
        final DockScrollTracker tracker = new DockScrollTracker();
        final int collapseDistPx = a.dp(24);
        final int expandDistPx = a.dp(22);
        final int topAutoExpandPx = a.dp(24);
        final int minCollapseYPx = a.dp(52);
        final Runnable handleScroll =
                () -> {
                    if (onScrollExtra != null) onScrollExtra.run();
                    if (activeTab != boundTab) return;
                    int sy = sv.getScrollY();
                    if (!classicChromeStyle) {
                        if (dynamicPill != null) {
                            dynamicPill.notifyPageScrolled(sy);
                            if (boundTab == TAB_HOME) {
                                long nowMs = SystemClock.uptimeMillis();
                                tracker.syncCollapsed(dynamicPill.isCollapsed(), nowMs);
                                int action =
                                        tracker.onScroll(
                                                sy,
                                                sv.canScrollVertically(1),
                                                nowMs,
                                                collapseDistPx,
                                                expandDistPx,
                                                topAutoExpandPx,
                                                minCollapseYPx);
                                if (action == DockScrollTracker.ACTION_COLLAPSE) {
                                    dynamicPill.setCollapsed(true, true);
                                } else if (action == DockScrollTracker.ACTION_EXPAND) {
                                    dynamicPill.setCollapsed(false, true);
                                }
                            }
                        }
                        return;
                    }
                    int behavior = a.mobilePrefs().getInt(Prefs.NAV_SCROLL_BEHAVIOR, 1);
                    if (behavior == 0 || floatingDockWrap == null || expandedDockLayer == null)
                        return;
                    long nowMs = SystemClock.uptimeMillis();
                    tracker.syncCollapsed(dockCollapsed, nowMs);
                    int action =
                            tracker.onScroll(
                                    sy,
                                    sv.canScrollVertically(1),
                                    nowMs,
                                    collapseDistPx,
                                    expandDistPx,
                                    topAutoExpandPx,
                                    minCollapseYPx);
                    if (action == DockScrollTracker.ACTION_COLLAPSE) {
                        collapseDock(behavior == 2);
                    } else if (action == DockScrollTracker.ACTION_EXPAND) {
                        expandDock();
                    }
                };
        if (Build.VERSION.SDK_INT >= 23) {
            sv.setOnScrollChangeListener(
                    (v, scrollX, scrollY, oldScrollX, oldScrollY) -> handleScroll.run());
        } else {
            sv.getViewTreeObserver().addOnScrollChangedListener(handleScroll::run);
        }
        final int restoreY = consumeRelayoutScrollForTab(boundTab);
        if (restoreY > 0) {
            sv.post(
                    () -> {
                        if (UiCompat.isAttached(sv)) {
                            sv.scrollTo(0, restoreY);
                            handleScroll.run();
                        }
                    });
        }
    }

    private void ensureDockSpring() {
        if (dockCollapseSpring == null) {
            dockCollapseSpring =
                    new MotionSpring(
                            0f,
                            MotionTokens.SPRING_PLAYER_TRANSITION.motionSpringFrequency,
                            0.002f);
        }
    }

    private void stopDockSpring() {
        if (dynamicPill != null) {
            dynamicPill.stopCollapseSpring();
        }
        if (dockCollapseStep != null) {
            MotionLoop.remove(dockCollapseStep);
            dockCollapseStep = null;
        }
    }

    private void applyDockProgress(float rawProgress) {
        if (floatingDockWrap == null || expandedDockLayer == null) return;
        float p = Math.max(0f, Math.min(1f, rawProgress));
        boolean reduced = MobileMotion.isReduced(a);
        boolean isTop = activeDockPosition == DOCK_POS_TOP;
        float sign = isTop ? -1f : 1f;
        if (dockCollapseFullHide) {
            if (collapsedDockLayer != null) {
                collapsedDockLayer.setAlpha(0f);
                collapsedDockLayer.setVisibility(View.INVISIBLE);
            }
            float alpha = 1f - p;
            expandedDockLayer.setAlpha(alpha);
            expandedDockLayer.setTranslationY(reduced ? 0f : sign * p * a.dp(96));
            expandedDockLayer.setScaleX(reduced ? 1f : (1f - 0.04f * p));
            expandedDockLayer.setScaleY(reduced ? 1f : (1f - 0.04f * p));
            expandedDockLayer.setVisibility(alpha > 0.01f ? View.VISIBLE : View.INVISIBLE);
            return;
        }
        float[] alphas = computeDockMorphAlphas(p);
        float expA = alphas[0];
        float colA = alphas[1];

        expandedDockLayer.setAlpha(expA);
        if (reduced) {
            expandedDockLayer.setTranslationY(0f);
            expandedDockLayer.setScaleX(1f);
            expandedDockLayer.setScaleY(1f);
        } else {
            float expT = 1f - expA;
            expandedDockLayer.setTranslationY(sign * expT * a.dp(6));
            float expS = 1f - 0.05f * expT;
            expandedDockLayer.setScaleX(expS);
            expandedDockLayer.setScaleY(expS);
        }
        expandedDockLayer.setVisibility(expA > 0.01f ? View.VISIBLE : View.INVISIBLE);

        if (collapsedDockLayer != null) {
            collapsedDockLayer.setAlpha(colA);
            if (reduced) {
                collapsedDockLayer.setTranslationY(0f);
                collapsedDockLayer.setScaleX(1f);
                collapsedDockLayer.setScaleY(1f);
            } else {
                float colT = 1f - colA;
                collapsedDockLayer.setTranslationY(sign * colT * a.dp(6));
                float colS = 1f - 0.05f * colT;
                collapsedDockLayer.setScaleX(colS);
                collapsedDockLayer.setScaleY(colS);
            }
            collapsedDockLayer.setVisibility(colA > 0.01f ? View.VISIBLE : View.INVISIBLE);
        }
    }

    private void driveDockSpringTo(float target) {
        if (!classicChromeStyle || floatingDockWrap == null || expandedDockLayer == null) return;
        ensureDockSpring();
        if (MobileMotion.isReduced(a) || !UiCompat.isAttached(floatingDockWrap)) {
            stopDockSpring();
            dockCollapseSpring.snap(target);
            applyDockProgress(target);
            return;
        }
        dockCollapseSpring.target(target);
        if (dockCollapseStep == null) {
            dockCollapseStep =
                    dt -> {
                        if (floatingDockWrap == null || !UiCompat.isAttached(floatingDockWrap)) {
                            dockCollapseStep = null;
                            return false;
                        }
                        boolean moving = dockCollapseSpring.step(dt);
                        applyDockProgress(dockCollapseSpring.value);
                        if (!moving) {
                            dockCollapseStep = null;
                        }
                        return moving;
                    };
        }
        MotionLoop.add(dockCollapseStep);
    }

    private void collapseDock(boolean fullHide) {
        if (!classicChromeStyle || floatingDockWrap == null || expandedDockLayer == null) return;
        if (dockCollapsed && dockCollapseFullHide == fullHide) return;
        dockCollapsed = true;
        dockCollapseFullHide = fullHide;
        driveDockSpringTo(1f);
    }

    void expandDock() {
        if (dynamicPill != null) {
            dynamicPill.setCollapsed(false, true);
        }
        if (!classicChromeStyle || floatingDockWrap == null || expandedDockLayer == null) return;
        if (!dockCollapsed && (dockCollapseSpring == null || dockCollapseSpring.value <= 0.005f)) {
            return;
        }
        dockCollapsed = false;
        driveDockSpringTo(0f);
    }

    private static int captureScrollForTab(int tab, View root) {
        if (root == null || tab == TAB_LIVE) return 0;
        if (tab == TAB_SEARCH) {
            View hit = root.findViewWithTag("search-result-scroll");
            return hit instanceof ScrollView ? hit.getScrollY() : 0;
        }
        return findFirstScrollY(root);
    }

    private static int findFirstScrollY(View root) {
        if (root instanceof ScrollView) {
            return root.getScrollY();
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                int y = findFirstScrollY(vg.getChildAt(i));
                if (y > 0) return y;
            }
        }
        return 0;
    }

    void captureStateForThemeSwitch() {
        if (activeTab == TAB_HOME) {
            MobileHomePage.captureHeroStateForRelayout();
        }
        if (activeTab == TAB_LIVE) {
            MobileLivePage.captureForRelayout();
            MobileLivePage.onPageExit();
        }
        int curScroll = captureScrollForTab(activeTab, getActivePageContainer());
        if (curScroll > 0) {
            recordRelayoutScrollState(activeTab, curScroll);
            if (activeTab == TAB_SETTINGS && a.pendingSettingsScrollY < 0) {
                a.pendingSettingsScrollY = curScroll;
            }
        }
    }

    void render() {
        render(false);
    }

    void render(boolean isThemeSwitch) {
        if (activeTab == TAB_SETTINGS && a.pendingSettingsScrollY < 0 && contentContainer != null) {
            int curScroll = findFirstScrollY(getActivePageContainer());
            if (curScroll > 0) {
                a.pendingSettingsScrollY = curScroll;
            }
        }

        stopDockSpring();
        dismissQuickMenu(false);
        if (pendingCrossSwapCancel != null) {
            Runnable cancelPrev = pendingCrossSwapCancel;
            pendingCrossSwapCancel = null;
            cancelPrev.run();
        }
        if (!isThemeSwitch) {
            if (a.back.isEmpty()) {
                MobilePosterTransition.clearSavedState(a);
            }
            a.clearPlaybackLoading();
            a.cancelArtwork();
            a.cancelPageRequests();
        }
        if (a.current != null) {
            a.current.home = true;
            a.current.mobileDetail = false;
            a.current.player = false;
            a.current.mobileHome = this;
        }
        if (a.inlinePlayer != null) {
            a.inlinePlayer.detach();
            a.inlinePlayer = null;
        }
        if (!isThemeSwitch) {
            a.stopWeb();
            a.stopMagnet();
            a.releasePlayer();
            a.generation++;
            a.applyMobileSystemBars(false);
        }
        resolveActiveSite();

        MobileTheme.Palette p = MobileTheme.of(a);
        renderedDark = p.isDark;
        renderedAccent = p.accent;
        hiddenDockTab = -1;
        unifiedDock = a.mobilePrefs().getInt(Prefs.NAV_STYLE, 0) == 1;
        classicChromeStyle = isClassicChromeStyle(a);
        dockCollapsed = false;
        dockCollapseFullHide = false;
        dockCollapseSpring = null;
        lastRenderedTab = -1;
        java.util.Arrays.fill(primaryPageRendered, false);
        java.util.Arrays.fill(classicTabSlots, null);
        if (contentContainer != null) {
            ImageLoader.detachImageViews(contentContainer);
            contentContainer.removeAllViews();
        }
        if (overlayPageHost != null) {
            ImageLoader.detachImageViews(overlayPageHost);
            overlayPageHost.removeAllViews();
        }
        statusBarVeil = null;
        bottomCollapsedMist = null;
        persistentTopBar = null;
        dynamicPill = null;
        swipeHost = null;
        overlayPageHost = null;
        for (int i = 0; i < primaryPageRendered.length; i++) {
            primaryPageRendered[i] = false;
            tabChrome[i] = new PrimaryTabChrome();
        }
        renderingPrimaryIdx = -1;
        cachedHomeSiteKey = null;
        cachedHomeSectionsRev = -1;
        cachedHomeHistoryRev = -1L;
        cachedLibraryHistoryRev = -1L;
        cachedLibraryDownloadRev = -1L;
        cachedLibrarySubTab = -1;
        cachedLibraryLayoutMode = -1;
        cachedLiveCatalogRev = -1;
        cachedSettingsRootSlot = null;
        cachedSettingsRootReady = false;
        floatingDockWrap = null;
        sideRailWrap = null;
        expandedDockLayer = null;
        collapsedDockLayer = null;
        mainCapsule = null;
        activeNavTrack = null;
        collapsedPill = null;
        searchBubble = null;
        collapsedSearchBubble = null;
        collapsedPillIcon = null;
        collapsedPillLabel = null;
        searchBubbleIcon = null;
        searchBubbleMedallion = null;
        collapsedSearchIcon = null;
        collapsedSearchMedallion = null;
        for (int i = 0; i < 5; i++) {
            tabItemViews[i] = null;
            tabIconViews[i] = null;
            tabLabelViews[i] = null;
        }

        shellRoot = new FrameLayout(a);
        shellRoot.setBackgroundColor(p.bgCanvas);
        shellRoot.setClipChildren(false);
        shellRoot.setClipToPadding(false);
        a.root = shellRoot;
        a.setContentView(shellRoot);
        a.watchRootLayout(shellRoot);
        renderedPortrait = a.isPortrait();
        renderedDockPref = a.mobilePrefs().getInt(Prefs.TABLET_DOCK_POSITION, DOCK_POS_AUTO);
        activeDockPosition = effectiveDockPositionForCurrentStyle(a);
        isSideRailLayout =
                classicChromeStyle
                        && (activeDockPosition == DOCK_POS_LEFT
                                || activeDockPosition == DOCK_POS_RIGHT);
        final MobilePostureLayout.AdaptiveShellSpec adaptive = currentAdaptiveSpec();
        lastAdaptiveLayoutSig = adaptiveLayoutSignature(adaptive);
        final String[] builtAdaptiveSigRef = {lastAdaptiveLayoutSig};
        final boolean builtPortrait = renderedPortrait;
        final int builtDockPosition = activeDockPosition;
        final int[] builtWidthRef = {Math.max(0, a.windowWidth())};
        final int widthRelayoutThreshold = a.dp(48);
        shellRoot.addOnLayoutChangeListener(
                (view, l, t, r, b, ol, ot, or, ob) -> {
                    int w = r - l, h = b - t;
                    if (w <= 0
                            || h <= 0
                            || a.root != shellRoot
                            || a.isInPipModeSafe()
                            || !a.foreground
                            || a.isStalePostPipBounds(w, h)) {
                        return;
                    }
                    a.usableWidth = w;
                    a.usableHeight = h;
                    if (a.windowTracker != null) {
                        a.windowTracker.refreshNow();
                    }
                    if (builtWidthRef[0] <= 0) {
                        builtWidthRef[0] = w;
                    }
                    int nextDockPos = effectiveDockPositionForCurrentStyle(a);
                    String nextAdaptiveSig = adaptiveLayoutSignature(currentAdaptiveSpec());
                    boolean adaptiveChanged = !nextAdaptiveSig.equals(builtAdaptiveSigRef[0]);
                    if (adaptiveChanged
                            || shouldRelayoutForResize(
                                    builtPortrait,
                                    builtWidthRef[0],
                                    builtDockPosition,
                                    w,
                                    h,
                                    nextDockPos,
                                    widthRelayoutThreshold)) {
                        builtWidthRef[0] = w;
                        builtAdaptiveSigRef[0] = nextAdaptiveSig;
                        lastAdaptiveLayoutSig = nextAdaptiveSig;
                        a.ui.post(
                                () -> {
                                    if (!a.isFinishing()
                                            && !a.isDestroyed()
                                            && a.foreground
                                            && !a.isInPipModeSafe()
                                            && a.root == shellRoot
                                            && a.current != null
                                            && a.current.home) {
                                        show(a);
                                    }
                                });
                    }
                });

        ambientCanvas = new AmbientCanvasView(a);
        shellRoot.addView(ambientCanvas, new FrameLayout.LayoutParams(-1, -1));

        if (classicChromeStyle) {
            if (isSideRailLayout) {
                boolean rightRail = activeDockPosition == DOCK_POS_RIGHT;
                LinearLayout mainRow = a.row();
                mainRow.setGravity(Gravity.TOP);
                shellRoot.addView(mainRow, new FrameLayout.LayoutParams(-1, -1));

                FrameLayout railWrap = new FrameLayout(a);
                railWrap.setTag(rightRail ? "mobile-right-rail" : "mobile-left-rail");
                railWrap.setPadding(
                        a.dp(rightRail ? 6 : 12),
                        a.statusBarHeight() + a.dp(12),
                        a.dp(rightRail ? 12 : 6),
                        a.navigationBarHeight() + a.dp(12));

                ScrollView railScroll = new ScrollView(a);
                railScroll.setTag("mobile-side-rail-scroll");
                railScroll.setFillViewport(true);
                railScroll.setVerticalScrollBarEnabled(false);
                railScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
                FrameLayout railCenterHost = new FrameLayout(a);
                LinearLayout rail = buildVerticalSideRail(p);
                railCenterHost.addView(
                        rail, new FrameLayout.LayoutParams(a.dp(76), -2, Gravity.CENTER_VERTICAL));
                railScroll.addView(railCenterHost, new FrameLayout.LayoutParams(-2, -2));
                railWrap.addView(railScroll, new FrameLayout.LayoutParams(-2, -1));
                sideRailWrap = railWrap;

                contentContainer = new FrameLayout(a);
                if (rightRail) {
                    mainRow.addView(contentContainer, new LinearLayout.LayoutParams(0, -1, 1f));
                    mainRow.addView(railWrap, new LinearLayout.LayoutParams(-2, -1));
                } else {
                    mainRow.addView(railWrap, new LinearLayout.LayoutParams(-2, -1));
                    mainRow.addView(contentContainer, new LinearLayout.LayoutParams(0, -1, 1f));
                }

                statusBarVeil = new View(a);
                statusBarVeil.setClickable(false);
                statusBarVeil.setFocusable(false);
                statusBarVeil.setBackground(
                        new GradientDrawable(
                                GradientDrawable.Orientation.TOP_BOTTOM,
                                new int[] {
                                    MobileTheme.withAlpha(p.bgCanvas, 0xEB),
                                    MobileTheme.withAlpha(p.bgCanvas, 0x85),
                                    Color.TRANSPARENT
                                }));
                shellRoot.addView(
                        statusBarVeil,
                        new FrameLayout.LayoutParams(
                                -1, a.statusBarHeight() + a.dp(14), Gravity.TOP));
            } else {
                boolean topDock = activeDockPosition == DOCK_POS_TOP;
                contentContainer = new FrameLayout(a);
                shellRoot.addView(contentContainer, new FrameLayout.LayoutParams(-1, -1));

                statusBarVeil = new View(a);
                statusBarVeil.setClickable(false);
                statusBarVeil.setFocusable(false);
                statusBarVeil.setBackground(
                        new GradientDrawable(
                                GradientDrawable.Orientation.TOP_BOTTOM,
                                new int[] {
                                    MobileTheme.withAlpha(p.bgCanvas, 0xEB),
                                    MobileTheme.withAlpha(p.bgCanvas, 0x85),
                                    Color.TRANSPARENT
                                }));
                shellRoot.addView(
                        statusBarVeil,
                        new FrameLayout.LayoutParams(
                                -1, a.statusBarHeight() + a.dp(topDock ? 74 : 14), Gravity.TOP));

                floatingDockWrap = buildFloatingHorizontalDock(p, topDock);
                FrameLayout.LayoutParams dockLp =
                        new FrameLayout.LayoutParams(
                                -1, a.dp(64), topDock ? Gravity.TOP : Gravity.BOTTOM);
                if (topDock) {
                    dockLp.topMargin = a.statusBarHeight() + a.dp(8);
                } else {
                    dockLp.bottomMargin = a.navigationBarHeight() + a.dp(10);
                }
                shellRoot.addView(floatingDockWrap, dockLp);
            }
        } else {
            // 1. 120fps persistent 3-page ViewPager stage wrapping primary tabs (发现 ↔ 直播 ↔ 我的),
            // keeping all 3 primary tabs cached & warm so horizontal swipes track 1:1 with ZERO
            // rebuild.
            swipeHost =
                    new MobileEditorialChrome.HorizontalTabSwipeContainer(
                            a,
                            MobileHomePage::isPointInsideHeroBillboard,
                            new MobileEditorialChrome.HorizontalTabSwipeContainer.PagerCallbacks() {
                                @Override
                                public void ensurePrimaryPageReady(int primaryIdx) {
                                    ensurePrimarySlotRendered(primaryIdx, false);
                                }

                                @Override
                                public void onSwipeProgress(float fractionalIdx) {
                                    if (persistentTopBar != null) {
                                        persistentTopBar.setSwipeIndicatorProgress(fractionalIdx);
                                    }
                                }

                                @Override
                                public void onPrimaryPageCommitted(
                                        int targetTab, boolean fromSwipe) {
                                    onPrimaryTabSelected(targetTab, fromSwipe);
                                }

                                @Override
                                public void onSlideSettled(int settledTab) {
                                    if (settledTab == TAB_LIVE && activeTab == TAB_LIVE) {
                                        MobileLivePage.onPageEnter();
                                        a.syncAutoPip();
                                    }
                                }
                            });
            contentContainer = swipeHost;
            shellRoot.addView(swipeHost, new FrameLayout.LayoutParams(-1, -1));

            // 1b. Dedicated overlay host for Search & Settings so opening/closing them NEVER
            // destroys
            // or rebuilds the warm primary tab pages underneath!
            overlayPageHost = new FrameLayout(a);
            overlayPageHost.setTag("mobile-overlay-page-host");
            overlayPageHost.setBackgroundColor(p.bgCanvas);
            overlayPageHost.setVisibility(View.GONE);
            overlayPageHost.setClickable(true);
            shellRoot.addView(overlayPageHost, new FrameLayout.LayoutParams(-1, -1));

            // 2. Always-pinned Editorial Top Bar (发现 · 直播 · 我的 + unified frosted right actions).
            persistentTopBar =
                    new MobileEditorialChrome.PersistentTopBarView(
                            a, adaptive, this::onDockTabTapped);
            shellRoot.addView(persistentTopBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

            // 3. Floating Bottom Dynamic Pill (120fps stacked card deck + instant Search &
            // Settings).
            dynamicPill =
                    new MobileDynamicPill.Controller(
                            this,
                            adaptive,
                            v -> {
                                showDockQuickMenu(v, TAB_SEARCH);
                                return true;
                            },
                            v -> {
                                showDockQuickMenu(v, TAB_SETTINGS);
                                return true;
                            });
            bottomCollapsedMist = new View(a);
            bottomCollapsedMist.setTag("mobile-bottom-collapsed-mist");
            bottomCollapsedMist.setClickable(false);
            bottomCollapsedMist.setFocusable(false);
            bottomCollapsedMist.setBackground(MobileTheme.unifiedBottomCollapsedMistBg(a));
            bottomCollapsedMist.setAlpha(0f);
            bottomCollapsedMist.setVisibility(View.INVISIBLE);
            shellRoot.addView(
                    bottomCollapsedMist,
                    new FrameLayout.LayoutParams(
                            -1,
                            a.navigationBarHeight()
                                    + a.dp(MobileDynamicPill.resolveCollapsedBottomMistExtraDp()),
                            Gravity.BOTTOM));
            dynamicPill.bindBottomCollapsedMist(bottomCollapsedMist);

            floatingDockWrap = dynamicPill.hostStage;
            FrameLayout.LayoutParams dockLp =
                    new FrameLayout.LayoutParams(
                            -1, a.dp(adaptive.dynamicPillHeightDp), Gravity.BOTTOM);
            dockLp.bottomMargin = a.navigationBarHeight() + a.dp(6);
            shellRoot.addView(floatingDockWrap, dockLp);
        }

        // Live Android 15/16 WindowInsets listener keeps status-bar veil, horizontal dock
        // left/right cutouts, and side-rail opposite-edge content padding pixel-locked on all 4
        // edges.
        if (Build.VERSION.SDK_INT >= 23) {
            shellRoot.setOnApplyWindowInsetsListener(
                    (v, insets) -> {
                        if (insets != null) {
                            int topInset;
                            int bottomInset;
                            int leftInset;
                            int rightInset;
                            if (Build.VERSION.SDK_INT >= 30) {
                                android.graphics.Insets topBars =
                                        insets.getInsets(
                                                WindowInsets.Type.statusBars()
                                                        | WindowInsets.Type.displayCutout());
                                android.graphics.Insets navBars =
                                        insets.getInsets(WindowInsets.Type.navigationBars());
                                topInset = topBars.top;
                                bottomInset = navBars.bottom;
                                leftInset = Math.max(topBars.left, navBars.left);
                                rightInset = Math.max(topBars.right, navBars.right);
                            } else {
                                topInset = insets.getSystemWindowInsetTop();
                                bottomInset = insets.getSystemWindowInsetBottom();
                                leftInset = insets.getSystemWindowInsetLeft();
                                rightInset = insets.getSystemWindowInsetRight();
                            }
                            lastInsetTop = Math.max(0, topInset);
                            lastInsetBottom = Math.max(0, bottomInset);
                            lastInsetLeft = Math.max(0, leftInset);
                            lastInsetRight = Math.max(0, rightInset);
                            if (persistentTopBar != null && topInset > 0) {
                                persistentTopBar.updateTopInset(topInset);
                            }
                            if (statusBarVeil != null && topInset > 0) {
                                ViewGroup.LayoutParams slp = statusBarVeil.getLayoutParams();
                                int targetH =
                                        topInset
                                                + a.dp(
                                                        activeDockPosition == DOCK_POS_TOP
                                                                ? 74
                                                                : 14);
                                if (slp != null && slp.height != targetH) {
                                    slp.height = targetH;
                                    statusBarVeil.setLayoutParams(slp);
                                }
                            }
                            if (floatingDockWrap != null) {
                                FrameLayout.LayoutParams dlp =
                                        (FrameLayout.LayoutParams)
                                                floatingDockWrap.getLayoutParams();
                                if (dlp != null) {
                                    boolean changed = false;
                                    if (activeDockPosition == DOCK_POS_TOP) {
                                        int clampedTop = Math.max(0, Math.min(a.dp(64), topInset));
                                        int targetTop = clampedTop + a.dp(8);
                                        if (dlp.topMargin != targetTop) {
                                            dlp.topMargin = targetTop;
                                            changed = true;
                                        }
                                    } else {
                                        int clampedBottom =
                                                Math.max(0, Math.min(a.dp(56), bottomInset));
                                        int targetBottom =
                                                clampedBottom + a.dp(classicChromeStyle ? 10 : 6);
                                        if (dlp.bottomMargin != targetBottom) {
                                            dlp.bottomMargin = targetBottom;
                                            changed = true;
                                        }
                                        if (bottomCollapsedMist != null) {
                                            ViewGroup.LayoutParams mlp =
                                                    bottomCollapsedMist.getLayoutParams();
                                            int targetMistH =
                                                    clampedBottom
                                                            + a.dp(
                                                                    MobileDynamicPill
                                                                            .resolveCollapsedBottomMistExtraDp());
                                            if (mlp != null && mlp.height != targetMistH) {
                                                mlp.height = targetMistH;
                                                bottomCollapsedMist.setLayoutParams(mlp);
                                            }
                                        }
                                    }
                                    if (dlp.leftMargin != lastInsetLeft
                                            || dlp.rightMargin != lastInsetRight) {
                                        dlp.leftMargin = lastInsetLeft;
                                        dlp.rightMargin = lastInsetRight;
                                        changed = true;
                                    }
                                    if (changed) {
                                        floatingDockWrap.setLayoutParams(dlp);
                                    }
                                }
                                boolean horizontalInsetsChanged = false;
                                if (contentContainer != null
                                        && !inSystemPip
                                        && (contentContainer.getPaddingLeft() != lastInsetLeft
                                                || contentContainer.getPaddingRight()
                                                        != lastInsetRight)) {
                                    contentContainer.setPadding(
                                            lastInsetLeft, 0, lastInsetRight, 0);
                                    horizontalInsetsChanged = true;
                                }
                                if (horizontalInsetsChanged && activeTab == TAB_HOME) {
                                    a.ui.post(() -> MobileHomePage.relayoutForCurrentPosture(a));
                                }
                            }
                            if (sideRailWrap != null) {
                                boolean railHorizChanged = false;
                                boolean rightRail = activeDockPosition == DOCK_POS_RIGHT;
                                int padL = rightRail ? a.dp(6) : (lastInsetLeft + a.dp(12));
                                int padR = rightRail ? (lastInsetRight + a.dp(12)) : a.dp(6);
                                int padT = Math.max(a.statusBarHeight(), lastInsetTop) + a.dp(12);
                                int padB =
                                        Math.max(a.navigationBarHeight(), lastInsetBottom)
                                                + a.dp(12);
                                if (sideRailWrap.getPaddingLeft() != padL
                                        || sideRailWrap.getPaddingRight() != padR
                                        || sideRailWrap.getPaddingTop() != padT
                                        || sideRailWrap.getPaddingBottom() != padB) {
                                    if (sideRailWrap.getPaddingLeft() != padL
                                            || sideRailWrap.getPaddingRight() != padR) {
                                        railHorizChanged = true;
                                    }
                                    sideRailWrap.setPadding(padL, padT, padR, padB);
                                }
                                // Apply opposite-side inset to contentContainer so right cutout/nav
                                // bar is respected with Left rail and left cutout/nav bar with
                                // Right rail.
                                if (contentContainer != null && !inSystemPip) {
                                    int cPadL = rightRail ? lastInsetLeft : 0;
                                    int cPadR = rightRail ? 0 : lastInsetRight;
                                    if (contentContainer.getPaddingLeft() != cPadL
                                            || contentContainer.getPaddingRight() != cPadR) {
                                        contentContainer.setPadding(cPadL, 0, cPadR, 0);
                                        railHorizChanged = true;
                                    }
                                }
                                if (railHorizChanged && activeTab == TAB_HOME && !inSystemPip) {
                                    a.ui.post(() -> MobileHomePage.relayoutForCurrentPosture(a));
                                }
                            }
                        }
                        return insets;
                    });
        }

        switchTab(activeTab);

        // Gently pre-warm Library (我的) on idle AFTER initial render or theme cross-dissolve
        // finishes so the 280ms GPU dissolve stays 100% locked at 120fps.
        final FrameLayout builtRoot = shellRoot;
        a.ui.postDelayed(
                () -> {
                    if (a.isFinishing()
                            || (Build.VERSION.SDK_INT >= 17 && a.isDestroyed())
                            || a.root != builtRoot
                            || activeTab != TAB_HOME) {
                        return;
                    }
                    if (swipeHost != null) {
                        int libIdx = MobileEditorialChrome.indexOfPrimaryTab(TAB_LIBRARY);
                        if (libIdx >= 0 && !primaryPageRendered[libIdx]) {
                            ensurePrimarySlotRendered(libIdx, false);
                        }
                    }
                    ensureWarmSettingsRootPrebuilt();
                    LiveController.prewarmDefaultCatalogAsync(a);
                },
                isThemeSwitch ? 900L : 460L);
    }

    private FrameLayout buildFloatingHorizontalDock(MobileTheme.Palette p, boolean isTopDock) {
        float dockElev = a.dp(p.isDark ? 16f : 12f);
        float stroke = MobileTheme.hairlinePx(a);
        int availW = a.windowWidth();

        // Fixed-bounds stage (MATCH_PARENT x 58dp) ensures zero requestLayout() jitter while
        // scrolling in both collapsed and auto-hide dock modes.
        FrameLayout stage = new FrameLayout(a);
        stage.setClipChildren(false);
        stage.setClipToPadding(false);
        stage.setTag(isTopDock ? "mobile-top-dock" : "mobile-bottom-dock");

        // Layer A: Expanded Dynamic-Pill-material Floating Dock (58dp CapsuleShellDrawable tray +
        // height-matched 58dp circular Search capsule wrapping an inner SculptedActionDrawable)
        expandedDockLayer = a.row();
        expandedDockLayer.setGravity(Gravity.CENTER);
        expandedDockLayer.setClipChildren(false);
        expandedDockLayer.setClipToPadding(false);

        int pillBaseColor =
                p.isDark
                        ? MobileTheme.withAlpha(p.accent, 0x30)
                        : MobileTheme.withAlpha(p.accent, 0x1D);
        int inactiveInk = p.isDark ? 0xB3DCE2EE : 0x9911141A;
        SpringNavTrackView navTrack = new SpringNavTrackView(a, false, pillBaseColor, p.isDark);
        navTrack.setGravity(Gravity.CENTER_VERTICAL);
        navTrack.setPadding(a.dp(5), a.dp(4), a.dp(5), a.dp(4));
        navTrack.setBackground(new MobileTheme.CapsuleShellDrawable(p.isDark, a.dp(29f), stroke));
        UiCompat.setElevation(navTrack, dockElev);
        mainCapsule = navTrack;
        activeNavTrack = navTrack;

        int[] tabs = dockTabs(hiddenDockTab, unifiedDock);
        int cellWidth =
                Math.max(1, Math.min(a.dp(68), (availW - a.dp(28 + 10 + 58 + 10)) / tabs.length));
        for (int i : tabs) {
            final int idx = i;
            LinearLayout cell = a.vertical();
            cell.setGravity(Gravity.CENTER);
            cell.setTag(idx == TAB_SEARCH ? "mobile-nav-search" : ("mobile-nav:" + idx));

            FrameLayout iconSlot = new FrameLayout(a);
            MobileIcons.IconView icon = MobileIcons.create(a, TAB_ICON_IDS[i], 20.5f, inactiveInk);
            icon.setStrokeWidthUnits(1.85f);
            tabIconViews[i] = icon;
            iconSlot.addView(
                    icon, new FrameLayout.LayoutParams(a.dp(20.5f), a.dp(20.5f), Gravity.CENTER));
            cell.addView(iconSlot, new LinearLayout.LayoutParams(-1, a.dp(24)));

            TextView lbl = a.text(TAB_NAMES[i], 10f, inactiveInk);
            lbl.setIncludeFontPadding(false);
            lbl.setGravity(Gravity.CENTER);
            lbl.setPadding(0, a.dp(2f), 0, 0);
            tabLabelViews[i] = lbl;
            cell.addView(lbl, new LinearLayout.LayoutParams(-1, -2));
            tabItemViews[i] = cell;

            bindDockTabQuickGestures(cell, idx);
            LinearLayout.LayoutParams cellLp =
                    unifiedDock
                            ? new LinearLayout.LayoutParams(0, a.dp(50), 1f)
                            : new LinearLayout.LayoutParams(cellWidth, a.dp(50));
            mainCapsule.addView(cell, cellLp);
        }

        if (unifiedDock) {
            int barW = Math.min(Math.max(1, availW - a.dp(28)), a.dp(10 + 72 * tabs.length));
            expandedDockLayer.addView(mainCapsule, new LinearLayout.LayoutParams(barW, a.dp(58)));
        } else {
            expandedDockLayer.addView(mainCapsule, new LinearLayout.LayoutParams(-2, a.dp(58)));

            // Height-matched 58dp circular Search FAB matching Dynamic Pill's two-layer shell +
            // sculpted medallion material so both halves float in identical depth & finish
            FrameLayout sWrap = new FrameLayout(a);
            sWrap.setTag("mobile-nav-search");
            sWrap.setContentDescription(TAB_NAMES[TAB_SEARCH]);
            sWrap.setClipChildren(false);
            sWrap.setClipToPadding(false);
            sWrap.setPadding(a.dp(4), a.dp(4), a.dp(4), a.dp(4));
            sWrap.setBackground(new MobileTheme.CapsuleShellDrawable(p.isDark, a.dp(29f), stroke));
            UiCompat.setElevation(sWrap, dockElev);

            FrameLayout sMedallion = new FrameLayout(a);
            sMedallion.setBackground(
                    new MobileTheme.SculptedActionDrawable(p.isDark, false, p.accent, stroke));
            UiCompat.setElevation(sMedallion, a.dp(p.isDark ? 1.5f : 2.5f));
            searchBubbleIcon = MobileIcons.create(a, MobileIcons.IC_SEARCH, 20f, p.textPrimary);
            searchBubbleIcon.setStrokeWidthUnits(1.9f);
            sMedallion.addView(
                    searchBubbleIcon,
                    new FrameLayout.LayoutParams(a.dp(20), a.dp(20), Gravity.CENTER));
            sWrap.addView(sMedallion, new FrameLayout.LayoutParams(-1, -1));
            bindDockTabQuickGestures(sWrap, TAB_SEARCH);

            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(a.dp(58), a.dp(58));
            sLp.leftMargin = a.dp(10);
            expandedDockLayer.addView(sWrap, sLp);
            searchBubble = sWrap;
            searchBubbleMedallion = sMedallion;
        }
        stage.addView(
                expandedDockLayer, new FrameLayout.LayoutParams(-1, a.dp(58), Gravity.CENTER));

        // Layer B: Collapsed Compact Pill (stacked inside FrameLayout, strictly non-overlapping!)
        collapsedDockLayer = a.row();
        collapsedDockLayer.setGravity(Gravity.CENTER);
        collapsedDockLayer.setClipChildren(false);
        collapsedDockLayer.setClipToPadding(false);
        collapsedDockLayer.setAlpha(0f);
        collapsedDockLayer.setVisibility(View.INVISIBLE);

        LinearLayout miniExpand = a.row();
        miniExpand.setGravity(Gravity.CENTER_VERTICAL);
        miniExpand.setPadding(a.dp(16), 0, a.dp(14), 0);
        miniExpand.setBackground(new MobileTheme.CapsuleShellDrawable(p.isDark, a.dp(23f), stroke));
        UiCompat.setElevation(miniExpand, dockElev);

        collapsedPillIcon = MobileIcons.create(a, TAB_ICON_IDS[TAB_HOME], 17.5f, p.accent);
        collapsedPillIcon.setFilled(true);
        LinearLayout.LayoutParams miniIconLp =
                new LinearLayout.LayoutParams(a.dp(17.5f), a.dp(17.5f));
        miniIconLp.rightMargin = a.dp(7);
        miniExpand.addView(collapsedPillIcon, miniIconLp);

        collapsedPillLabel = a.text(TAB_NAMES[TAB_HOME], 13f, p.textPrimary);
        collapsedPillLabel.setTypeface(null, Typeface.BOLD);
        miniExpand.addView(collapsedPillLabel);

        MobileIcons.IconView expandChevron =
                MobileIcons.create(a, MobileIcons.IC_CHEVRON_DOWN, 12f, p.textTertiary);
        expandChevron.setRotation(isTopDock ? 0f : 180f);
        LinearLayout.LayoutParams miniChevLp = new LinearLayout.LayoutParams(a.dp(12), a.dp(12));
        miniChevLp.leftMargin = a.dp(6);
        miniExpand.addView(expandChevron, miniChevLp);

        MobileMotion.bindPress(miniExpand, 0.94f);
        miniExpand.setOnClickListener(v -> expandDock());
        collapsedPill = miniExpand;
        collapsedDockLayer.addView(miniExpand, new LinearLayout.LayoutParams(-2, a.dp(46)));

        if (!unifiedDock) {
            FrameLayout miniSearch = new FrameLayout(a);
            miniSearch.setContentDescription(TAB_NAMES[TAB_SEARCH]);
            miniSearch.setClipChildren(false);
            miniSearch.setClipToPadding(false);
            miniSearch.setPadding(a.dp(3), a.dp(3), a.dp(3), a.dp(3));
            miniSearch.setBackground(
                    new MobileTheme.CapsuleShellDrawable(p.isDark, a.dp(23f), stroke));
            UiCompat.setElevation(miniSearch, dockElev);

            FrameLayout miniMedallion = new FrameLayout(a);
            miniMedallion.setBackground(
                    new MobileTheme.SculptedActionDrawable(p.isDark, false, p.accent, stroke));
            UiCompat.setElevation(miniMedallion, a.dp(p.isDark ? 1.5f : 2.5f));
            collapsedSearchIcon = MobileIcons.create(a, MobileIcons.IC_SEARCH, 18f, p.textPrimary);
            collapsedSearchIcon.setStrokeWidthUnits(1.9f);
            miniMedallion.addView(
                    collapsedSearchIcon,
                    new FrameLayout.LayoutParams(a.dp(18), a.dp(18), Gravity.CENTER));
            miniSearch.addView(miniMedallion, new FrameLayout.LayoutParams(-1, -1));
            MobileMotion.bindPress(miniSearch, 0.92f);
            miniSearch.setOnClickListener(v -> onDockTabTapped(TAB_SEARCH));
            LinearLayout.LayoutParams msLp = new LinearLayout.LayoutParams(a.dp(46), a.dp(46));
            msLp.leftMargin = a.dp(10);
            collapsedDockLayer.addView(miniSearch, msLp);
            collapsedSearchBubble = miniSearch;
            collapsedSearchMedallion = miniMedallion;
        }
        stage.addView(
                collapsedDockLayer, new FrameLayout.LayoutParams(-1, a.dp(58), Gravity.CENTER));
        return stage;
    }

    private LinearLayout buildVerticalSideRail(MobileTheme.Palette p) {
        int pillBaseColor =
                p.isDark
                        ? MobileTheme.withAlpha(p.accent, 0x30)
                        : MobileTheme.withAlpha(p.accent, 0x1D);
        int inactiveInk = p.isDark ? 0xB3DCE2EE : 0x9911141A;
        SpringNavTrackView rail = new SpringNavTrackView(a, true, pillBaseColor, p.isDark);
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        rail.setPadding(a.dp(6), a.dp(10), a.dp(6), a.dp(10));
        rail.setBackground(
                new MobileTheme.CapsuleShellDrawable(
                        p.isDark, a.dp(28f), MobileTheme.hairlinePx(a)));
        UiCompat.setElevation(rail, a.dp(p.isDark ? 16f : 12f));
        activeNavTrack = rail;

        for (int i : dockTabs(hiddenDockTab, true)) {
            final int tabIdx = i;
            LinearLayout cell = a.vertical();
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(a.dp(4), a.dp(7), a.dp(4), a.dp(7));
            cell.setTag(i == TAB_SEARCH ? "mobile-nav-search" : ("mobile-nav:" + i));

            FrameLayout iconSlot = new FrameLayout(a);
            MobileIcons.IconView icon = MobileIcons.create(a, TAB_ICON_IDS[i], 20.5f, inactiveInk);
            icon.setStrokeWidthUnits(1.85f);
            tabIconViews[i] = icon;
            iconSlot.addView(
                    icon, new FrameLayout.LayoutParams(a.dp(20.5f), a.dp(20.5f), Gravity.CENTER));
            cell.addView(iconSlot, new LinearLayout.LayoutParams(-1, a.dp(24)));

            TextView lbl = a.text(TAB_NAMES[i], 10f, inactiveInk);
            lbl.setIncludeFontPadding(false);
            lbl.setGravity(Gravity.CENTER);
            lbl.setPadding(0, a.dp(2.5f), 0, 0);
            tabLabelViews[i] = lbl;
            cell.addView(lbl, new LinearLayout.LayoutParams(-1, -2));
            tabItemViews[i] = cell;

            bindDockTabQuickGestures(cell, tabIdx);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            if (i < 4) lp.bottomMargin = a.dp(6);
            rail.addView(cell, lp);
        }
        return rail;
    }

    /**
     * Unified tactile Dock gesture controller bound to EVERY Dock tab &amp; Search FAB:
     *
     * <ul>
     *   <li><b>Tap</b>: switches immediately to {@code tabIdx}.
     *   <li><b>Long-press (~360ms) or inward pull (&gt;= 28dp)</b>: blooms a sleek frosted
     *       quick-action menu anchored cleanly away from the Dock edge.
     *   <li><b>Long-press + slide &amp; release</b>: tracks finger 1:1 across quick actions with
     *       live accent pill highlight &amp; micro-tick haptics, executing on release!
     *   <li><b>Long-press + lift in place</b>: pins the floating menu open for comfortable tap.
     * </ul>
     */
    private void bindDockTabQuickGestures(final View view, final int tabIdx) {
        final float[] downX = {0f};
        final float[] downY = {0f};
        final boolean[] menuActive = {false};
        final boolean[] draggedDuringMenu = {false};
        final float maxPullPx = a.dp(18);
        final float pullTriggerPx = a.dp(28);
        final float touchSlop = ViewConfiguration.get(a).getScaledTouchSlop();
        final QuickMenuSession[] sessionRef = {null};
        final Runnable[] holdTimerRef = {null};

        view.setFocusable(false);
        view.setFocusableInTouchMode(false);
        view.setClickable(true);

        final Runnable cancelHold =
                () -> {
                    if (holdTimerRef[0] != null) {
                        view.removeCallbacks(holdTimerRef[0]);
                        holdTimerRef[0] = null;
                    }
                };

        final Runnable openMenuNow =
                () -> {
                    if (menuActive[0]
                            || !UiCompat.isAttached(view)
                            || a.isFinishing()
                            || a.root != shellRoot) return;
                    menuActive[0] = true;
                    draggedDuringMenu[0] = false;
                    cancelHold.run();
                    if (view.getParent() != null) {
                        view.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    view.animate().cancel();
                    view.setTranslationX(0f);
                    view.setTranslationY(0f);
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                    try {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    } catch (Throwable ignored) {
                    }
                    MobileMotion.popBounce(view);
                    sessionRef[0] = showDockQuickMenu(view, tabIdx);
                };

        view.setOnTouchListener(
                (v, ev) -> {
                    int act = ev.getActionMasked();
                    boolean reduced = MobileMotion.isReduced(a);
                    if (act == MotionEvent.ACTION_DOWN) {
                        downX[0] = ev.getRawX();
                        downY[0] = ev.getRawY();
                        menuActive[0] = false;
                        draggedDuringMenu[0] = false;
                        sessionRef[0] = null;
                        cancelHold.run();
                        v.animate().cancel();
                        if (!reduced) {
                            v.animate()
                                    .scaleX(0.93f)
                                    .scaleY(0.93f)
                                    .setDuration(MotionTokens.DURATION_MICRO_MS)
                                    .setInterpolator(MotionTokens.createDecelerateInterpolator())
                                    .start();
                        }
                        holdTimerRef[0] = openMenuNow;
                        v.postDelayed(openMenuNow, 360L);
                        return true;
                    } else if (act == MotionEvent.ACTION_MOVE) {
                        float dx = ev.getRawX() - downX[0];
                        float dy = downY[0] - ev.getRawY();
                        // Compute inward pull away from whichever screen edge hosts the Dock
                        float inwardPull;
                        float crossAxis;
                        if (activeDockPosition == DOCK_POS_TOP) {
                            inwardPull = ev.getRawY() - downY[0];
                            crossAxis = Math.abs(dx);
                        } else if (activeDockPosition == DOCK_POS_LEFT) {
                            inwardPull = dx;
                            crossAxis = Math.abs(dy);
                        } else if (activeDockPosition == DOCK_POS_RIGHT) {
                            inwardPull = -dx;
                            crossAxis = Math.abs(dy);
                        } else {
                            inwardPull = dy;
                            crossAxis = Math.abs(dx);
                        }
                        if (!menuActive[0]) {
                            if (crossAxis > touchSlop * 1.4f && inwardPull < touchSlop) {
                                cancelHold.run();
                            }
                            if (inwardPull > touchSlop * 0.5f && v.getParent() != null) {
                                v.getParent().requestDisallowInterceptTouchEvent(true);
                            }
                            if (inwardPull > 0f && !reduced) {
                                float rb = MobileMotion.rubberBand(inwardPull, maxPullPx);
                                if (activeDockPosition == DOCK_POS_TOP) {
                                    v.setTranslationY(rb);
                                } else if (activeDockPosition == DOCK_POS_LEFT) {
                                    v.setTranslationX(rb);
                                } else if (activeDockPosition == DOCK_POS_RIGHT) {
                                    v.setTranslationX(-rb);
                                } else {
                                    v.setTranslationY(-rb);
                                }
                            }
                            if (inwardPull >= pullTriggerPx) {
                                openMenuNow.run();
                                if (sessionRef[0] != null) {
                                    draggedDuringMenu[0] = true;
                                    sessionRef[0].updateHover(ev.getRawX(), ev.getRawY());
                                }
                            }
                        } else if (sessionRef[0] != null) {
                            if (Math.hypot(dx, dy) > touchSlop) {
                                draggedDuringMenu[0] = true;
                            }
                            sessionRef[0].updateHover(ev.getRawX(), ev.getRawY());
                        }
                        return true;
                    } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                        if (v.getParent() != null) {
                            v.getParent().requestDisallowInterceptTouchEvent(false);
                        }
                        cancelHold.run();
                        v.animate().cancel();
                        if (reduced) {
                            v.setTranslationX(0f);
                            v.setTranslationY(0f);
                            v.setScaleX(1f);
                            v.setScaleY(1f);
                        } else {
                            v.animate()
                                    .translationX(0f)
                                    .translationY(0f)
                                    .scaleX(1f)
                                    .scaleY(1f)
                                    .setDuration(MotionTokens.DURATION_FAST_MS)
                                    .setInterpolator(MotionTokens.createDecelerateInterpolator())
                                    .start();
                        }
                        if (menuActive[0]) {
                            QuickMenuSession s = sessionRef[0];
                            menuActive[0] = false;
                            sessionRef[0] = null;
                            if (act == MotionEvent.ACTION_UP && s != null) {
                                if (draggedDuringMenu[0]) {
                                    s.updateHover(ev.getRawX(), ev.getRawY());
                                }
                                if (s.hoveredIndex >= 0) {
                                    s.commitHovered();
                                } else if (draggedDuringMenu[0]) {
                                    dismissQuickMenu(true);
                                }
                                // If lifted in place without dragging, keep popover open for tap!
                            } else {
                                dismissQuickMenu(true);
                            }
                            return true;
                        }
                        if (act == MotionEvent.ACTION_UP) {
                            float dist =
                                    (float)
                                            Math.hypot(
                                                    ev.getRawX() - downX[0],
                                                    ev.getRawY() - downY[0]);
                            float tapSlop = Math.max(touchSlop * 2.5f, a.dp(24));
                            if (dist <= tapSlop) {
                                onDockTabTapped(tabIdx);
                            }
                        }
                        return true;
                    }
                    return false;
                });
    }

    private final class QuickMenuSession {
        final FrameLayout overlay;
        final LinearLayout card;
        final ScrollView menuScroll;
        final List<DockQuickAction> actions;
        final List<LinearLayout> rowViews;
        final List<MobileIcons.IconView> rowIcons;
        final List<TextView> rowLabels;
        final int[] cardLoc = new int[2];
        final int[] scrollLoc = new int[2];
        final int[] rowLoc = new int[2];
        final float[] itemTops;
        final float[] itemBottoms;
        int hoveredIndex = -1;

        QuickMenuSession(
                FrameLayout overlay,
                LinearLayout card,
                ScrollView menuScroll,
                List<DockQuickAction> actions,
                List<LinearLayout> rowViews,
                List<MobileIcons.IconView> rowIcons,
                List<TextView> rowLabels) {
            this.overlay = overlay;
            this.card = card;
            this.menuScroll = menuScroll;
            this.actions = actions;
            this.rowViews = rowViews;
            this.rowIcons = rowIcons;
            this.rowLabels = rowLabels;
            this.itemTops = new float[actions.size()];
            this.itemBottoms = new float[actions.size()];
        }

        void updateHover(float rawX, float rawY) {
            if (!UiCompat.isAttached(card) || card.getWidth() <= 0) return;
            card.getLocationOnScreen(cardLoc);
            float menuLeft = cardLoc[0];
            float menuRight = cardLoc[0] + card.getWidth();
            float viewportTop;
            float viewportBottom;
            if (menuScroll != null && menuScroll.getHeight() > 0) {
                menuScroll.getLocationOnScreen(scrollLoc);
                viewportTop = scrollLoc[1];
                viewportBottom = scrollLoc[1] + menuScroll.getHeight();
            } else {
                viewportTop = cardLoc[1];
                viewportBottom = cardLoc[1] + card.getHeight();
            }
            for (int i = 0; i < rowViews.size(); i++) {
                LinearLayout rv = rowViews.get(i);
                rv.getLocationOnScreen(rowLoc);
                itemTops[i] = rowLoc[1];
                itemBottoms[i] = rowLoc[1] + rv.getHeight();
            }
            int next =
                    hitTestQuickAction(
                            rawX,
                            rawY,
                            menuLeft,
                            menuRight,
                            viewportTop,
                            viewportBottom,
                            itemTops,
                            itemBottoms,
                            0f);
            if (next != hoveredIndex) {
                hoveredIndex = next;
                applyHighlight(next);
                if (next >= 0) {
                    performTabHaptic(card);
                }
            }
        }

        void applyHighlight(int activeIdx) {
            MobileTheme.Palette p = MobileTheme.of(a);
            for (int i = 0; i < rowViews.size(); i++) {
                boolean sel = i == activeIdx;
                rowViews.get(i).setBackground(sel ? a.bg(p.pillSelectedFill, 12) : null);
                rowIcons.get(i).setTint(sel ? p.accent : p.textSecondary);
                rowLabels.get(i).setTextColor(sel ? p.accent : p.textPrimary);
                rowLabels.get(i).setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
            }
        }

        void commitHovered() {
            if (hoveredIndex >= 0 && hoveredIndex < actions.size()) {
                DockQuickAction picked = actions.get(hoveredIndex);
                dismissQuickMenu(false);
                executeDockQuickAction(picked.id);
            } else {
                dismissQuickMenu(true);
            }
        }
    }

    private QuickMenuSession showDockQuickMenu(View anchor, int tabIdx) {
        dismissQuickMenu(false);
        if (shellRoot == null) return null;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final List<DockQuickAction> actions = quickActionsForTab(tabIdx);
        if (actions.isEmpty()) return null;

        final FrameLayout overlay = new FrameLayout(a);
        overlay.setTag("dock-quick-menu");
        overlay.setBackgroundColor(p.isDark ? 0x4A000000 : 0x26000000);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> dismissQuickMenu(true));

        final LinearLayout card = a.vertical();
        card.setTag("dock-quick-menu-card");
        card.setPadding(a.dp(6), a.dp(6), a.dp(6), a.dp(6));
        card.setBackground(MobileTheme.dockFrostBg(a, 18f));
        UiCompat.setElevation(card, a.dp(14f));
        card.setClickable(true);

        final ScrollView menuScroll = new ScrollView(a);
        menuScroll.setTag("dock-quick-menu-scroll");
        menuScroll.setVerticalScrollBarEnabled(true);
        menuScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        final LinearLayout itemsBox = a.vertical();
        menuScroll.addView(itemsBox, new ScrollView.LayoutParams(-1, -2));
        card.addView(menuScroll, new LinearLayout.LayoutParams(-1, -2));

        final List<LinearLayout> rowViews = new ArrayList<>();
        final List<MobileIcons.IconView> rowIcons = new ArrayList<>();
        final List<TextView> rowLabels = new ArrayList<>();
        int menuW = a.dp(188);

        for (int i = 0; i < actions.size(); i++) {
            final DockQuickAction act = actions.get(i);
            LinearLayout row = a.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(a.dp(12), a.dp(11), a.dp(14), a.dp(11));

            int iconId = act.iconId;
            String label = act.label;
            int curContentMode =
                    Prefs.clampAppContentMode(
                            a.mobilePrefs()
                                    .getInt(
                                            Prefs.APP_CONTENT_MODE,
                                            Prefs.CONTENT_MODE_SUBSCRIPTION));
            boolean isActiveModeRow =
                    ("mode_library".equals(act.id)
                                    && curContentMode == Prefs.CONTENT_MODE_LIBRARY)
                            || ("mode_subscription".equals(act.id)
                                    && curContentMode == Prefs.CONTENT_MODE_SUBSCRIPTION);
            if ("toggle_theme".equals(act.id)) {
                iconId = p.isDark ? MobileIcons.IC_SUN : MobileIcons.IC_MOON;
                label = p.isDark ? "切换浅色日间" : "切换深色夜间";
            } else if ("toggle_shell_style".equals(act.id)) {
                label = shellChromeToggleMenuLabel(resolveShellChromeStyle(a));
            }
            MobileIcons.IconView ic =
                    MobileIcons.create(
                            a, iconId, 16.5f, isActiveModeRow ? p.accent : p.textSecondary);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(a.dp(16.5f), a.dp(16.5f));
            ilp.rightMargin = a.dp(10);
            row.addView(ic, ilp);

            TextView tv = a.text(label, 14f, isActiveModeRow ? p.accent : p.textPrimary);
            if (isActiveModeRow) tv.setTypeface(null, Typeface.BOLD);
            tv.setSingleLine(true);
            tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(tv, new LinearLayout.LayoutParams(0, -2, 1f));
            if (isActiveModeRow) {
                MobileIcons.IconView ck =
                        MobileIcons.create(a, MobileIcons.IC_CHECK, 14f, p.accent);
                ck.setStrokeWidthUnits(2.3f);
                LinearLayout.LayoutParams cklp =
                        new LinearLayout.LayoutParams(a.dp(14f), a.dp(14f));
                cklp.leftMargin = a.dp(6);
                row.addView(ck, cklp);
            }

            MobileMotion.bindPress(row, 0.96f);
            row.setOnClickListener(
                    v -> {
                        dismissQuickMenu(false);
                        executeDockQuickAction(act.id);
                    });
            itemsBox.addView(row, new LinearLayout.LayoutParams(menuW, -2));
            rowViews.add(row);
            rowIcons.add(ic);
            rowLabels.add(tv);
        }

        // Measure unconstrained natural item height so low-height split-screen clamps the outer
        // card height cleanly while menuScroll scrolls smoothly to the very last action row.
        int[] rootLoc = new int[2];
        int[] ancLoc = new int[2];
        shellRoot.getLocationOnScreen(rootLoc);
        anchor.getLocationOnScreen(ancLoc);
        int rootW = Math.max(1, shellRoot.getWidth());
        int rootH = Math.max(1, shellRoot.getHeight());
        int insetL = Math.max(0, lastInsetLeft);
        int insetR = Math.max(0, lastInsetRight);
        int insetT = Math.max(a.statusBarHeight(), lastInsetTop);
        int insetB = Math.max(a.navigationBarHeight(), lastInsetBottom);
        int pad = a.dp(12);
        int maxMenuW = Math.max(a.dp(120), rootW - insetL - insetR - pad * 2);
        itemsBox.measure(
                View.MeasureSpec.makeMeasureSpec(maxMenuW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int naturalContentW = Math.max(menuW, itemsBox.getMeasuredWidth()) + a.dp(12);
        int naturalContentH = Math.max(a.dp(48), itemsBox.getMeasuredHeight()) + a.dp(12);

        int ancLeftX = ancLoc[0] - rootLoc[0];
        int ancTopY = ancLoc[1] - rootLoc[1];
        QuickMenuLayout layout =
                computeQuickMenuLayout(
                        activeDockPosition,
                        rootW,
                        rootH,
                        insetL,
                        insetT,
                        insetR,
                        insetB,
                        ancLeftX,
                        ancTopY,
                        anchor.getWidth(),
                        anchor.getHeight(),
                        naturalContentW,
                        naturalContentH,
                        pad,
                        a.dp(12));

        FrameLayout.LayoutParams clp =
                new FrameLayout.LayoutParams(
                        layout.width,
                        layout.scrollable ? layout.height : -2,
                        Gravity.LEFT | Gravity.TOP);
        clp.leftMargin = layout.left;
        clp.topMargin = layout.top;
        overlay.addView(card, clp);
        shellRoot.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        activeQuickMenuOverlay = overlay;
        activeQuickMenuCard = card;
        activeQuickMenuDockPos = activeDockPosition;

        if (!MobileMotion.isReduced(a)) {
            final int dockPos = activeDockPosition;
            final float anchorCenterXInCard =
                    Math.max(
                            a.dp(20),
                            Math.min(
                                    layout.width - a.dp(20),
                                    (ancLeftX + anchor.getWidth() * 0.5f) - layout.left));
            final float anchorCenterYInCard =
                    Math.max(
                            a.dp(20),
                            Math.min(
                                    Math.max(a.dp(40), layout.height) - a.dp(20),
                                    (ancTopY + anchor.getHeight() * 0.5f) - layout.top));
            final float shiftX =
                    dockPos == DOCK_POS_LEFT
                            ? -a.dp(18)
                            : (dockPos == DOCK_POS_RIGHT ? a.dp(18) : 0f);
            final float shiftY =
                    dockPos == DOCK_POS_TOP
                            ? -a.dp(20)
                            : (dockPos == DOCK_POS_BOTTOM ? a.dp(22) : 0f);
            final float initScaleX =
                    (dockPos == DOCK_POS_LEFT || dockPos == DOCK_POS_RIGHT) ? 0.34f : 0.72f;
            final float initScaleY =
                    (dockPos == DOCK_POS_LEFT || dockPos == DOCK_POS_RIGHT) ? 0.78f : 0.28f;

            overlay.setAlpha(0f);
            card.setAlpha(0f);
            card.setScaleX(initScaleX);
            card.setScaleY(initScaleY);
            card.setTranslationX(shiftX);
            card.setTranslationY(shiftY);

            final int rowCount = rowViews.size();
            final float rowShiftY = dockPos == DOCK_POS_TOP ? -a.dp(8) : a.dp(10);
            for (int i = 0; i < rowCount; i++) {
                LinearLayout rv = rowViews.get(i);
                rv.setAlpha(0f);
                rv.setTranslationY(rowShiftY);
            }

            final ViewTreeObserver vto = card.getViewTreeObserver();
            vto.addOnPreDrawListener(
                    new ViewTreeObserver.OnPreDrawListener() {
                        @Override
                        public boolean onPreDraw() {
                            ViewTreeObserver curVto = card.getViewTreeObserver();
                            if (curVto.isAlive()) curVto.removeOnPreDrawListener(this);
                            if (activeQuickMenuCard != card || !UiCompat.isAttached(card)) {
                                return true;
                            }
                            float cw = Math.max(1f, card.getWidth());
                            float ch = Math.max(1f, card.getHeight());
                            if (dockPos == DOCK_POS_TOP) {
                                card.setPivotX(Math.min(cw - a.dp(16), anchorCenterXInCard));
                                card.setPivotY(0f);
                            } else if (dockPos == DOCK_POS_LEFT) {
                                card.setPivotX(0f);
                                card.setPivotY(Math.min(ch - a.dp(16), anchorCenterYInCard));
                            } else if (dockPos == DOCK_POS_RIGHT) {
                                card.setPivotX(cw);
                                card.setPivotY(Math.min(ch - a.dp(16), anchorCenterYInCard));
                            } else {
                                card.setPivotX(Math.min(cw - a.dp(16), anchorCenterXInCard));
                                card.setPivotY(ch);
                            }
                            UiCompat.postOnAnimation(
                                    card,
                                    () -> {
                                        if (activeQuickMenuCard != card
                                                || !UiCompat.isAttached(card)) {
                                            return;
                                        }
                                        android.view.animation.Interpolator bloomEase =
                                                Build.VERSION.SDK_INT >= 21
                                                        ? new android.view.animation
                                                                .PathInterpolator(
                                                                0.18f, 1.0f, 0.28f, 1.0f)
                                                        : MotionTokens.createStandardInterpolator();
                                        android.view.animation.Interpolator rowEase =
                                                Build.VERSION.SDK_INT >= 21
                                                        ? new android.view.animation
                                                                .PathInterpolator(
                                                                0.20f, 1.0f, 0.30f, 1.0f)
                                                        : MotionTokens
                                                                .createDecelerateInterpolator();
                                        overlay.animate()
                                                .alpha(1f)
                                                .setDuration(180L)
                                                .setInterpolator(
                                                        MotionTokens.createDecelerateInterpolator())
                                                .start();
                                        card.animate()
                                                .alpha(1f)
                                                .scaleX(1f)
                                                .scaleY(1f)
                                                .translationX(0f)
                                                .translationY(0f)
                                                .setDuration(300L)
                                                .setInterpolator(bloomEase)
                                                .start();
                                        boolean bottomUp = dockPos != DOCK_POS_TOP;
                                        for (int i = 0; i < rowCount; i++) {
                                            LinearLayout rv = rowViews.get(i);
                                            int order = bottomUp ? (rowCount - 1 - i) : i;
                                            long delay = Math.min(120L, 24L * order);
                                            rv.animate()
                                                    .alpha(1f)
                                                    .translationY(0f)
                                                    .setStartDelay(delay)
                                                    .setDuration(220L)
                                                    .setInterpolator(rowEase)
                                                    .start();
                                        }
                                    });
                            return true;
                        }
                    });
        }
        return new QuickMenuSession(
                overlay, card, menuScroll, actions, rowViews, rowIcons, rowLabels);
    }

    private boolean dismissQuickMenu(boolean animate) {
        final FrameLayout overlay = activeQuickMenuOverlay;
        final LinearLayout card = activeQuickMenuCard;
        final int dockPos = activeQuickMenuDockPos;
        if (overlay == null) return false;
        activeQuickMenuOverlay = null;
        activeQuickMenuCard = null;
        overlay.animate().withEndAction(null).cancel();
        if (card != null) card.animate().withEndAction(null).cancel();
        if (!animate || MobileMotion.isReduced(a) || !UiCompat.isAttached(overlay)) {
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
            return true;
        }
        overlay.setClickable(false);
        if (card != null && UiCompat.isAttached(card)) {
            float exitTx =
                    dockPos == DOCK_POS_LEFT
                            ? -a.dp(12)
                            : (dockPos == DOCK_POS_RIGHT ? a.dp(12) : 0f);
            float exitTy =
                    dockPos == DOCK_POS_TOP
                            ? -a.dp(12)
                            : (dockPos == DOCK_POS_BOTTOM ? a.dp(14) : 0f);
            card.animate()
                    .alpha(0f)
                    .scaleX(0.84f)
                    .scaleY(0.64f)
                    .translationX(exitTx)
                    .translationY(exitTy)
                    .setDuration(150L)
                    .setInterpolator(MotionTokens.createAccelerateInterpolator())
                    .start();
        }
        overlay.animate()
                .alpha(0f)
                .setDuration(150L)
                .setInterpolator(MotionTokens.createAccelerateInterpolator())
                .withEndAction(
                        () -> {
                            if (overlay.getParent() instanceof ViewGroup) {
                                ((ViewGroup) overlay.getParent()).removeView(overlay);
                            }
                        })
                .start();
        return true;
    }

    private void executeDockQuickAction(String actionId) {
        if (actionId == null) return;
        switch (actionId) {
            case "switch_source":
                showQuickSourceAndModeSheet();
                break;
            case "import_source":
                UiWidgets.showMobileImportDialog(a);
                break;
            case "manage_sources":
                settingsSubPage = MobileSettingsIndex.SUB_SOURCES;
                switchTab(TAB_SETTINGS);
                break;
            case "scroll_top":
                if (activeTab != TAB_HOME) {
                    switchTab(TAB_HOME);
                } else {
                    ScrollView sv = findFirstScrollView(contentContainer);
                    if (sv != null && sv.getScrollY() > a.dp(12)) {
                        sv.smoothScrollTo(0, 0);
                    } else {
                        switchTab(TAB_HOME);
                    }
                }
                break;
            case "import_live":
                SourceController.showLiveImportDialog(a);
                break;
            case "live_epg":
                SourceController.showEpgDialog(a);
                break;
            case "refresh_live":
                switchTab(TAB_LIVE, true);
                break;
            case "lib_history":
                MobileLibraryPage.openHistoryAndFavoritesPage(a, false);
                break;
            case "lib_favorites":
                MobileLibraryPage.openHistoryAndFavoritesPage(a, true);
                break;
            case "lib_downloads":
                MobileDownloads.showSheet(a);
                break;
            case "lib_sync":
                CloudSyncDialog.show(a, () -> switchTab(activeTab, true));
                break;
            case "mode_library":
                switchAppContentMode(Prefs.CONTENT_MODE_LIBRARY);
                break;
            case "mode_subscription":
                switchAppContentMode(Prefs.CONTENT_MODE_SUBSCRIPTION);
                break;
            case "open_wallet_hub":
                MobileWalletCardDeck.show(
                        a,
                        Prefs.clampAppContentMode(
                                                a.mobilePrefs()
                                                        .getInt(
                                                                Prefs.APP_CONTENT_MODE,
                                                                Prefs.CONTENT_MODE_SUBSCRIPTION))
                                        == Prefs.CONTENT_MODE_LIBRARY
                                ? MobileWalletCardDeck.TAB_MEDIA_LIBRARY
                                : MobileWalletCardDeck.TAB_SUBSCRIPTIONS);
                break;
            case "toggle_theme":
                boolean currentlyDark = MobileTheme.isDark(a);
                int nextMode = currentlyDark ? MobileTheme.MODE_LIGHT : MobileTheme.MODE_DARK;
                a.mobilePrefs().edit().putInt(Prefs.THEME_MODE, nextMode).apply();
                a.applyMobileThemeNow();
                break;
            case "toggle_shell_style":
                applyShellChromeStyle(toggledShellChromeStyle(resolveShellChromeStyle(a)), null);
                break;
            case "settings_playback":
                settingsSubPage = MobileSettingsIndex.SUB_PLAYBACK;
                switchTab(TAB_SETTINGS);
                break;
            case "replay_onboarding":
                OnboardingScreen.resetForReplay(a);
                a.showOnboarding(true);
                break;
            case "clipboard_search":
                try {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager)
                                    a.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    if (cm != null
                            && cm.hasPrimaryClip()
                            && cm.getPrimaryClip() != null
                            && cm.getPrimaryClip().getItemCount() > 0
                            && cm.getPrimaryClip().getItemAt(0).getText() != null) {
                        String q = cm.getPrimaryClip().getItemAt(0).getText().toString().trim();
                        if (!q.isEmpty()) {
                            openSearch(a, q);
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
                a.toast("剪贴板为空");
                break;
            case "clipboard_import":
                UiWidgets.pasteConfigFromClipboard(a);
                break;
            case "fresh_search":
                pendingSearchKeyword = "";
                switchTab(TAB_SEARCH);
                break;
            default:
                break;
        }
    }

    private static ScrollView findFirstScrollView(View root) {
        if (root instanceof ScrollView) return (ScrollView) root;
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                ScrollView hit = findFirstScrollView(vg.getChildAt(i));
                if (hit != null) return hit;
            }
        }
        return null;
    }

    static boolean isMediaLibrarySite(Cms.Site site) {
        if (site == null || site.api == null) return false;
        return site.api.startsWith(AlistEngine.PREFIX)
                || site.api.startsWith(MobileEmbyLibrary.PREFIX);
    }

    private static Cms.Site mediaSiteFromJson(org.json.JSONObject j) {
        if (j == null) return null;
        String key = j.optString("key", "").trim();
        String api = j.optString("api", "").trim();
        if (key.isEmpty() || api.isEmpty()) return null;
        Cms.Site s = new Cms.Site();
        s.key = key;
        s.name = j.optString("name", key);
        s.type = j.optInt("type", 4);
        s.api = api;
        s.searchable = j.optInt("searchable", 1) != 0;
        s.quickSearch = j.optInt("quickSearch", 1) != 0;
        return s;
    }

    static List<Cms.Site> collectMediaLibrarySites(MainActivity a) {
        List<Cms.Site> out = new ArrayList<>();
        if (a == null) return out;
        java.util.Set<String> seenKeys = new java.util.HashSet<>();
        if (a.config != null && a.config.sites != null) {
            for (Cms.Site s : a.config.sites) {
                if (isMediaLibrarySite(s) && seenKeys.add(s.key)) {
                    out.add(s);
                }
            }
        }
        for (AlistEngine.MountConfig m : AlistAccounts.list(a)) {
            if (m == null || !seenKeys.add(m.siteKey())) continue;
            try {
                Cms.Site s = mediaSiteFromJson(AlistAccounts.toSiteJson(m));
                if (s != null) out.add(s);
            } catch (Exception ignored) {
            }
        }
        for (org.json.JSONObject ej : MobileEmbyAccounts.listSaved(a)) {
            Cms.Site es = mediaSiteFromJson(ej);
            if (es != null && seenKeys.add(es.key)) {
                out.add(es);
            }
        }
        return out;
    }

    void switchAppContentMode(int targetMode) {
        int clamped = Prefs.clampAppContentMode(targetMode);
        a.mobilePrefs().edit().putInt(Prefs.APP_CONTENT_MODE, clamped).apply();
        if (clamped == Prefs.CONTENT_MODE_LIBRARY) {
            List<Cms.Site> libs = collectMediaLibrarySites(a);
            if (!libs.isEmpty() && !isMediaLibrarySite(activeSite)) {
                activeSite = libs.get(0);
            }
            if (activeSite != null && activeSite.key != null && a.prefs != null) {
                a.prefs.edit().putString(Prefs.SELECTED_SITE, activeSite.key).apply();
            }
            a.toast("已切换至资源库模式");
        } else {
            if (isMediaLibrarySite(activeSite) && a.config != null && a.config.sites != null) {
                activeSite = null;
                for (Cms.Site s : a.config.sites) {
                    if (s != null
                            && !isMediaLibrarySite(s)
                            && a.available(s)
                            && !MobileSearchPage.isNonMediaUtilitySite(s)) {
                        activeSite = s;
                        break;
                    }
                }
                if (activeSite == null) {
                    for (Cms.Site s : a.config.sites) {
                        if (s != null && !isMediaLibrarySite(s) && a.available(s)) {
                            activeSite = s;
                            break;
                        }
                    }
                }
            }
            if (activeSite != null && activeSite.key != null && a.prefs != null) {
                a.prefs.edit().putString(Prefs.SELECTED_SITE, activeSite.key).apply();
            }
            a.toast("已切换至订阅源模式");
        }
        cachedHomeSiteKey = null;
        primaryPageRendered[0] = false;
        switchTab(TAB_HOME, true);
    }

    /**
     * Consolidated Source / Multi-Depot / Netdisk & Config Drawer opened from the top-right Marco
     * Movie Brand Hub pill — replaces cramped multi-pill headers with one calm control sheet.
     */
    void showUnifiedSourceHubSheet() {
        final MobileTheme.Palette p = MobileTheme.of(a);
        final MobileBottomSheet.SheetHandle[] handleRef = new MobileBottomSheet.SheetHandle[1];
        LinearLayout content = a.vertical();
        content.setPadding(a.dp(2), a.dp(2), a.dp(2), a.dp(6));

        final boolean hasConfig =
                a.config != null && a.config.sites != null && !a.config.sites.isEmpty();
        final boolean hasMultiDepots =
                a.config != null && a.config.depots != null && a.config.depots.length() > 1;
        final int totalSites = hasConfig ? a.config.sites.size() : 0;
        final int driveCount = NetdiskStore.loggedInCount(a);

        // 1. Active source summary card
        LinearLayout statusCard = a.row();
        statusCard.setGravity(Gravity.CENTER_VERTICAL);
        statusCard.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12));
        statusCard.setBackground(MobileTheme.subtleBg(a, 16));

        FrameLayout logoBox = new FrameLayout(a);
        logoBox.setBackground(MobileTheme.cardBg(a, 10));
        android.widget.ImageView mark = new android.widget.ImageView(a);
        mark.setImageResource(R.drawable.logo_mark);
        mark.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        logoBox.addView(mark, new FrameLayout.LayoutParams(-1, -1));
        if (Build.VERSION.SDK_INT >= 21) {
            logoBox.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
            UiCompat.setClipToOutline(logoBox, true);
        }
        LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(a.dp(38), a.dp(38));
        lbLp.rightMargin = a.dp(12);
        statusCard.addView(logoBox, lbLp);

        LinearLayout stCol = a.vertical();
        String curSiteName =
                activeSite != null && activeSite.name != null && !activeSite.name.isEmpty()
                        ? activeSite.name
                        : "当前未选择片源";
        TextView stTitle = a.text(curSiteName, 15f, p.textPrimary);
        stTitle.setTypeface(null, Typeface.BOLD);
        stTitle.setSingleLine(true);
        stTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        stCol.addView(stTitle);

        String stMeta =
                (totalSites > 0 ? ("共 " + totalSites + " 个片源") : "尚未导入订阅源")
                        + " · "
                        + (driveCount > 0 ? ("已登 " + driveCount + " 个网盘") : "未登录网盘");
        TextView stSub = a.text(stMeta, 11.5f, p.textSecondary);
        stSub.setSingleLine(true);
        stSub.setPadding(0, a.dp(2.5f), 0, 0);
        stCol.addView(stSub);
        statusCard.addView(stCol, new LinearLayout.LayoutParams(0, -2, 1f));
        content.addView(statusCard, new LinearLayout.LayoutParams(-1, -2));
        a.gap(content, 10);

        // Dual-board mode switcher: 订阅源板块 vs 资源库板块
        int curMode =
                Prefs.clampAppContentMode(
                        a.mobilePrefs()
                                .getInt(Prefs.APP_CONTENT_MODE, Prefs.CONTENT_MODE_SUBSCRIPTION));
        LinearLayout modeBar = a.row();
        modeBar.setPadding(a.dp(4), a.dp(4), a.dp(4), a.dp(4));
        modeBar.setBackground(MobileTheme.subtleBg(a, 14));
        TextView subModeBtn =
                a.text(
                        "订阅源模式",
                        13f,
                        curMode == Prefs.CONTENT_MODE_SUBSCRIPTION ? p.accentOnFill : p.textPrimary);
        subModeBtn.setTypeface(null, Typeface.BOLD);
        subModeBtn.setGravity(Gravity.CENTER);
        subModeBtn.setBackground(
                curMode == Prefs.CONTENT_MODE_SUBSCRIPTION
                        ? MobileTheme.accentPillBg(a, 10)
                        : null);
        MobileMotion.bindPress(subModeBtn, 0.96f);
        subModeBtn.setOnClickListener(
                v -> {
                    if (handleRef[0] != null) handleRef[0].dismiss();
                    switchAppContentMode(Prefs.CONTENT_MODE_SUBSCRIPTION);
                });
        modeBar.addView(
                subModeBtn,
                withRightMargin(new LinearLayout.LayoutParams(0, a.dp(36), 1f), a.dp(4)));

        TextView libModeBtn =
                a.text(
                        "资源库模式（海报墙）",
                        13f,
                        curMode == Prefs.CONTENT_MODE_LIBRARY ? p.accentOnFill : p.textPrimary);
        libModeBtn.setTypeface(null, Typeface.BOLD);
        libModeBtn.setGravity(Gravity.CENTER);
        libModeBtn.setBackground(
                curMode == Prefs.CONTENT_MODE_LIBRARY ? MobileTheme.accentPillBg(a, 10) : null);
        MobileMotion.bindPress(libModeBtn, 0.96f);
        libModeBtn.setOnClickListener(
                v -> {
                    if (handleRef[0] != null) handleRef[0].dismiss();
                    switchAppContentMode(Prefs.CONTENT_MODE_LIBRARY);
                });
        modeBar.addView(libModeBtn, new LinearLayout.LayoutParams(0, a.dp(36), 1f));
        content.addView(modeBar, new LinearLayout.LayoutParams(-1, -2));
        a.gap(content, 12);

        TextView subSecTitle = a.text("板块一 · 订阅源", 12f, p.textSecondary);
        subSecTitle.setTypeface(null, Typeface.BOLD);
        subSecTitle.setPadding(a.dp(4), 0, a.dp(4), a.dp(6));
        content.addView(subSecTitle);

        // 2. Three main hub cards: 换源 / 多仓 / 配置
        LinearLayout hubRow = a.row();
        hubRow.setBaselineAligned(false);
        int gapPx = a.dp(9);

        hubRow.addView(
                buildHubActionTile(
                        p,
                        "source-switcher",
                        MobileIcons.IC_SWITCH_SOURCE,
                        p.accent,
                        "切换片源",
                        totalSites > 0 ? (totalSites + " 个站点") : "去导入",
                        () -> {
                            if (handleRef[0] != null) handleRef[0].dismiss();
                            if (hasConfig) showQuickSourceAndModeSheet();
                            else UiWidgets.showMobileImportDialog(a);
                        }),
                withRightMargin(new LinearLayout.LayoutParams(0, -2, 1f), gapPx));

        hubRow.addView(
                buildHubActionTile(
                        p,
                        "home-depot-btn",
                        MobileIcons.IC_FOLDER,
                        0xFFF59E0B,
                        "多仓与订阅",
                        hasMultiDepots ? (a.config.depots.length() + " 个仓库") : "管理订阅",
                        () -> {
                            if (handleRef[0] != null) handleRef[0].dismiss();
                            SourcePicker.showMobileDepotCardsSheet(
                                    a, hasConfig && hasMultiDepots ? 0 : 1);
                        }),
                withRightMargin(new LinearLayout.LayoutParams(0, -2, 1f), gapPx));

        List<Cms.Site> subConfigSites = SourceController.findSubscriptionConfigSites(a);
        hubRow.addView(
                buildHubActionTile(
                        p,
                        "home-config-center-btn",
                        MobileIcons.IC_SLIDERS,
                        !subConfigSites.isEmpty() ? p.success : 0xFF8B5CF6,
                        "配置中心",
                        !subConfigSites.isEmpty()
                                ? (subConfigSites.size() == 1
                                        ? subConfigSites.get(0).name
                                        : ("内置 " + subConfigSites.size() + " 个配置站"))
                                : "订阅内置配置",
                        () -> {
                            if (handleRef[0] != null) handleRef[0].dismiss();
                            openSubscriptionConfigCenter(a, this);
                        }),
                new LinearLayout.LayoutParams(0, -2, 1f));
        content.addView(hubRow, new LinearLayout.LayoutParams(-1, -2));

        // 2B. Media Library section: OpenList/AList Poster Wall, Emby, and Personal Cloud Drives
        a.gap(content, 12);
        TextView libSecTitle = a.text("板块二 · 资源库（海报墙 & 网盘）", 12f, p.textSecondary);
        libSecTitle.setTypeface(null, Typeface.BOLD);
        libSecTitle.setPadding(a.dp(4), 0, a.dp(4), a.dp(6));
        content.addView(libSecTitle);

        LinearLayout libRow = a.row();
        libRow.setBaselineAligned(false);
        int alistCount = AlistAccounts.list(a).size();
        final int embyCount = MobileEmbyAccounts.listSaved(a).size();
        libRow.addView(
                buildHubActionTile(
                        p,
                        "hub-openlist-wall",
                        MobileIcons.IC_FOLDER,
                        0xFF0EA5E9,
                        "OpenList 海报墙",
                        alistCount > 0 ? ("已挂载 " + alistCount + " 个") : "挂载夸克等",
                        () -> {
                            if (handleRef[0] != null) handleRef[0].dismiss();
                            AlistAccounts.openManager(
                                    a, () -> switchAppContentMode(Prefs.CONTENT_MODE_LIBRARY));
                        }),
                withRightMargin(new LinearLayout.LayoutParams(0, -2, 1f), gapPx));
        libRow.addView(
                buildHubActionTile(
                        p,
                        "hub-emby-library",
                        MobileIcons.IC_PLAY,
                        0xFF10B981,
                        "Emby 媒体库",
                        embyCount > 0 ? ("已连 " + embyCount + " 台") : "连接服务器",
                        () -> {
                            if (handleRef[0] != null) handleRef[0].dismiss();
                            if (embyCount > 0) {
                                MobileWalletCardDeck.show(
                                        a, MobileWalletCardDeck.TAB_MEDIA_LIBRARY);
                            } else {
                                MobileEmbyAccounts.connect(
                                        a,
                                        site ->
                                                a.ui.post(
                                                        () ->
                                                                switchAppContentMode(
                                                                        Prefs
                                                                                .CONTENT_MODE_LIBRARY)));
                            }
                        }),
                withRightMargin(new LinearLayout.LayoutParams(0, -2, 1f), gapPx));
        libRow.addView(
                buildHubActionTile(
                        p,
                        "hub-personal-drives",
                        MobileIcons.IC_CLOUD_SYNC,
                        0xFFF59E0B,
                        "网盘与卡包",
                        driveCount > 0 ? ("已登 " + driveCount + " 个网盘") : "夸克/百度/阿里",
                        () -> {
                            if (handleRef[0] != null) handleRef[0].dismiss();
                            MobileWalletCardDeck.show(a, MobileWalletCardDeck.TAB_MEDIA_LIBRARY);
                        }),
                new LinearLayout.LayoutParams(0, -2, 1f));
        content.addView(libRow, new LinearLayout.LayoutParams(-1, -2));

        // 3. Instant 1-tap quick-switch strip for top available sites
        if (hasConfig) {
            List<Cms.Site> quickSites = new ArrayList<>();
            if (activeSite != null) quickSites.add(activeSite);
            for (Cms.Site s : a.config.sites) {
                if (s == null || !a.available(s)) continue;
                if (activeSite != null && s.key.equals(activeSite.key)) continue;
                if (SourcePreferences.isPreferred(a, s)) {
                    quickSites.add(s);
                }
                if (quickSites.size() >= 6) break;
            }
            for (Cms.Site s : a.config.sites) {
                if (quickSites.size() >= 6) break;
                if (s == null || !a.available(s)) continue;
                if (!quickSites.contains(s)) quickSites.add(s);
            }
            if (!quickSites.isEmpty()) {
                a.gap(content, 14);
                TextView quickTitle = a.text("快捷直达片源", 12f, p.textSecondary);
                quickTitle.setTypeface(null, Typeface.BOLD);
                quickTitle.setPadding(a.dp(4), 0, a.dp(4), a.dp(8));
                content.addView(quickTitle);

                for (int i = 0; i < quickSites.size(); i += 2) {
                    LinearLayout row = a.row();
                    for (int c = 0; c < 2; c++) {
                        LinearLayout.LayoutParams clp =
                                new LinearLayout.LayoutParams(0, a.dp(38), 1f);
                        if (c == 0) clp.rightMargin = a.dp(8);
                        if (i + c < quickSites.size()) {
                            final Cms.Site s = quickSites.get(i + c);
                            boolean sel = activeSite != null && s.key.equals(activeSite.key);
                            TextView chip = a.text(s.name, 12.5f, sel ? p.accent : p.textPrimary);
                            chip.setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
                            chip.setSingleLine(true);
                            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
                            chip.setGravity(Gravity.CENTER_VERTICAL);
                            chip.setPadding(a.dp(12), 0, a.dp(12), 0);
                            chip.setBackground(MobileTheme.pillBg(a, sel, 12));
                            MobileMotion.bindPress(chip, 0.95f);
                            chip.setOnClickListener(
                                    v -> {
                                        if (handleRef[0] != null) handleRef[0].dismiss();
                                        SourcePicker.commitSelectedSiteForCrashGuard(a, s.key);
                                        switchActiveVodSiteInPlace(s);
                                    });
                            row.addView(chip, clp);
                        } else {
                            row.addView(new View(a), clp);
                        }
                    }
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                    rlp.bottomMargin = a.dp(8);
                    content.addView(row, rlp);
                }
            }
        }

        // 4. Footer actions: Import Config + Group/Sort
        a.gap(content, 6);
        LinearLayout foot = a.row();
        if (hasConfig) {
            TextView manageBtn = a.text("全部分组与整理", 13f, p.textPrimary);
            manageBtn.setTypeface(null, Typeface.BOLD);
            manageBtn.setGravity(Gravity.CENTER);
            manageBtn.setBackground(MobileTheme.pillBg(a, false, 999));
            MobileMotion.bindPress(manageBtn, 0.95f);
            manageBtn.setOnClickListener(
                    v -> {
                        if (handleRef[0] != null) handleRef[0].dismiss();
                        SourcePicker.showMobileFullSourceSheet(a, "全部");
                    });
            foot.addView(
                    manageBtn,
                    withRightMargin(new LinearLayout.LayoutParams(0, a.dp(40), 1f), a.dp(8)));
        }
        TextView importBtn = a.text("导入新配置", 13f, p.accentOnFill);
        importBtn.setTypeface(null, Typeface.BOLD);
        importBtn.setGravity(Gravity.CENTER);
        importBtn.setBackground(MobileTheme.accentPillBg(a, 999));
        MobileMotion.bindPress(importBtn, 0.95f);
        importBtn.setOnClickListener(
                v -> {
                    if (handleRef[0] != null) handleRef[0].dismiss();
                    UiWidgets.showMobileImportDialog(a);
                });
        foot.addView(importBtn, new LinearLayout.LayoutParams(0, a.dp(40), 1f));
        content.addView(foot, new LinearLayout.LayoutParams(-1, -2));

        handleRef[0] =
                MobileBottomSheet.showHandle(
                        a, "Marco Movie · 源站与配置", "收纳式换源、多仓与网盘配置中心", null, null, content, true);
    }

    private LinearLayout.LayoutParams withRightMargin(LinearLayout.LayoutParams lp, int rightPx) {
        lp.rightMargin = rightPx;
        return lp;
    }

    private LinearLayout buildHubActionTile(
            MobileTheme.Palette p,
            String tag,
            int iconId,
            int badgeTint,
            String title,
            String sub,
            Runnable onTap) {
        LinearLayout tile = a.vertical();
        if (tag != null) tile.setTag(tag);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(a.dp(8), a.dp(13), a.dp(8), a.dp(12));
        tile.setBackground(MobileTheme.subtleBg(a, 16));

        FrameLayout badge = MobileIcons.badge(a, iconId, badgeTint, 36, 18);
        tile.addView(badge, new LinearLayout.LayoutParams(a.dp(36), a.dp(36)));
        a.gap(tile, 8);

        TextView t = a.text(title, 12.5f, p.textPrimary);
        t.setTypeface(null, Typeface.BOLD);
        t.setSingleLine(true);
        t.setGravity(Gravity.CENTER);
        tile.addView(t);

        TextView s = a.text(sub, 10.5f, p.textSecondary);
        s.setSingleLine(true);
        s.setEllipsize(android.text.TextUtils.TruncateAt.END);
        s.setGravity(Gravity.CENTER);
        s.setPadding(0, a.dp(2), 0, 0);
        tile.addView(s);

        MobileMotion.bindPress(tile, 0.94f);
        tile.setOnClickListener(v -> onTap.run());
        return tile;
    }

    void showQuickSourceAndModeSheet() {
        final MobileTheme.Palette p = MobileTheme.of(a);
        final MobileBottomSheet.SheetHandle[] handleRef = new MobileBottomSheet.SheetHandle[1];
        LinearLayout content = a.vertical();
        content.setPadding(a.dp(2), a.dp(4), a.dp(2), a.dp(8));

        final LinearLayout cardsHost = a.vertical();
        content.addView(cardsHost, new LinearLayout.LayoutParams(-1, -2));

        final int[] buildSerial = {0};
        final Runnable[] rebuildCards = new Runnable[1];
        rebuildCards[0] =
                () -> {
                    final int mySerial = ++buildSerial[0];
                    cardsHost.removeAllViews();
                    if (a.config == null || a.config.sites.isEmpty()) {
                        TextView empty = a.text("尚未导入片源配置，可先导入订阅源或查看推荐榜单。", 13f, p.textSecondary);
                        empty.setPadding(a.dp(4), a.dp(8), a.dp(4), a.dp(12));
                        cardsHost.addView(empty);
                        return;
                    }
                    String selKey = a.prefs.getString(Prefs.SELECTED_SITE, "");
                    boolean activePresent = false;
                    for (Cms.Site cand : a.config.sites) {
                        if (cand != null && activeSite != null && cand.key.equals(activeSite.key)) {
                            activePresent = true;
                            break;
                        }
                    }
                    if (!activePresent) {
                        Cms.Site fallback = null;
                        for (Cms.Site cand : a.config.sites) {
                            if (cand != null && cand.key.equals(selKey) && a.available(cand)) {
                                fallback = cand;
                                break;
                            }
                            if (fallback == null && cand != null && a.available(cand)) {
                                fallback = cand;
                            }
                        }
                        activeSite = fallback;
                    }

                    final List<Cms.Site> availableSites = new ArrayList<>();
                    for (Cms.Site cand : a.config.sites) {
                        if (cand != null && a.available(cand)) {
                            availableSites.add(cand);
                        }
                    }

                    float density = Math.max(1f, a.getResources().getDisplayMetrics().density);
                    float fontScale = a.getResources().getConfiguration().fontScale;
                    float windowWidthDp = a.windowWidth() / density;
                    float availWidthDp =
                            SourcePickerLayout.computeQuickSwitchContentWidthDp(
                                    windowWidthDp, a.isPortrait());
                    final int cols =
                            SourcePickerLayout.resolveQuickSwitchColumns(availWidthDp, fontScale);
                    final int gapPx = a.dp(8);
                    final int initialBatch = 24;
                    final int pageBatch = 36;
                    final String preferredIdentity = a.prefs.getString(Prefs.PREFERRED_SITE, "");

                    final int[] cursor = {0};
                    final TextView[] loadMoreBtnRef = {null};
                    final Runnable[] appendChunk = new Runnable[1];
                    appendChunk[0] =
                            () -> {
                                if (mySerial != buildSerial[0] || a.isFinishing()) return;
                                if (loadMoreBtnRef[0] != null
                                        && loadMoreBtnRef[0].getParent() == cardsHost) {
                                    cardsHost.removeView(loadMoreBtnRef[0]);
                                    loadMoreBtnRef[0] = null;
                                }
                                int start = cursor[0];
                                if (start >= availableSites.size()) return;
                                int limit =
                                        Math.min(
                                                availableSites.size(),
                                                start + (start == 0 ? initialBatch : pageBatch));
                                LinearLayout row = null;
                                int colIdx = 0;
                                for (int idx = start; idx < limit; idx++) {
                                    final Cms.Site s = availableSites.get(idx);
                                    if (row == null || colIdx == cols) {
                                        row = a.row();
                                        row.setBaselineAligned(false);
                                        LinearLayout.LayoutParams rlp =
                                                new LinearLayout.LayoutParams(-1, -2);
                                        rlp.bottomMargin = gapPx;
                                        cardsHost.addView(row, rlp);
                                        colIdx = 0;
                                    }
                                    final boolean isCur =
                                            activeSite != null && s.key.equals(activeSite.key);
                                    final boolean isPref =
                                            !preferredIdentity.isEmpty()
                                                    && preferredIdentity.equals(
                                                            SourcePreferences.identity(s));
                                    LinearLayout card =
                                            SourcePickerLayout.buildMobileSourceCard(
                                                    a,
                                                    s,
                                                    isCur,
                                                    isPref,
                                                    true,
                                                    () -> {
                                                        if (handleRef[0] != null)
                                                            handleRef[0].dismiss();
                                                        SourcePicker
                                                                .commitSelectedSiteForCrashGuard(
                                                                        a, s.key);
                                                        switchActiveVodSiteInPlace(s);
                                                    },
                                                    () -> {
                                                        a.prefs
                                                                .edit()
                                                                .putString(
                                                                        Prefs.PREFERRED_SITE,
                                                                        isPref
                                                                                ? ""
                                                                                : SourcePreferences
                                                                                        .identity(
                                                                                                s))
                                                                .apply();
                                                        a.toast(isPref ? "已取消常用片源" : "已设为常用片源");
                                                        if (rebuildCards[0] != null)
                                                            rebuildCards[0].run();
                                                    },
                                                    anchorView ->
                                                            SourcePicker.showAnchoredSiteBubble(
                                                                    a,
                                                                    a.config,
                                                                    s,
                                                                    anchorView,
                                                                    rebuildCards[0]));
                                    LinearLayout.LayoutParams clp =
                                            new LinearLayout.LayoutParams(0, -2, 1f);
                                    if (colIdx + 1 < cols) clp.rightMargin = gapPx;
                                    row.addView(card, clp);
                                    colIdx++;
                                }
                                if (row != null && colIdx > 0 && colIdx < cols) {
                                    for (int pad = colIdx; pad < cols; pad++) {
                                        LinearLayout.LayoutParams plp =
                                                new LinearLayout.LayoutParams(0, 1, 1f);
                                        if (pad + 1 < cols) plp.rightMargin = gapPx;
                                        row.addView(new View(a), plp);
                                    }
                                }
                                cursor[0] = limit;
                                int remain = availableSites.size() - cursor[0];
                                if (remain > 0) {
                                    TextView moreBtn =
                                            a.text("加载更多片源（剩余 " + remain + " 个）", 12.5f, p.accent);
                                    moreBtn.setTypeface(null, Typeface.BOLD);
                                    moreBtn.setGravity(Gravity.CENTER);
                                    moreBtn.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10));
                                    moreBtn.setBackground(MobileTheme.pillBg(a, false, 999));
                                    MobileMotion.bindPress(moreBtn, 0.96f);
                                    moreBtn.setOnClickListener(v -> appendChunk[0].run());
                                    LinearLayout.LayoutParams mlp =
                                            new LinearLayout.LayoutParams(-1, -2);
                                    mlp.bottomMargin = a.dp(8);
                                    cardsHost.addView(moreBtn, mlp);
                                    loadMoreBtnRef[0] = moreBtn;
                                }
                            };
                    appendChunk[0].run();
                };
        rebuildCards[0].run();

        final boolean hasMultiDepots =
                a.config != null && a.config.depots != null && a.config.depots.length() > 1;
        LinearLayout footerRow = a.row();
        footerRow.setPadding(0, a.dp(6), 0, 0);
        if (a.config != null && !a.config.sites.isEmpty()) {
            TextView fullPickerBtn = a.text("管理线路", 12.5f, p.textPrimary);
            fullPickerBtn.setTypeface(null, Typeface.BOLD);
            fullPickerBtn.setGravity(Gravity.CENTER);
            fullPickerBtn.setBackground(MobileTheme.pillBg(a, false, 999));
            MobileMotion.bindPress(fullPickerBtn, 0.95f);
            fullPickerBtn.setOnClickListener(
                    v -> {
                        if (handleRef[0] != null) handleRef[0].dismiss();
                        SourcePicker.showMobileFullSourceSheet(a, "全部");
                    });
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0, a.dp(38), 1f);
            flp.rightMargin = a.dp(8);
            footerRow.addView(fullPickerBtn, flp);
        }
        if (a.config != null) {
            TextView depotBtn =
                    a.text(
                            hasMultiDepots ? ("多仓 (" + a.config.depots.length() + ")") : "订阅管理",
                            12.5f,
                            p.textPrimary);
            depotBtn.setTypeface(null, Typeface.BOLD);
            depotBtn.setGravity(Gravity.CENTER);
            depotBtn.setBackground(MobileTheme.pillBg(a, false, 999));
            MobileMotion.bindPress(depotBtn, 0.95f);
            depotBtn.setOnClickListener(
                    v -> {
                        if (handleRef[0] != null) handleRef[0].dismiss();
                        SourcePicker.showMobileDepotCardsSheet(a, hasMultiDepots ? 0 : 1);
                    });
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, a.dp(38), 1f);
            dlp.rightMargin = a.dp(8);
            footerRow.addView(depotBtn, dlp);
        }
        TextView importBtn = a.text("导入配置", 12.5f, p.accentOnFill);
        importBtn.setTypeface(null, Typeface.BOLD);
        importBtn.setGravity(Gravity.CENTER);
        importBtn.setBackground(MobileTheme.accentPillBg(a, 999));
        MobileMotion.bindPress(importBtn, 0.95f);
        importBtn.setOnClickListener(
                v -> {
                    if (handleRef[0] != null) handleRef[0].dismiss();
                    UiWidgets.showMobileImportDialog(a);
                });
        footerRow.addView(importBtn, new LinearLayout.LayoutParams(0, a.dp(38), 1f));
        content.addView(footerRow, new LinearLayout.LayoutParams(-1, -2));

        handleRef[0] =
                MobileBottomSheet.showHandle(
                        a,
                        "切换片源",
                        "点选切换 · 点击右侧按钮或长按可在气泡内收藏/排序/编辑",
                        "卡包管理",
                        () -> {
                            if (handleRef[0] != null) handleRef[0].dismiss();
                            MobileWalletCardDeck.show(a, MobileWalletCardDeck.TAB_SUBSCRIPTIONS);
                        },
                        content,
                        true);
    }

    private void performTabHaptic(View v) {
        if (v == null) return;
        try {
            // 26 == HapticFeedbackConstants.SEGMENT_TICK on Android 14+ (API 34+)
            int code = Build.VERSION.SDK_INT >= 34 ? 26 : HapticFeedbackConstants.CLOCK_TICK;
            v.performHapticFeedback(code);
        } catch (Throwable ignored) {
        }
    }

    private boolean hasVisibleRenderedContentForTab(int tab) {
        if (destroyed || shellRoot == null || contentContainer == null) return false;
        int primaryIdx = MobileEditorialChrome.indexOfPrimaryTab(tab);
        if (!classicChromeStyle) {
            if (primaryIdx >= 0) {
                if (swipeHost == null || swipeHost.getVisibility() != View.VISIBLE) return false;
                if (overlayPageHost != null && overlayPageHost.getVisibility() == View.VISIBLE) {
                    return false;
                }
                if (!primaryPageRendered[primaryIdx]) return false;
                FrameLayout page = swipeHost.getPageHost(primaryIdx);
                return page != null && page.getChildCount() > 0;
            }
            return overlayPageHost != null
                    && overlayPageHost.getVisibility() == View.VISIBLE
                    && overlayPageHost.getChildCount() > 0;
        }
        View active = getActivePageContainer();
        return active instanceof ViewGroup && ((ViewGroup) active).getChildCount() > 0;
    }

    private void onDockTabTapped(int index) {
        if (index == TAB_SEARCH) {
            if (MobileFloatingSearchOverlay.isShowing(this)) {
                MobileFloatingSearchOverlay.dismissIfShowing(this, true);
                return;
            }
            if (activeTab != TAB_SEARCH
                    && (pendingSearchKeyword == null || pendingSearchKeyword.trim().isEmpty())) {
                MobileFloatingSearchOverlay.show(this);
                return;
            }
        }
        if (index == activeTab
                && lastRenderedTab == index
                && contentContainer != null
                && hasVisibleRenderedContentForTab(index)) {
            if (index == TAB_SETTINGS && settingsSubPage != 0) {
                a.pendingSettingsScrollY = -1;
                settingsSubPage = 0;
                switchTab(TAB_SETTINGS);
                return;
            }
            scrollActivePageToTop();
            expandDock();
            return;
        }
        boolean forceRebuild = index == activeTab && !hasVisibleRenderedContentForTab(index);
        switchTab(index, forceRebuild);
    }

    private boolean isPrimarySlotDirty(int primaryIdx) {
        if (primaryIdx < 0 || primaryIdx >= primaryPageRendered.length) return true;
        if (!primaryPageRendered[primaryIdx]) return true;
        int tab = MobileEditorialChrome.PRIMARY_SWIPE_TABS[primaryIdx];
        FrameLayout activeSlot =
                !classicChromeStyle && swipeHost != null
                        ? swipeHost.getPageHost(primaryIdx)
                        : (tab >= 0 && tab < classicTabSlots.length ? classicTabSlots[tab] : null);
        if (activeSlot == null || activeSlot.getChildCount() == 0) return true;
        if (tab == TAB_HOME) {
            resolveActiveSite();
            String siteKey = activeSite != null ? activeSite.key : "";
            return !UiCompat.equals(cachedHomeSiteKey, siteKey)
                    || cachedHomeSectionsRev != MobileHomeSections.revision();
        }
        if (tab == TAB_LIVE) {
            FrameLayout slot =
                    swipeHost != null
                            ? swipeHost.getPageHost(primaryIdx)
                            : classicTabSlots[TAB_LIVE];
            return cachedLiveCatalogRev != LiveController.catalogRevision()
                    || !MobileLivePage.hasActiveCatalog(slot);
        }
        if (tab == TAB_LIBRARY) {
            int curLayout =
                    MobileLibraryPage.clampHistoryLayout(
                            a.mobilePrefs().getInt(Prefs.LIBRARY_HISTORY_LAYOUT, 0));
            return cachedLibrarySubTab != librarySubTab || cachedLibraryLayoutMode != curLayout;
        }
        return false;
    }

    /**
     * Switches the active VOD site while keeping the Dynamic Pill card, "片源片单" badge, and the
     * user's current Home scroll position completely synchronized in place (never snapping back to
     * the top of the page).
     */
    void syncMountedHomeWithActiveSite() {
        refreshDynamicPill(false);
        if (activeSite != null) {
            FrameLayout homeSlot = slotForTab(TAB_HOME);
            if (homeSlot != null
                    && MobileHomePage.switchSiteInPlaceIfAttached(homeSlot, activeSite)) {
                cachedHomeSiteKey = activeSite.key != null ? activeSite.key : "";
                return;
            }
        }
        cachedHomeSiteKey = null;
        primaryPageRendered[0] = false;
        if (activeTab == TAB_HOME) {
            switchTab(TAB_HOME, true);
        }
    }

    void switchActiveVodSiteInPlace(Cms.Site nextSite) {
        if (nextSite == null) return;
        int wantMode =
                isMediaLibrarySite(nextSite)
                        ? Prefs.CONTENT_MODE_LIBRARY
                        : Prefs.CONTENT_MODE_SUBSCRIPTION;
        int curMode =
                Prefs.clampAppContentMode(
                        a.mobilePrefs()
                                .getInt(Prefs.APP_CONTENT_MODE, Prefs.CONTENT_MODE_SUBSCRIPTION));
        if (curMode != wantMode) {
            a.mobilePrefs().edit().putInt(Prefs.APP_CONTENT_MODE, wantMode).apply();
        }
        if (nextSite.key != null && !nextSite.key.isEmpty() && a.prefs != null) {
            a.prefs.edit().putString(Prefs.SELECTED_SITE, nextSite.key).apply();
        }
        this.activeSite = nextSite;
        refreshDynamicPill(false);
        FrameLayout homeSlot = slotForTab(TAB_HOME);
        if (curMode == wantMode
                && homeSlot != null
                && MobileHomePage.switchSiteInPlaceIfAttached(homeSlot, nextSite)) {
            cachedHomeSiteKey = nextSite.key != null ? nextSite.key : "";
            if (activeTab != TAB_HOME) {
                switchTab(TAB_HOME);
            }
            return;
        }
        cachedHomeSiteKey = null;
        primaryPageRendered[0] = false;
        switchTab(TAB_HOME, true);
    }

    FrameLayout slotForTab(int tab) {
        int primaryIdx = MobileEditorialChrome.indexOfPrimaryTab(tab);
        if (!classicChromeStyle && primaryIdx >= 0 && swipeHost != null) {
            return swipeHost.getPageHost(primaryIdx);
        }
        if (classicChromeStyle && tab >= 0 && tab < classicTabSlots.length) {
            return classicTabSlots[tab];
        }
        return null;
    }

    void markHomeHistoryRefreshed() {
        long curRev = WatchHistory.revision();
        cachedHomeHistoryRev = curRev;
        renderedHistoryRev = curRev;
    }

    /**
     * Incrementally updates ONLY the Continue Watching strip (Home) or history list (Library)
     * inside an already-rendered tab container, eliminating 1-second full-page rebuilds on tab
     * switches and post-PiP / post-player returns.
     */
    boolean refreshHomeHistoryInPlaceAndPill() {
        boolean refreshed = refreshTabHistoryInPlace(TAB_HOME);
        refreshDynamicPill(true);
        return refreshed;
    }

    private boolean refreshTabHistoryInPlace(int tab) {
        FrameLayout slot = slotForTab(tab);
        if (slot == null) return false;
        long curRev = WatchHistory.revision();
        if (tab == TAB_HOME) {
            if (cachedHomeHistoryRev == curRev) return true;
            if (MobileHomePage.refreshHistoryStripIfAttached(slot)) {
                cachedHomeHistoryRev = curRev;
                renderedHistoryRev = curRev;
                return true;
            }
            return false;
        }
        if (tab == TAB_LIBRARY) {
            long curDlRev = DownloadManager.revision();
            if (librarySubTab == 3 && cachedLibraryDownloadRev != curDlRev) {
                if (MobileDownloads.refreshIfAttached(slot)) {
                    cachedLibraryDownloadRev = curDlRev;
                    if (cachedLibraryHistoryRev == curRev) return true;
                }
            }
            if (cachedLibraryHistoryRev == curRev) return true;
            if (MobileLibraryPage.refreshContentIfAttached(slot)) {
                cachedLibraryHistoryRev = curRev;
                renderedHistoryRev = curRev;
                return true;
            }
            return false;
        }
        return false;
    }

    private void ensurePrimarySlotRendered(int primaryIdx, boolean forceRebuild) {
        if (swipeHost == null || primaryIdx < 0 || primaryIdx >= primaryPageRendered.length) {
            return;
        }
        int tab = MobileEditorialChrome.PRIMARY_SWIPE_TABS[primaryIdx];
        if (!forceRebuild && !isPrimarySlotDirty(primaryIdx)) {
            if (tab == TAB_LIBRARY
                    && librarySubTab == 3
                    && cachedLibraryDownloadRev != DownloadManager.revision()) {
                FrameLayout libSlot = swipeHost.getPageHost(primaryIdx);
                if (MobileDownloads.refreshIfAttached(libSlot)) {
                    cachedLibraryDownloadRev = DownloadManager.revision();
                }
            }
            if ((tab == TAB_HOME && cachedHomeHistoryRev != WatchHistory.revision())
                    || (tab == TAB_LIBRARY && cachedLibraryHistoryRev != WatchHistory.revision())) {
                if (refreshTabHistoryInPlace(tab)) {
                    return;
                }
            } else {
                return;
            }
        }
        FrameLayout slot = swipeHost.getPageHost(primaryIdx);
        ImageLoader.detachImageViews(slot);
        slot.removeAllViews();
        renderingPrimaryIdx = primaryIdx;
        try {
            if (tab == TAB_HOME) {
                resolveActiveSite();
                cachedHomeSiteKey = activeSite != null ? activeSite.key : "";
                cachedHomeSectionsRev = MobileHomeSections.revision();
                cachedHomeHistoryRev = WatchHistory.revision();
                renderedHomeSectionsRev = cachedHomeSectionsRev;
                renderedHistoryRev = cachedHomeHistoryRev;
                MobileHomePage.render(this, slot);
            } else if (tab == TAB_LIVE) {
                cachedLiveCatalogRev = LiveController.catalogRevision();
                MobileLivePage.render(this, slot);
            } else if (tab == TAB_LIBRARY) {
                cachedLibraryHistoryRev = WatchHistory.revision();
                cachedLibraryDownloadRev = DownloadManager.revision();
                cachedLibrarySubTab = librarySubTab;
                cachedLibraryLayoutMode =
                        MobileLibraryPage.clampHistoryLayout(
                                a.mobilePrefs().getInt(Prefs.LIBRARY_HISTORY_LAYOUT, 0));
                renderedHistoryRev = cachedLibraryHistoryRev;
                MobileLibraryPage.render(this, slot);
            }
            primaryPageRendered[primaryIdx] = true;
        } finally {
            renderingPrimaryIdx = -1;
        }
    }

    /** Fast 0ms chrome + state commit when swiping directly between cached primary tabs. */
    private void onPrimaryTabSelected(int targetTab, boolean fromSwipe) {
        int prevTab = lastRenderedTab;
        if (prevTab == TAB_LIVE && targetTab != TAB_LIVE) {
            MobileLivePage.onPageExit();
            MobileLivePage.releasePendingReturnHandoff();
        }
        activeTab = targetTab;
        lastPrimaryTab = targetTab;
        lastRenderedTab = targetTab;
        MobileShell.syncFromRootTab(targetTab);
        expandDock();
        int primaryIdx = MobileEditorialChrome.indexOfPrimaryTab(targetTab);
        if (persistentTopBar != null) {
            persistentTopBar.setActiveTab(targetTab, !fromSwipe);
            applyPrimaryTabChrome(primaryIdx);
        }
        if (prevTab != TAB_LIVE && targetTab == TAB_LIVE) {
            MobileLivePage.onPageEnter();
        }
        if (targetTab == TAB_LIBRARY && librarySubTab == 3) {
            FrameLayout libSlot = slotForTab(TAB_LIBRARY);
            if (libSlot != null && MobileDownloads.refreshIfAttached(libSlot)) {
                cachedLibraryDownloadRev = DownloadManager.revision();
            }
        }
        if (dynamicPill != null) {
            dynamicPill.syncActiveTab(targetTab);
            if (MobileDynamicPill.hasPendingPlaybackReturn()) {
                dynamicPill.refreshState(true);
            }
        }
        if (prevTab >= 0 && prevTab != targetTab) {
            performTabHaptic(persistentTopBar != null ? persistentTopBar : shellRoot);
        }
        a.syncAutoPip();
    }

    void applyShellChromeStyle(int rawStyle, ScrollView preserveSettingsScroll) {
        int next = clampShellChromeStyle(rawStyle);
        int cur = resolveShellChromeStyle(a);
        a.mobilePrefs().edit().putInt(Prefs.SHELL_CHROME_STYLE, next).apply();
        if (next == cur && classicChromeStyle == (next == SHELL_STYLE_CLASSIC)) {
            return;
        }
        if (preserveSettingsScroll != null) {
            a.pendingSettingsScrollY = preserveSettingsScroll.getScrollY();
        }
        show(a);
        a.toast("已切换为" + shellChromeStyleLabel(next) + "样式");
    }

    void switchTab(int index) {
        switchTab(index, false);
    }

    void switchTab(int index, boolean forceRebuild) {
        dismissQuickMenu(false);
        MobileFloatingSearchOverlay.dismissIfShowing(this, false);
        PluginDialogStyler.clearInteractivePluginUiLeaseIfNoVisibleDialog(a);
        if (forceRebuild && ambientCanvas != null) {
            ambientCanvas.resetWallpaper();
        }
        if (pendingCrossSwapCancel != null) {
            Runnable cancelPrev = pendingCrossSwapCancel;
            pendingCrossSwapCancel = null;
            cancelPrev.run();
        }
        if (activeTab == TAB_SEARCH && index != TAB_SEARCH) {
            MobileSearchPage.onPageExit();
        }
        if (activeTab == TAB_LIVE && index != TAB_LIVE) {
            MobileLivePage.onPageExit();
            MobileLivePage.releasePendingReturnHandoff();
        }
        if (activeTab == TAB_SETTINGS && index != TAB_SETTINGS) {
            a.pendingSettingsScrollY = -1;
        }
        int prevTab = lastRenderedTab;
        boolean switched = prevTab >= 0 && prevTab != index;
        int primaryIdx = MobileEditorialChrome.indexOfPrimaryTab(index);
        boolean wasPrimary = MobileEditorialChrome.indexOfPrimaryTab(prevTab) >= 0;

        if (classicChromeStyle) {
            switchTabClassic(index, prevTab, switched, primaryIdx, forceRebuild);
            return;
        }

        activeTab = index;
        if (primaryIdx >= 0) {
            lastPrimaryTab = index;
        }
        lastRenderedTab = index;
        MobileShell.syncFromRootTab(index);
        expandDock();

        // Only cancel background page network requests when actually rebuilding a page or entering
        // Search — NEVER cancel warm Home/Library/Settings-Root requests on cached tab switches!
        boolean enteringWarmSettingsRoot =
                index == TAB_SETTINGS
                        && !forceRebuild
                        && settingsSubPage == 0
                        && (settingsHighlightKey == null || settingsHighlightKey.isEmpty())
                        && cachedSettingsRootReady;
        if (!enteringWarmSettingsRoot
                && (primaryIdx < 0 || forceRebuild || isPrimarySlotDirty(primaryIdx))) {
            a.cancelPageRequests();
        }

        if (persistentTopBar != null) {
            persistentTopBar.setActiveTab(index, switched && primaryIdx >= 0 && wasPrimary);
        }
        if (dynamicPill != null) {
            dynamicPill.syncActiveTab(index);
            dynamicPill.refreshState(MobileDynamicPill.hasPendingPlaybackReturn());
        }
        if (switched) {
            performTabHaptic(persistentTopBar != null ? persistentTopBar : shellRoot);
        }

        if (swipeHost == null || overlayPageHost == null) return;

        // Primary tab branch (发现 / 直播 / 我的): instant cached ViewPager slide, ZERO rebuild!
        if (primaryIdx >= 0) {
            hideOverlayPreservingWarmSettingsRoot();
            if (swipeHost.getVisibility() != View.VISIBLE) {
                swipeHost.setVisibility(View.VISIBLE);
            }
            ensurePrimarySlotRendered(primaryIdx, forceRebuild);
            if (index == TAB_LIBRARY && librarySubTab == 3) {
                FrameLayout libSlot = swipeHost.getPageHost(primaryIdx);
                if (libSlot != null && MobileDownloads.refreshIfAttached(libSlot)) {
                    cachedLibraryDownloadRev = DownloadManager.revision();
                }
            }
            applyPrimaryTabChrome(primaryIdx);
            if (switched && wasPrimary) {
                swipeHost.animateToPrimaryIndex(primaryIdx);
                if (index == TAB_LIVE) {
                    a.ui.postDelayed(MobileLivePage::onPageEnter, 160L);
                }
            } else {
                swipeHost.snapToPrimaryIndex(primaryIdx);
                if (index == TAB_LIVE) {
                    MobileLivePage.onPageEnter();
                }
            }
            a.syncAutoPip();
            return;
        }

        // Overlay tab branch (设置 / 搜索): renders cleanly ABOVE the cached primary ViewPager!
        int settingsSubDir =
                (!switched && index == TAB_SETTINGS)
                        ? MobileSettingsScreen.computeTransitionDirection(
                                lastRenderedSettingsSub, settingsSubPage)
                        : 0;
        lastRenderedSettingsSub = index == TAB_SETTINGS ? settingsSubPage : 0;
        overlayPageHost.setVisibility(View.VISIBLE);
        clearTransientOverlayChildren();
        a.applyMobileSystemBars(false, false);

        View activeOverlayPage = null;
        if (index == TAB_SETTINGS) {
            boolean isCleanRoot =
                    settingsSubPage == 0
                            && (settingsHighlightKey == null || settingsHighlightKey.isEmpty());
            if (isCleanRoot) {
                ensureWarmSettingsRootMounted(forceRebuild);
                MobileSettingsScreen.refreshRootBadgesInPlace(this, cachedSettingsRootSlot);
                activeOverlayPage = cachedSettingsRootSlot;
            } else {
                if (cachedSettingsRootSlot != null) {
                    cachedSettingsRootSlot.setVisibility(View.GONE);
                }
                FrameLayout subHost = new FrameLayout(a);
                overlayPageHost.addView(subHost, new FrameLayout.LayoutParams(-1, -1));
                MobileSettingsScreen.render(this, subHost);
                activeOverlayPage = subHost;
            }
        } else if (index == TAB_SEARCH) {
            if (cachedSettingsRootSlot != null) {
                cachedSettingsRootSlot.setVisibility(View.GONE);
            }
            FrameLayout searchHost = new FrameLayout(a);
            overlayPageHost.addView(searchHost, new FrameLayout.LayoutParams(-1, -1));
            MobileSearchPage.render(this, searchHost);
            activeOverlayPage = searchHost;
        }
        boolean animateOverlaySwap =
                !suppressNextSearchOverlaySwapAnim
                        && (switched || index != TAB_SETTINGS || settingsSubDir != 0);
        if (animateOverlaySwap && !MobileMotion.isReduced(a) && activeOverlayPage != null) {
            int dir = settingsSubDir != 0 ? settingsSubDir : 1;
            MobileMotion.animatePageSwap(activeOverlayPage, dir, settingsSubDir != 0 ? 22f : 10f);
        }
        a.syncAutoPip();
    }

    private void hideOverlayPreservingWarmSettingsRoot() {
        if (overlayPageHost == null || overlayPageHost.getVisibility() != View.VISIBLE) {
            return;
        }
        View focused = overlayPageHost.findFocus();
        if (focused != null) {
            focused.clearFocus();
        }
        clearTransientOverlayChildren();
        if (cachedSettingsRootSlot != null) {
            cachedSettingsRootSlot.animate().cancel();
            cachedSettingsRootSlot.setVisibility(View.GONE);
        }
        overlayPageHost.setVisibility(View.GONE);
    }

    private void clearTransientOverlayChildren() {
        if (overlayPageHost == null) return;
        for (int i = overlayPageHost.getChildCount() - 1; i >= 0; i--) {
            View child = overlayPageHost.getChildAt(i);
            if (child == cachedSettingsRootSlot) continue;
            ImageLoader.detachImageViews(child);
            overlayPageHost.removeViewAt(i);
        }
    }

    private void ensureWarmSettingsRootMounted(boolean forceRebuild) {
        if (overlayPageHost == null) return;
        if (cachedSettingsRootSlot == null) {
            cachedSettingsRootSlot = new FrameLayout(a);
            cachedSettingsRootSlot.setTag("cached-settings-root-slot");
        }
        if (cachedSettingsRootSlot.getParent() != overlayPageHost) {
            if (cachedSettingsRootSlot.getParent() instanceof ViewGroup) {
                ((ViewGroup) cachedSettingsRootSlot.getParent()).removeView(cachedSettingsRootSlot);
            }
            overlayPageHost.addView(cachedSettingsRootSlot, new FrameLayout.LayoutParams(-1, -1));
        }
        if (forceRebuild
                || !cachedSettingsRootReady
                || cachedSettingsRootSlot.getChildCount() == 0) {
            ImageLoader.detachImageViews(cachedSettingsRootSlot);
            cachedSettingsRootSlot.removeAllViews();
            int prevSub = settingsSubPage;
            String prevKey = settingsHighlightKey;
            settingsSubPage = 0;
            settingsHighlightKey = "";
            try {
                MobileSettingsScreen.render(this, cachedSettingsRootSlot);
                cachedSettingsRootReady = true;
            } finally {
                settingsSubPage = prevSub;
                settingsHighlightKey = prevKey;
            }
        }
        cachedSettingsRootSlot.animate().cancel();
        cachedSettingsRootSlot.setAlpha(1f);
        cachedSettingsRootSlot.setTranslationX(0f);
        cachedSettingsRootSlot.setVisibility(View.VISIBLE);
    }

    private void ensureWarmSettingsRootPrebuilt() {
        if (classicChromeStyle || overlayPageHost == null || cachedSettingsRootReady) return;
        ensureWarmSettingsRootMounted(false);
        if (activeTab != TAB_SETTINGS && cachedSettingsRootSlot != null) {
            cachedSettingsRootSlot.setVisibility(View.GONE);
        }
    }

    private void switchTabClassic(
            int index, int prevTab, boolean switched, int primaryIdx, boolean forceRebuild) {
        if (switched) {
            clearPendingRelayoutScrollState();
            MobileLivePage.clearRelayoutState();
        }
        activeTab = index;
        if (primaryIdx >= 0) {
            lastPrimaryTab = index;
        }
        lastRenderedTab = index;
        MobileShell.syncFromRootTab(index);
        expandDock();

        boolean cacheableClassicSettingsRoot =
                index == TAB_SETTINGS
                        && settingsSubPage == 0
                        && (settingsHighlightKey == null || settingsHighlightKey.isEmpty())
                        && lastRenderedSettingsSub == 0;
        boolean cacheablePrimary =
                (primaryIdx >= 0
                                && index >= 0
                                && index < classicTabSlots.length
                                && (index == TAB_HOME || index == TAB_LIVE || index == TAB_LIBRARY))
                        || cacheableClassicSettingsRoot;
        boolean needRebuild =
                forceRebuild
                        || !cacheablePrimary
                        || classicTabSlots[index] == null
                        || classicTabSlots[index].getParent() != contentContainer
                        || classicTabSlots[index].getChildCount() == 0
                        || (primaryIdx >= 0 && isPrimarySlotDirty(primaryIdx));
        if (needRebuild) {
            a.cancelPageRequests();
        }

        MobileTheme.Palette p = MobileTheme.of(a);
        if (activeNavTrack != null) {
            View selected = index >= 0 && index < tabItemViews.length ? tabItemViews[index] : null;
            activeNavTrack.setActiveIndex(
                    selected == null ? -1 : activeNavTrack.indexOfChild(selected), switched);
        }
        if (switched) {
            performTabHaptic(activeNavTrack != null ? activeNavTrack : shellRoot);
        }

        for (int i = 0; i < 5; i++) {
            boolean sel = (i == index);
            if (tabIconViews[i] != null) {
                tabIconViews[i].setTint(sel ? p.accent : p.textSecondary);
                tabIconViews[i].setFilled(sel);
                if (sel && switched) {
                    MobileMotion.popBounce(tabIconViews[i]);
                }
            }
            if (tabLabelViews[i] != null) {
                tabLabelViews[i].setTextColor(sel ? p.accent : p.textSecondary);
                tabLabelViews[i].setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
            }
        }

        if (collapsedPillIcon != null && collapsedPillLabel != null) {
            int safeIdx = index >= 0 && index < TAB_ICON_IDS.length ? index : TAB_HOME;
            collapsedPillIcon.setIcon(TAB_ICON_IDS[safeIdx]);
            collapsedPillIcon.setTint(p.accent);
            collapsedPillIcon.setFilled(true);
            collapsedPillLabel.setText(TAB_NAMES[safeIdx]);
        }

        float actionStroke = MobileTheme.hairlinePx(a);
        if (searchBubble instanceof FrameLayout) {
            FrameLayout sb = (FrameLayout) searchBubble;
            boolean sSel = (index == TAB_SEARCH);
            View targetBtn = searchBubbleMedallion != null ? searchBubbleMedallion : sb;
            targetBtn.setBackground(
                    new MobileTheme.SculptedActionDrawable(p.isDark, sSel, p.accent, actionStroke));
            UiCompat.setElevation(targetBtn, a.dp(sSel ? 4f : (p.isDark ? 1.5f : 2.5f)));
            if (searchBubbleIcon != null) {
                searchBubbleIcon.setTint(sSel ? p.accentOnFill : p.textPrimary);
                searchBubbleIcon.setFilled(sSel);
            }
            if (sSel && switched) {
                MobileMotion.popBounce(sb);
            }
        }
        if (collapsedSearchBubble instanceof FrameLayout) {
            FrameLayout csb = (FrameLayout) collapsedSearchBubble;
            boolean sSel = (index == TAB_SEARCH);
            View targetBtn = collapsedSearchMedallion != null ? collapsedSearchMedallion : csb;
            targetBtn.setBackground(
                    new MobileTheme.SculptedActionDrawable(p.isDark, sSel, p.accent, actionStroke));
            UiCompat.setElevation(targetBtn, a.dp(sSel ? 4f : (p.isDark ? 1.5f : 2.5f)));
            if (collapsedSearchIcon != null) {
                collapsedSearchIcon.setTint(sSel ? p.accentOnFill : p.textPrimary);
                collapsedSearchIcon.setFilled(sSel);
            }
        }

        if (contentContainer == null) return;
        if (exitingPageView != null) {
            exitingPageView.animate().cancel();
            exitingPageView = null;
        }
        int settingsSubDir =
                (!switched && index == TAB_SETTINGS)
                        ? MobileSettingsScreen.computeTransitionDirection(
                                lastRenderedSettingsSub, settingsSubPage)
                        : 0;
        lastRenderedSettingsSub = index == TAB_SETTINGS ? settingsSubPage : 0;

        // Hide other cached slots cleanly instead of destroying warm
        // Home/Live/Library/Settings-Root trees.
        for (int i = 0; i < classicTabSlots.length; i++) {
            FrameLayout other = classicTabSlots[i];
            if (other == null || i == index) continue;
            if (i == TAB_SEARCH || (i == TAB_SETTINGS && lastRenderedSettingsSub != 0)) {
                ImageLoader.detachImageViews(other);
                other.removeAllViews();
            } else if (i == TAB_SETTINGS) {
                View focused = other.findFocus();
                if (focused != null) focused.clearFocus();
            }
            other.animate().cancel();
            other.setVisibility(View.GONE);
        }

        FrameLayout targetSlot =
                (index >= 0 && index < classicTabSlots.length) ? classicTabSlots[index] : null;
        if (targetSlot == null || targetSlot.getParent() != contentContainer) {
            targetSlot = new FrameLayout(a);
            if (index >= 0 && index < classicTabSlots.length) {
                classicTabSlots[index] = targetSlot;
            }
            contentContainer.addView(targetSlot, new FrameLayout.LayoutParams(-1, -1));
        }
        targetSlot.animate().cancel();
        targetSlot.setAlpha(1f);
        targetSlot.setTranslationX(0f);
        targetSlot.setVisibility(View.VISIBLE);

        if (cacheablePrimary && !needRebuild) {
            // Instant 0ms cached tab switch; refresh only history strip/list or Settings badges.
            if (index == TAB_HOME || index == TAB_LIBRARY) {
                if (!refreshTabHistoryInPlace(index)) {
                    needRebuild = true;
                }
                if (!needRebuild && index == TAB_LIBRARY && librarySubTab == 3) {
                    if (MobileDownloads.refreshIfAttached(targetSlot)) {
                        cachedLibraryDownloadRev = DownloadManager.revision();
                    }
                }
            } else if (index == TAB_SETTINGS) {
                MobileSettingsScreen.refreshRootBadgesInPlace(this, targetSlot);
            }
            if (!needRebuild) {
                if (primaryIdx >= 0 && primaryIdx < tabChrome.length) {
                    boolean overHero = index == TAB_HOME && tabChrome[primaryIdx].overDarkHero;
                    setStatusBarVeilAlpha(overHero ? 0f : 1f);
                    a.applyMobileSystemBars(false, overHero);
                } else {
                    setStatusBarVeilAlpha(1f);
                    a.applyMobileSystemBars(false, false);
                }
                if (index == TAB_LIVE) {
                    MobileLivePage.onPageEnter();
                }
                if (switched && !MobileMotion.isReduced(a)) {
                    int dir = index > prevTab ? 1 : -1;
                    MobileMotion.animatePageSwap(targetSlot, dir, 10f);
                }
                ImageLoader.resumeMissingPosters(a, targetSlot);
                a.syncAutoPip();
                return;
            }
        }

        setStatusBarVeilAlpha(1f);
        a.applyMobileSystemBars(false, false);
        if (primaryIdx >= 0 && primaryIdx < tabChrome.length) {
            tabChrome[primaryIdx].overDarkHero = false;
        }
        ImageLoader.detachImageViews(targetSlot);
        targetSlot.removeAllViews();
        resolveActiveSite();

        switch (index) {
            case TAB_LIVE:
                cachedLiveCatalogRev = LiveController.catalogRevision();
                MobileLivePage.render(this, targetSlot);
                if (primaryIdx >= 0) primaryPageRendered[primaryIdx] = true;
                MobileLivePage.onPageEnter();
                break;
            case TAB_LIBRARY:
                cachedLibraryHistoryRev = WatchHistory.revision();
                cachedLibrarySubTab = librarySubTab;
                cachedLibraryLayoutMode =
                        MobileLibraryPage.clampHistoryLayout(
                                a.mobilePrefs().getInt(Prefs.LIBRARY_HISTORY_LAYOUT, 0));
                renderedHistoryRev = cachedLibraryHistoryRev;
                MobileLibraryPage.render(this, targetSlot);
                if (primaryIdx >= 0) primaryPageRendered[primaryIdx] = true;
                break;
            case TAB_SETTINGS:
                MobileSettingsScreen.render(this, targetSlot);
                break;
            case TAB_SEARCH:
                MobileSearchPage.render(this, targetSlot);
                break;
            case TAB_HOME:
            default:
                cachedHomeSectionsRev = MobileHomeSections.revision();
                cachedHomeHistoryRev = WatchHistory.revision();
                renderedHomeSectionsRev = cachedHomeSectionsRev;
                renderedHistoryRev = cachedHomeHistoryRev;
                MobileHomePage.render(this, targetSlot);
                cachedHomeSiteKey = activeSite != null ? activeSite.key : "";
                if (primaryIdx >= 0) primaryPageRendered[primaryIdx] = true;
                break;
        }

        if ((switched || settingsSubDir != 0) && !suppressNextSearchOverlaySwapAnim) {
            int dir = switched ? (index > prevTab ? 1 : -1) : settingsSubDir;
            float slideDp = switched ? 12f : 22f;
            if (!MobileMotion.isReduced(a)) {
                MobileMotion.animatePageSwap(targetSlot, dir, slideDp);
            }
        }
        a.syncAutoPip();
    }

    /**
     * Refined Liquid Glass active-tab indicator track driven by asymmetric leading/trailing {@link
     * MotionSpring} physics: embraces the full tab cell (icon + label) with a translucent vertical
     * sheen and crisp rim highlight instead of an oversized icon-only oval.
     */
    static final class SpringNavTrackView extends LinearLayout {
        private static final float LEAD_SPRING_FREQ = 25.5f;
        private static final float TRAIL_SPRING_FREQ = 17.5f;

        private final MainActivity a;
        private final boolean vertical;
        private final boolean isDark;
        private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pillRect = new RectF();
        private final int baseFillColor;
        private MotionSpring startSpring;
        private MotionSpring endSpring;
        private final MotionSpring alphaSpring;
        private MotionLoop.Step springStep;
        private int activeIndex = -1;
        private boolean laidOut;
        private android.graphics.LinearGradient cachedPillShader;
        private android.graphics.LinearGradient cachedRimShader;
        private float shaderTop = Float.NaN;
        private float shaderBottom = Float.NaN;
        private int shaderTopTint;
        private int shaderBotTint;

        SpringNavTrackView(MainActivity activity, boolean vertical, int fillColor) {
            this(activity, vertical, fillColor, true);
        }

        SpringNavTrackView(MainActivity activity, boolean vertical, int fillColor, boolean isDark) {
            super(activity);
            this.a = activity;
            this.vertical = vertical;
            this.isDark = isDark;
            this.baseFillColor = fillColor;
            setOrientation(vertical ? VERTICAL : HORIZONTAL);
            setWillNotDraw(false);
            pillPaint.setStyle(Paint.Style.FILL);
            pillPaint.setColor(fillColor);
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(Math.max(1f, activity.dp(0.75f)));
            float baseFreq = MotionTokens.SPRING_HUD_POPUP.motionSpringFrequency;
            this.startSpring = new MotionSpring(0f, baseFreq, 0.4f);
            this.endSpring = new MotionSpring(0f, baseFreq, 0.4f);
            this.alphaSpring = new MotionSpring(0f, baseFreq, 0.01f);
        }

        void setActiveIndex(int index, boolean animate) {
            this.activeIndex = index;
            if (!laidOut) {
                invalidate();
                return;
            }
            updateTargets(animate && !MobileMotion.isReduced(a));
        }

        private float[] computeIndicatorSpan(View child) {
            if (vertical) {
                float insetY = a.dp(1.5f);
                return new float[] {child.getTop() + insetY, child.getBottom() - insetY};
            }
            float insetX = a.dp(1.5f);
            return new float[] {child.getLeft() + insetX, child.getRight() - insetX};
        }

        private void updateTargets(boolean animate) {
            boolean inBounds = activeIndex >= 0 && activeIndex < getChildCount();
            if (!inBounds) {
                if (animate) {
                    alphaSpring.target(0f);
                    startSpringLoop();
                } else {
                    stopSpringLoop();
                    alphaSpring.snap(0f);
                    invalidate();
                }
                return;
            }
            View child = getChildAt(activeIndex);
            float[] span = computeIndicatorSpan(child);
            float targetStart = span[0];
            float targetEnd = span[1];
            boolean wasHidden = alphaSpring.value <= 0.05f;
            if (!animate || wasHidden) {
                startSpring.snap(targetStart);
                endSpring.snap(targetEnd);
                if (animate) {
                    alphaSpring.target(1f);
                    startSpringLoop();
                } else {
                    stopSpringLoop();
                    alphaSpring.snap(1f);
                    invalidate();
                }
                return;
            }
            // Asymmetric lead/trail spring frequencies create a subtle M3 Expressive elastic
            // stretch in the direction of motion while keeping zero positional discontinuity.
            boolean movingForward = targetStart >= startSpring.value;
            float startFreq = movingForward ? TRAIL_SPRING_FREQ : LEAD_SPRING_FREQ;
            float endFreq = movingForward ? LEAD_SPRING_FREQ : TRAIL_SPRING_FREQ;
            float curStart = startSpring.value;
            float curStartVel = startSpring.velocity;
            float curEnd = endSpring.value;
            float curEndVel = endSpring.velocity;
            startSpring = new MotionSpring(curStart, startFreq, 0.4f);
            startSpring.velocity = curStartVel;
            startSpring.target(targetStart);
            endSpring = new MotionSpring(curEnd, endFreq, 0.4f);
            endSpring.velocity = curEndVel;
            endSpring.target(targetEnd);
            alphaSpring.target(1f);
            startSpringLoop();
        }

        private void startSpringLoop() {
            if (springStep == null) {
                springStep =
                        dt -> {
                            if (!UiCompat.isAttached(this)) {
                                springStep = null;
                                return false;
                            }
                            boolean m1 = startSpring.step(dt);
                            boolean m2 = endSpring.step(dt);
                            boolean m3 = alphaSpring.step(dt);
                            invalidate();
                            boolean moving = m1 || m2 || m3;
                            if (!moving) springStep = null;
                            return moving;
                        };
            }
            MotionLoop.add(springStep);
        }

        private void stopSpringLoop() {
            if (springStep != null) {
                MotionLoop.remove(springStep);
                springStep = null;
            }
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            boolean first = !laidOut;
            laidOut = true;
            if (first || changed) {
                updateTargets(false);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float aFrac = Math.max(0f, Math.min(1f, alphaSpring.value));
            if (aFrac <= 0.01f || endSpring.value <= startSpring.value) return;
            if (vertical) {
                float padH = getPaddingLeft() + a.dp(1f);
                pillRect.set(padH, startSpring.value, getWidth() - padH, endSpring.value);
            } else {
                float padV = getPaddingTop() + a.dp(0.5f);
                pillRect.set(startSpring.value, padV, endSpring.value, getHeight() - padV);
            }
            int topTint =
                    MobileTheme.withAlpha(
                            isDark ? 0xFFFFFFFF : 0xFFFFFFFF,
                            Math.round((isDark ? 0x30 : 0xFA) * aFrac));
            int botTint =
                    MobileTheme.withAlpha(
                            isDark ? 0xFFE6ECF7 : 0xFFE4EAF4,
                            Math.round((isDark ? 0x14 : 0xE6) * aFrac));
            if (cachedPillShader == null
                    || Math.abs(pillRect.top - shaderTop) > 0.5f
                    || Math.abs(pillRect.bottom - shaderBottom) > 0.5f
                    || topTint != shaderTopTint
                    || botTint != shaderBotTint) {
                shaderTop = pillRect.top;
                shaderBottom = pillRect.bottom;
                shaderTopTint = topTint;
                shaderBotTint = botTint;
                cachedPillShader =
                        new android.graphics.LinearGradient(
                                0f,
                                pillRect.top,
                                0f,
                                pillRect.bottom,
                                topTint,
                                botTint,
                                Shader.TileMode.CLAMP);
                cachedRimShader =
                        new android.graphics.LinearGradient(
                                0f,
                                pillRect.top,
                                0f,
                                pillRect.bottom,
                                MobileTheme.withAlpha(
                                        0xFFFFFFFF, Math.round((isDark ? 0x46 : 0xFF) * aFrac)),
                                MobileTheme.withAlpha(
                                        isDark ? 0xFFFFFFFF : 0xFF0F172A,
                                        Math.round((isDark ? 0x16 : 0x24) * aFrac)),
                                Shader.TileMode.CLAMP);
            }
            pillPaint.setShader(cachedPillShader);
            float r = Math.min(pillRect.width(), pillRect.height()) * 0.5f;
            canvas.drawRoundRect(pillRect, r, r, pillPaint);
            pillPaint.setShader(null);
            rimPaint.setShader(cachedRimShader);
            canvas.drawRoundRect(pillRect, r, r, rimPaint);
            rimPaint.setShader(null);
        }

        @Override
        protected void onDetachedFromWindow() {
            stopSpringLoop();
            super.onDetachedFromWindow();
        }
    }

    private static volatile String lastNonConfigSiteKey = "";

    static void rememberLastNonConfigSite(String siteKey) {
        if (siteKey != null && !siteKey.trim().isEmpty()) {
            lastNonConfigSiteKey = siteKey.trim();
        }
    }

    /**
     * Universal entry into the active subscription's built-in Config Center site(s) (OK / PG / FTY
     * / Wex / DrPy / JS / Python / CatPaw / T4). Never hijacks to legacy My Cloud Drive UI.
     */
    static void openSubscriptionConfigCenter(MainActivity a, MobileRootShell shell) {
        if (a == null || a.isFinishing()) return;
        List<Cms.Site> cfgSites = SourceController.findSubscriptionConfigSites(a);
        if (cfgSites.isEmpty()) {
            if (a.config == null || a.config.sites == null || a.config.sites.isEmpty()) {
                a.toast("尚未导入订阅源，请先添加片源订阅");
                UiWidgets.showMobileImportDialog(a);
            } else {
                a.toast("当前订阅未内置配置中心站点，可在订阅源列表中直接切换");
            }
            return;
        }
        if (cfgSites.size() == 1) {
            openSubscriptionConfigCenterSite(a, shell, cfgSites.get(0));
            return;
        }
        String[] labels = new String[cfgSites.size()];
        for (int i = 0; i < cfgSites.size(); i++) {
            Cms.Site cs = cfgSites.get(i);
            labels[i] = (cs.name == null || cs.name.trim().isEmpty()) ? cs.key : cs.name.trim();
        }
        MobileBottomSheet.showPicker(
                a,
                "订阅源配置中心",
                "选择当前订阅内置的配置中心站点",
                labels,
                0,
                idx -> {
                    if (idx >= 0 && idx < cfgSites.size()) {
                        openSubscriptionConfigCenterSite(a, shell, cfgSites.get(idx));
                    }
                });
    }

    static void openSubscriptionConfigCenterSite(
            MainActivity a, MobileRootShell shell, Cms.Site cfgSite) {
        if (a == null || a.isFinishing() || cfgSite == null) return;
        if (shell != null
                && shell.activeSite != null
                && !SourceController.isConfigOrNetdiskSite(shell.activeSite)
                && shell.activeSite.key != null
                && !shell.activeSite.key.isEmpty()) {
            lastNonConfigSiteKey = shell.activeSite.key;
        }
        a.prefs.edit().putString(Prefs.SELECTED_SITE, cfgSite.key).apply();
        a.homeData.remove(cfgSite.key);
        if (shell != null && shell.shellRoot != null && UiCompat.isAttached(shell.shellRoot)) {
            shell.activeSite = cfgSite;
            shell.switchTab(TAB_HOME, true);
        } else {
            a.home();
        }
    }

    static void returnFromConfigCenter(MainActivity a, MobileRootShell shell) {
        if (a == null || a.isFinishing()) return;
        Cms.Site target = null;
        if (a.config != null && a.config.sites != null) {
            if (!lastNonConfigSiteKey.isEmpty()) {
                for (Cms.Site s : a.config.sites) {
                    if (s != null
                            && lastNonConfigSiteKey.equals(s.key)
                            && a.available(s)
                            && !SourceController.isConfigOrNetdiskSite(s)) {
                        target = s;
                        break;
                    }
                }
            }
            if (target == null) {
                for (Cms.Site s : a.config.sites) {
                    if (s != null
                            && a.available(s)
                            && !SourceController.isConfigOrNetdiskSite(s)
                            && !PanSearchSupport.isPanSearchSite(s)) {
                        target = s;
                        break;
                    }
                }
            }
        }
        if (target != null) {
            a.prefs.edit().putString(Prefs.SELECTED_SITE, target.key).apply();
            if (shell != null && shell.shellRoot != null && UiCompat.isAttached(shell.shellRoot)) {
                shell.activeSite = target;
                shell.switchTab(TAB_HOME, true);
            } else {
                a.home();
            }
        } else if (shell != null) {
            shell.showQuickSourceAndModeSheet();
        }
    }

    /**
     * Day/Night ambient background canvas supporting custom wallpaper + dim veil or soft dynamic
     * cover tint glow (delicate pastel morning mist in Daylight Alabaster, deep ambient glow in
     * Cinema Obsidian).
     */
    static final class AmbientCanvasView extends View {
        private final MainActivity a;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF dstRect = new RectF();
        private int dynamicTint;
        private Bitmap wallpaper;
        private boolean wallpaperChecked;
        private int wallpaperGen;
        private RadialGradient cachedGlowShader;
        private int cachedGlowW;
        private int cachedGlowH;
        private int cachedGlowColor;

        AmbientCanvasView(MainActivity activity) {
            super(activity);
            this.a = activity;
            this.dynamicTint = MobileTheme.of(activity).accent;
        }

        void setDynamicTint(int color) {
            if (this.dynamicTint != color) {
                this.dynamicTint = color;
                invalidate();
            }
        }

        void resetWallpaper() {
            wallpaperGen++;
            wallpaper = null;
            wallpaperChecked = false;
            invalidate();
        }

        @Override
        protected void onDetachedFromWindow() {
            wallpaperGen++;
            wallpaper = null;
            wallpaperChecked = false;
            super.onDetachedFromWindow();
        }

        private void ensureWallpaper(final int targetW, final int targetH) {
            if (wallpaperChecked || a.isTerminating() || a.artwork.isShutdown()) return;
            wallpaperChecked = true;
            final File f = new File(a.getFilesDir(), "wallpaper.jpg");
            if (!f.exists()) return;
            final int reqW = Math.max(1080, targetW);
            final int reqH = Math.max(1920, targetH);
            final int myGen = wallpaperGen;
            try {
                a.artwork.execute(
                        () -> {
                            Bitmap decoded = null;
                            try {
                                String path = f.getAbsolutePath();
                                BitmapFactory.Options bounds = new BitmapFactory.Options();
                                bounds.inJustDecodeBounds = true;
                                BitmapFactory.decodeFile(path, bounds);
                                int sample = 1;
                                if (bounds.outWidth > reqW || bounds.outHeight > reqH) {
                                    int halfW = bounds.outWidth / 2;
                                    int halfH = bounds.outHeight / 2;
                                    while ((halfW / sample) >= reqW && (halfH / sample) >= reqH) {
                                        sample *= 2;
                                    }
                                }
                                BitmapFactory.Options opts = new BitmapFactory.Options();
                                opts.inSampleSize = sample;
                                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                                decoded = BitmapFactory.decodeFile(path, opts);
                            } catch (Throwable ignored) {
                            }
                            final Bitmap ready = decoded;
                            if (ready != null) {
                                a.ui.post(
                                        () -> {
                                            if (myGen != wallpaperGen
                                                    || a.isTerminating()
                                                    || !UiCompat.isAttached(AmbientCanvasView.this)
                                                    || !a.prefs.getBoolean(
                                                            Prefs.WALLPAPER_ENABLED, false)) {
                                                return;
                                            }
                                            wallpaper = ready;
                                            invalidate();
                                        });
                            }
                        });
            } catch (Throwable ignored) {
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            MobileTheme.Palette p = MobileTheme.of(a);
            boolean wallpaperEnabled = a.prefs.getBoolean(Prefs.WALLPAPER_ENABLED, false);
            if (!wallpaperEnabled) {
                if (wallpaper != null || wallpaperChecked) {
                    wallpaperGen++;
                    wallpaper = null;
                    wallpaperChecked = false;
                }
            } else {
                ensureWallpaper(w, h);
            }
            if (wallpaperEnabled && wallpaper != null && !wallpaper.isRecycled()) {
                dstRect.set(0, 0, w, h);
                canvas.drawBitmap(wallpaper, null, dstRect, paint);
                int dim = Prefs.clampWallpaperDim(a.prefs.getInt(Prefs.WALLPAPER_DIM, 65));
                int alpha = Math.round(255 * (dim / 100f));
                int veilBase = p.isDark ? 0x0A0B0E : 0xF3F5F9;
                canvas.drawColor(MobileTheme.withAlpha(veilBase, alpha));
                return;
            }

            canvas.drawColor(p.bgCanvas);

            if (a.mobilePrefs().getBoolean(Prefs.COVER_AMBIENT, true)) {
                int glowAlpha = p.isDark ? 0x34 : 0x1A;
                int glow = MobileTheme.withAlpha(dynamicTint, glowAlpha);
                if (cachedGlowShader == null
                        || cachedGlowW != w
                        || cachedGlowH != h
                        || cachedGlowColor != glow) {
                    cachedGlowW = w;
                    cachedGlowH = h;
                    cachedGlowColor = glow;
                    cachedGlowShader =
                            new RadialGradient(
                                    w * 0.5f,
                                    h * 0.08f,
                                    Math.max(w, h) * 0.65f,
                                    new int[] {glow, Color.TRANSPARENT},
                                    null,
                                    Shader.TileMode.CLAMP);
                }
                paint.setShader(cachedGlowShader);
                canvas.drawRect(0, 0, w, h, paint);
                paint.setShader(null);
            }
        }
    }
}
