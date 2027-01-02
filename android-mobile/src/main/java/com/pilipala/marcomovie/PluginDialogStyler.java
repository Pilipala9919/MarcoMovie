package com.pilipala.marcomovie;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.Checkable;
import android.widget.CheckedTextView;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RelativeLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TableLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Runtime Mobile Day/Night & TV Liquid Glass theme and zero-overflow layout normalizer for
 * third-party spider / ConfigCenter dialogs (e.g. {@code 🍼 | 设置 | 中心}, Pan.java {@code LoginShow},
 * Wex/AiWex/OK/PG config panels, QR scan dialogs, Cookie prompts, and switch/input modals).
 *
 * <p>Key guarantees:
 *
 * <ul>
 *   <li>Handles AOSP {@code AlertDialogLayout.tryOnMeasure()} padding bug so dialog action buttons
 *       and trailing badges are never shifted right or clipped off the card border.
 *   <li>Preserves fixed-size decorative dots, leading icon boxes, chevrons ({@code >}), and toggle
 *       widgets ({@code Switch}, {@code CheckBox}, {@code RadioButton}) so they are never stretched
 *       into giant ovals/bars or overwritten into broken capsule buttons.
 *   <li>Adapts Day/Night text contrast safely against both white light sheets and dark sheets while
 *       preserving semantic accent colors and badges with their own opaque fill.
 *   <li>Preserves anchored dropdown {@code PopupWindow}s (such as {@code Spinner} menus) without
 *       hijacking them into modal bottom sheets.
 * </ul>
 */
final class PluginDialogStyler {
    private static volatile Handler mainHandler;

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            synchronized (PluginDialogStyler.class) {
                h = mainHandler;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    mainHandler = h;
                }
            }
        }
        return h;
    }

    private static final Set<View> STYLED_DECORS =
            Collections.synchronizedSet(
                    Collections.newSetFromMap(new WeakHashMap<View, Boolean>()));
    private static final Set<View> STYLED_CARD_ROOTS =
            Collections.newSetFromMap(new WeakHashMap<View, Boolean>());
    private static final Set<View> STYLED_DRIVE_ROWS =
            Collections.newSetFromMap(new WeakHashMap<View, Boolean>());
    private static final Set<View> STYLED_BUTTON_ROWS =
            Collections.newSetFromMap(new WeakHashMap<View, Boolean>());
    private static final Set<View> STYLED_LIST_VIEWS =
            Collections.newSetFromMap(new WeakHashMap<View, Boolean>());
    private static final Set<View> STYLED_LIST_ITEMS =
            Collections.newSetFromMap(new WeakHashMap<View, Boolean>());
    private static final Set<View> AUTO_FORWARDED_DECORS =
            Collections.newSetFromMap(new WeakHashMap<View, Boolean>());
    private static final WeakHashMap<View, Long> AUTO_FORWARDED_AT_MS = new WeakHashMap<>();
    private static final int[] WATCH_DELAYS_MS = {
        0, 40, 100, 180, 300, 480, 750, 1100, 1600, 2200, 3000, 4200, 5600, 7500
    };
    private static final long DIRECT_DRIVE_FORWARD_TTL_MS = 10000L;
    private static final long FORWARD_DISMISS_GRACE_MS = 2600L;
    private static final long DEFAULT_INTERACTIVE_PLUGIN_UI_LEASE_MS = 25000L;
    private static volatile boolean continuousMonitorScheduled;
    private static volatile long interactivePluginUiAllowedUntilUptimeMs;
    private static volatile long lastSuppressedDialogLogAtUptimeMs;

    private static volatile String pendingForwardDriveKey;
    private static volatile boolean pendingForwardToggleEnable;
    private static volatile long pendingForwardExpiresAtMs;
    private static WeakReference<View> pendingDismissIntermediateDecor;

    /** Pure-JVM horizontal row layout mode classification. */
    static final int ROW_MODE_GENERIC = 0;

    static final int ROW_MODE_OPTION_LABEL_HINT = 1;
    static final int ROW_MODE_STATUS_LIST_WITH_CHEVRON = 2;
    static final int ROW_MODE_LEADING_ICON_HEADER = 3;
    static final int ROW_MODE_TWO_COL_TRAILING_CONTROL = 4;

    private PluginDialogStyler() {}

    static void allowInteractivePluginUi() {
        allowInteractivePluginUi(DEFAULT_INTERACTIVE_PLUGIN_UI_LEASE_MS);
    }

    static void allowInteractivePluginUi(long durationMs) {
        long now = SystemClock.uptimeMillis();
        long until = now + Math.max(1000L, durationMs);
        if (until > interactivePluginUiAllowedUntilUptimeMs) {
            interactivePluginUiAllowedUntilUptimeMs = until;
        }
    }

    static void clearInteractivePluginUiLease() {
        interactivePluginUiAllowedUntilUptimeMs = 0L;
    }

    static void clearInteractivePluginUiLeaseIfNoVisibleDialog(MainActivity a) {
        if (hasVisibleApprovedStyledDecor()) {
            return;
        }
        clearInteractivePluginUiLease();
        clearDirectDriveForward();
    }

    private static boolean hasVisibleApprovedStyledDecor() {
        try {
            synchronized (STYLED_DECORS) {
                for (View decor : STYLED_DECORS) {
                    if (decor != null
                            && decor.isAttachedToWindow()
                            && decor.getVisibility() == View.VISIBLE
                            && decor.getAlpha() > 0.05f) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static boolean isInteractivePluginUiAllowedNow(
            long nowUptimeMs,
            long leaseUntilUptimeMs,
            boolean hasPendingForward,
            boolean onForegroundConfigSite,
            int backgroundRaceDepth) {
        if (leaseUntilUptimeMs > 0L && nowUptimeMs <= leaseUntilUptimeMs) {
            return true;
        }
        if (hasPendingForward) {
            return true;
        }
        return onForegroundConfigSite && backgroundRaceDepth <= 0;
    }

    static boolean isInteractivePluginUiAllowed(MainActivity a) {
        try {
            if (hasVisibleApprovedStyledDecor()) {
                allowInteractivePluginUi(12000L);
                return true;
            }
            long now = SystemClock.uptimeMillis();
            boolean hasForward = pendingForwardDriveKey != null && now <= pendingForwardExpiresAtMs;
            boolean onConfigSite = isViewingConfigSiteOnHome(a);
            int raceDepth = a != null ? a.backgroundRaceDepth.get() : 0;
            return isInteractivePluginUiAllowedNow(
                    now,
                    interactivePluginUiAllowedUntilUptimeMs,
                    hasForward,
                    onConfigSite,
                    raceDepth);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isViewingConfigSiteOnHome(MainActivity a) {
        if (a == null || a.isTerminating()) {
            return false;
        }
        try {
            final MainActivity.Screen cur = a.current;
            final Cms.Config cfg = a.config;
            final android.content.SharedPreferences sp = a.prefs;
            if (cur == null || !cur.home || cfg == null || sp == null) {
                return false;
            }
            List<Cms.Site> sites = cfg.sites;
            if (sites == null) return false;
            if (a.mobileShell != null && MobileRootShell.activeTab != MobileRootShell.TAB_HOME) {
                return false;
            }
            if (a.lastBackgroundRaceEndedAtMs > 0L
                    && System.currentTimeMillis() - a.lastBackgroundRaceEndedAtMs <= 1200L) {
                return false;
            }
            String selKey = sp.getString(Prefs.SELECTED_SITE, "");
            if (selKey == null || selKey.isEmpty()) return false;
            for (int i = 0, n = sites.size(); i < n; i++) {
                Cms.Site s = sites.get(i);
                if (s != null && selKey.equals(s.key)) {
                    return SourceController.isConfigOrNetdiskSite(s);
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static void armDirectDriveForward(
            final MainActivity a, final String driveKey, final boolean toggleEnableOnly) {
        if (driveKey == null || driveKey.trim().isEmpty()) {
            clearDirectDriveForward();
            return;
        }
        allowInteractivePluginUi(DEFAULT_INTERACTIVE_PLUGIN_UI_LEASE_MS);
        pendingForwardToggleEnable = toggleEnableOnly;
        pendingForwardExpiresAtMs = SystemClock.uptimeMillis() + DIRECT_DRIVE_FORWARD_TTL_MS;
        pendingForwardDriveKey = driveKey.trim().toLowerCase(Locale.ROOT);
        watch(a);
    }

    static void clearDirectDriveForward() {
        pendingForwardDriveKey = null;
        pendingForwardExpiresAtMs = 0L;
        pendingForwardToggleEnable = false;
    }

    static boolean shouldExpandToMatchParent(boolean inHScroll, boolean inHorizontalLinearLayout) {
        return !inHScroll && !inHorizontalLinearLayout;
    }

    static boolean isAlertDialogParentPanel(View v, String resName) {
        if (v == null) return false;
        return isAlertDialogParentPanelName(v.getClass().getName(), resName);
    }

    static boolean isAlertDialogParentPanelName(String className, String resName) {
        if ("parentPanel".equals(resName)) return true;
        return className != null && className.contains("AlertDialogLayout");
    }

    static boolean isAlertButtonBarContainer(View v) {
        if (v == null) return false;
        String cls = v.getClass().getName();
        if (cls != null && cls.contains("ButtonBarLayout")) return true;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                int id = vg.getChildAt(i).getId();
                if (id == android.R.id.button1
                        || id == android.R.id.button2
                        || id == android.R.id.button3) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean isValidFrameworkOrAppResourceId(int id) {
        return id != View.NO_ID && (id >>> 24) != 0;
    }

    static int resolveOptionTitleMaxWidth(int maxInnerW, int minTitlePx) {
        return Math.max(minTitlePx, (Math.max(1, maxInnerW) * 48) / 100);
    }

    static boolean isChevronLabel(String text) {
        if (text == null) return false;
        String t = text.trim();
        return ">".equals(t)
                || "›".equals(t)
                || "»".equals(t)
                || "→".equals(t)
                || "▶".equals(t)
                || "▸".equals(t)
                || "❯".equals(t)
                || "＞".equals(t);
    }

    static boolean isPluginToggleClassName(String className) {
        if (className == null || className.isEmpty()) return false;
        return className.contains("Switch")
                || className.contains("Toggle")
                || className.contains("CheckBox")
                || className.contains("RadioButton");
    }

    static boolean isPluginToggleWidget(View v) {
        if (v == null) return false;
        return v instanceof CompoundButton
                || v instanceof CheckedTextView
                || v instanceof Checkable
                || isPluginToggleClassName(v.getClass().getName());
    }

    static boolean isGenericToggleLabel(String text) {
        if (text == null) return false;
        String t = text.trim();
        return "开启".equals(t)
                || "关闭".equals(t)
                || "已开启".equals(t)
                || "已关闭".equals(t)
                || "启用".equals(t)
                || "停用".equals(t)
                || "启用中".equals(t)
                || "已启用".equals(t)
                || "未启用".equals(t)
                || "已停用".equals(t)
                || "ON".equalsIgnoreCase(t)
                || "OFF".equalsIgnoreCase(t)
                || "开".equals(t)
                || "关".equals(t);
    }

    static boolean isDriveLoginBadgeLabel(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String t = text.trim();
        if (t.length() > 12 || detectDriveKeyFromLabel(t) != null) return false;
        return "未登录".equals(t)
                || "已登录".equals(t)
                || "未配置".equals(t)
                || "已配置".equals(t)
                || "未绑定".equals(t)
                || "已绑定".equals(t)
                || "点击登录".equals(t)
                || "去登录".equals(t)
                || "登录".equals(t)
                || "注销".equals(t)
                || "解绑".equals(t);
    }

    static boolean isLabelWithTrailingHintRow(
            int childCount,
            boolean firstIsDecorativeIconOrDot,
            boolean titleIsPlainText,
            boolean hintIsPlainText,
            boolean hintIsToggleOrBadge) {
        if (hintIsToggleOrBadge || !titleIsPlainText || !hintIsPlainText) return false;
        return (childCount == 3 && firstIsDecorativeIconOrDot) || childCount == 2;
    }

    static boolean isStatusListRowWithChevron(
            int childCount,
            boolean firstIsDecorativeIconOrDot,
            boolean titleIsPlainText,
            boolean statusIsPlainText,
            boolean lastIsChevron) {
        if (!titleIsPlainText || !statusIsPlainText || !lastIsChevron) return false;
        return (childCount == 4 && firstIsDecorativeIconOrDot) || childCount == 3;
    }

    static boolean shouldPreserveFixedRowChildWidth(
            boolean isImageView,
            boolean isButtonOrInput,
            boolean isTextView,
            boolean isViewGroup,
            int lpWidthPx,
            int maxFixedBadgePx) {
        if (isImageView) return true;
        // Never stretch plain decorative Views (colored dots, accent bars, dividers) inside rows!
        if (!isTextView && !isViewGroup) return true;
        if (!isButtonOrInput && lpWidthPx > 0 && lpWidthPx <= maxFixedBadgePx) return true;
        return false;
    }

    static boolean shouldPreserveRowWidgetWidth(View c, int lpWidthPx, int maxFixedBadgePx) {
        if (c == null) return false;
        if (isPluginToggleWidget(c) || c instanceof Spinner || c instanceof SeekBar) return true;
        if (c instanceof TextView && !(c instanceof EditText)) {
            String t = textOf((TextView) c);
            if (isChevronLabel(t)
                    || isGenericToggleLabel(t)
                    || isDriveStatusToggleLabel(t)
                    || isDriveLoginBadgeLabel(t)) {
                return true;
            }
        }
        boolean isBtnOrInput =
                (c instanceof Button && !isPluginToggleWidget(c)) || c instanceof EditText;
        return shouldPreserveFixedRowChildWidth(
                c instanceof ImageView,
                isBtnOrInput,
                c instanceof TextView,
                c instanceof ViewGroup,
                lpWidthPx,
                maxFixedBadgePx);
    }

    static boolean shouldPreserveFixedViewGroupBox(
            int lpWidthPx, int lpHeightPx, int maxFixedBoxPx, boolean isFrameworkPanel) {
        if (isFrameworkPanel) return false;
        return lpWidthPx > 0
                && lpWidthPx <= maxFixedBoxPx
                && (lpHeightPx <= 0 || lpHeightPx <= maxFixedBoxPx * 2);
    }

    static boolean preserveSourcePopup(String decorClass, int width, int height) {
        return decorClass != null
                && decorClass.contains("PopupWindow$")
                && width != ViewGroup.LayoutParams.MATCH_PARENT
                && height != ViewGroup.LayoutParams.MATCH_PARENT;
    }

    /**
     * Pure-JVM Day/Night contrast resolver so text inherited from dark {@code
     * MarcoAlertDialogTheme} never renders white-on-white in Light mode, and hardcoded dark text
     * never renders black-on-obsidian in Dark mode, while keeping vivid semantic accent colors
     * (green/blue/red/orange) and text on opaque colored badges intact.
     */
    static int resolveAdaptiveTextColor(
            int curColor,
            boolean hasOpaqueColoredBg,
            boolean isDarkSurface,
            boolean isChevron,
            int primaryColor,
            int secondaryColor,
            int tertiaryColor) {
        if (isChevron) return tertiaryColor;
        if (hasOpaqueColoredBg) return curColor;
        int alpha = (curColor >>> 24) & 0xFF;
        if (alpha < 40) return primaryColor;
        int r = (curColor >>> 16) & 0xFF;
        int g = (curColor >>> 8) & 0xFF;
        int b = curColor & 0xFF;
        int maxC = Math.max(r, Math.max(g, b));
        int minC = Math.min(r, Math.min(g, b));
        int chroma = maxC - minC;
        float lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f;

        // Preserve intentional chromatic accent colors (green logged-in, blue link, red warning,
        // orange highlight) unless unreadable on the target surface.
        if (chroma >= 46) {
            if (!isDarkSurface && lum > 0.80f) {
                // Very bright pastel accent on white sheet -> deepen for legibility
                return Color.argb(
                        255,
                        Math.max(0, (int) (r * 0.62f)),
                        Math.max(0, (int) (g * 0.62f)),
                        Math.max(0, (int) (b * 0.62f)));
            }
            if (isDarkSurface && lum < 0.24f) {
                return Color.argb(
                        255, Math.min(255, r + 90), Math.min(255, g + 90), Math.min(255, b + 90));
            }
            return curColor;
        }

        // Achromatic / grayscale text: enforce high contrast on the sheet surface.
        if (!isDarkSurface) {
            // Light sheet: white / very light gray (e.g. inherited #F3F5F9) -> dark ink
            if (lum > 0.72f) return primaryColor;
            if (lum > 0.54f) return secondaryColor;
            return curColor;
        } else {
            // Dark sheet: black / dark gray -> light ink
            if (lum < 0.34f) return primaryColor;
            if (lum < 0.52f) return secondaryColor;
            return curColor;
        }
    }

    static String detectDriveKeyFromLabel(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        String raw = text.trim();
        String upper = raw.toUpperCase(Locale.ROOT);
        if (BiliPlayback.label(raw)) return "bili";
        if (raw.contains("夸父")
                || raw.contains("夸夸")
                || raw.contains("夸克")
                || upper.contains("QUARK")) {
            return "quark";
        }
        if ((raw.contains("优汐") || upper.contains("UC"))
                && (upper.contains("UCTOKEN")
                        || upper.contains("UC_TOKEN")
                        || upper.contains("UCTV")
                        || upper.contains("UC_TV")
                        || upper.contains("TV")
                        || upper.contains("TOKEN")
                        || raw.contains("双端")
                        || raw.contains("加速")
                        || raw.contains("②")
                        || raw.contains("第2次"))) {
            return "uc_tv";
        }
        if (raw.contains("优汐") || upper.contains("UC")) return "uc";
        if (raw.contains("嘟嘟")
                || raw.contains("摆渡")
                || raw.contains("百度")
                || upper.contains("BAIDU")) {
            return "baidu";
        }
        if (raw.contains("阿狸") || raw.contains("阿里") || upper.contains("ALI")) return "ali";
        if (raw.contains("115")) return "115";
        if (raw.contains("天翼") || raw.contains("天意") || raw.contains("189")) return "189";
        if (raw.contains("移动")
                || raw.contains("和彩")
                || raw.contains("逸动")
                || raw.contains("139")
                || upper.contains("YDYUN")
                || upper.contains("YUN139")) {
            return "139";
        }
        if (raw.contains("123")) return "123";
        if (raw.contains("迅雷")
                || raw.contains("迅蕾")
                || upper.contains("THUNDER")
                || upper.contains("XUNLEI")) {
            return "thunder";
        }
        if (raw.contains("光鸭") || raw.contains("光雅") || upper.contains("GUANGYA")) {
            return "guangya";
        }
        if (raw.contains("派克") || upper.contains("PIKPAK")) {
            return "pikpak";
        }
        return null;
    }

    static boolean isDriveStatusToggleLabel(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String t = text.trim();
        return t.contains("启用中")
                || t.contains("已启用")
                || t.contains("未启用")
                || t.contains("已停用")
                || t.contains("停用")
                || "开启".equals(t)
                || "关闭".equals(t);
    }

    static boolean isDirectDriveLoginTarget(String targetDriveKey, String buttonText) {
        if (targetDriveKey == null || targetDriveKey.trim().isEmpty()) return false;
        String detected = detectDriveKeyFromLabel(buttonText);
        return targetDriveKey.trim().equalsIgnoreCase(detected)
                && !("bili".equals(detected) && BiliPlayback.removesAccount(buttonText))
                && !isDriveStatusToggleLabel(buttonText);
    }

    static void watch(final MainActivity a) {
        if (a == null || a.isTerminating()) return;
        for (int delay : WATCH_DELAYS_MS) {
            mainHandler()
                    .postDelayed(
                            () -> {
                                if (!a.isTerminating()) {
                                    scanAndStyleWindows(a);
                                }
                            },
                            delay);
        }
        scheduleContinuousMonitor(a);
    }

    private static void scheduleContinuousMonitor(final MainActivity a) {
        if (a == null || a.isTerminating() || continuousMonitorScheduled) return;
        continuousMonitorScheduled = true;
        final long deadline = SystemClock.uptimeMillis() + 60000L;
        final Runnable ticker =
                new Runnable() {
                    @Override
                    public void run() {
                        if (a.isTerminating()
                                || (SystemClock.uptimeMillis() > deadline
                                        && !hasVisibleApprovedStyledDecor())) {
                            continuousMonitorScheduled = false;
                            return;
                        }
                        boolean anyPlugin = scanAndStyleWindows(a);
                        if (anyPlugin) {
                            mainHandler().postDelayed(this, 420);
                        } else {
                            continuousMonitorScheduled = false;
                        }
                    }
                };
        mainHandler().postDelayed(ticker, 500);
    }

    static boolean hasVisiblePluginDialog(MainActivity a) {
        if (a == null || a.isTerminating()) return false;
        try {
            View activityDecor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
            for (View root : getGlobalWindowViews()) {
                if (root == null || root == activityDecor || !(root instanceof ViewGroup)) continue;
                if (!root.isAttachedToWindow()) continue;
                if (root.getVisibility() != View.VISIBLE || root.getAlpha() <= 0.05f) continue;
                if (AUTO_FORWARDED_DECORS.contains(root)) continue;
                if (isAppOwnedWindow(root)) continue;
                if (!belongsToApp(root.getContext(), a)) continue;
                ViewGroup.LayoutParams rawLp = root.getLayoutParams();
                if (rawLp instanceof WindowManager.LayoutParams) {
                    WindowManager.LayoutParams wlp = (WindowManager.LayoutParams) rawLp;
                    if (wlp.type == WindowManager.LayoutParams.TYPE_TOAST) continue;
                    if ((wlp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) continue;
                }
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static boolean scanAndStyleWindows(final MainActivity a) {
        if (a == null || a.isTerminating()) return false;
        try {
            if (pendingForwardDriveKey != null
                    && SystemClock.uptimeMillis() > pendingForwardExpiresAtMs) {
                clearDirectDriveForward();
            }
            final boolean allowPluginUi = isInteractivePluginUiAllowed(a);
            View activityDecor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
            List<View> views = getGlobalWindowViews();
            List<ViewGroup> pluginDecors = new ArrayList<>();
            List<ViewGroup> pluginContents = new ArrayList<>();
            for (View root : views) {
                if (root == null || root == activityDecor || !(root instanceof ViewGroup)) continue;
                if (isAppOwnedWindow(root)) continue;
                Context ctx = root.getContext();
                if (!belongsToApp(ctx, a)) continue;
                ViewGroup.LayoutParams rawLp = root.getLayoutParams();
                if (rawLp instanceof WindowManager.LayoutParams) {
                    WindowManager.LayoutParams wlp = (WindowManager.LayoutParams) rawLp;
                    if (wlp.type == WindowManager.LayoutParams.TYPE_TOAST) {
                        if (!allowPluginUi) {
                            root.setAlpha(0f);
                            root.setVisibility(View.GONE);
                        }
                        continue;
                    }
                    if ((wlp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) continue;
                }
                View content = root.findViewById(android.R.id.content);
                if (!(content instanceof ViewGroup) || ((ViewGroup) content).getChildCount() == 0) {
                    if (rawLp instanceof WindowManager.LayoutParams) {
                        int type = ((WindowManager.LayoutParams) rawLp).type;
                        boolean isSubPanel =
                                type == WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
                                        || type
                                                == WindowManager.LayoutParams
                                                        .TYPE_APPLICATION_SUB_PANEL
                                        || type
                                                == WindowManager.LayoutParams
                                                        .TYPE_APPLICATION_ATTACHED_DIALOG
                                        || type == WindowManager.LayoutParams.TYPE_APPLICATION;
                        if (isSubPanel
                                && (containsQrImageView(a, root)
                                        || hasInteractiveOrTextPluginContent(root))) {
                            content = unwrapPopupContentRoot((ViewGroup) root);
                        } else {
                            continue;
                        }
                    } else {
                        continue;
                    }
                }
                pluginDecors.add((ViewGroup) root);
                pluginContents.add((ViewGroup) content);
            }

            boolean hasNonForwardedPluginDialog = false;
            for (ViewGroup decor : pluginDecors) {
                if (!AUTO_FORWARDED_DECORS.contains(decor)) {
                    hasNonForwardedPluginDialog = true;
                    break;
                }
            }

            long now = SystemClock.uptimeMillis();
            if (!allowPluginUi) {
                boolean dismissedAny = false;
                for (int i = 0; i < pluginDecors.size(); i++) {
                    ViewGroup decor = pluginDecors.get(i);
                    if (STYLED_DECORS.contains(decor)) continue;
                    ViewGroup content = pluginContents.get(i);
                    boolean hasQr = containsQrImageView(a, content);
                    if (!hasQr && shouldPreserveBoundedPopup(decor)) continue;
                    decor.setAlpha(0f);
                    decor.setVisibility(View.GONE);
                    dismissPluginDecor(decor, content);
                    dismissedAny = true;
                }
                if (dismissedAny && now - lastSuppressedDialogLogAtUptimeMs > 3000L) {
                    lastSuppressedDialogLogAtUptimeMs = now;
                    AppLog.i("PluginGuard", "suppressed unsolicited background plugin dialog");
                }
                return false;
            }
            for (int i = 0; i < pluginDecors.size(); i++) {
                ViewGroup decor = pluginDecors.get(i);
                ViewGroup content = pluginContents.get(i);
                if (AUTO_FORWARDED_DECORS.contains(decor)) {
                    decor.setAlpha(0f);
                    Long forwardedAt = AUTO_FORWARDED_AT_MS.get(decor);
                    boolean graceExpired =
                            forwardedAt == null || (now - forwardedAt) >= FORWARD_DISMISS_GRACE_MS;
                    if (!hasNonForwardedPluginDialog
                            && graceExpired
                            && decor.isAttachedToWindow()) {
                        dismissPluginDecor(decor, content);
                    }
                    continue;
                }
                boolean hasQr = containsQrImageView(a, content);
                // Preserve anchored dropdown menus (e.g. Spinner PopupWindows) untouched!
                if (!hasQr && shouldPreserveBoundedPopup(decor)) continue;
                if (hasQr) {
                    clearDirectDriveForward();
                    decor.setAlpha(1f);
                    stylePluginDecor(a, decor, content);
                    continue;
                }
                if (tryAutoForwardDriveDialog(a, decor, content)) {
                    continue;
                }
                decor.setAlpha(1f);
                stylePluginDecor(a, decor, content);
            }
            return !pluginDecors.isEmpty();
        } catch (Throwable t) {
            AppLog.w("PluginDialogStyler", "scanAndStyleWindows skipped", t);
            return false;
        }
    }

    private static boolean shouldPreserveBoundedPopup(ViewGroup decor) {
        ViewGroup.LayoutParams lp = decor.getLayoutParams();
        return lp != null && preserveSourcePopup(decor.getClass().getName(), lp.width, lp.height);
    }

    private static boolean hasInteractiveOrTextPluginContent(View v) {
        if (v == null) return false;
        return hasAnyText(v, 0) || containsClickableOrList(v, 0);
    }

    private static boolean hasAnyText(View v, int depth) {
        if (v == null || depth > 10) return false;
        if (v instanceof TextView && !textOf((TextView) v).isEmpty()) return true;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasAnyText(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    private static boolean containsClickableOrList(View v, int depth) {
        if (v == null || depth > 10) return false;
        if (v instanceof Button || v instanceof ListView || v instanceof EditText) return true;
        if (v.hasOnClickListeners()) return true;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsClickableOrList(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    private static ViewGroup unwrapPopupContentRoot(ViewGroup root) {
        ViewGroup cur = root;
        for (int i = 0; i < 4 && cur != null && cur.getChildCount() == 1; i++) {
            View only = cur.getChildAt(0);
            if (!(only instanceof ViewGroup)) break;
            if (only.getClass().getName().contains("PopupWindow$")) {
                cur = (ViewGroup) only;
            } else {
                break;
            }
        }
        return cur;
    }

    private static boolean containsQrImageView(MainActivity a, View v) {
        if (v == null) return false;
        if (v instanceof ImageView) {
            ImageView iv = (ImageView) v;
            String resName = resourceEntryName(iv);
            if (!"icon".equals(resName) && iv.getId() != android.R.id.icon) {
                ViewGroup.LayoutParams lp = iv.getLayoutParams();
                int w = lp != null && lp.width > 0 ? lp.width : iv.getMeasuredWidth();
                int h = lp != null && lp.height > 0 ? lp.height : iv.getMeasuredHeight();
                Drawable d = iv.getDrawable();
                int iw = d != null ? d.getIntrinsicWidth() : 0;
                int ih = d != null ? d.getIntrinsicHeight() : 0;
                boolean likelyQr =
                        (w >= a.dp(105) && h >= a.dp(105))
                                || (iw >= 130 && ih >= 130 && Math.abs(iw - ih) <= 36);
                if (likelyQr) return true;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsQrImageView(a, vg.getChildAt(i))) return true;
            }
        }
        return false;
    }

    private static boolean tryAutoForwardDriveDialog(
            final MainActivity a, final ViewGroup decor, final ViewGroup content) {
        List<LinearLayout> driveRows = new ArrayList<>();
        collectSpiderDriveRows(content, driveRows, 0);
        if (driveRows.size() < 2) {
            return false;
        }
        // Always harvest live login & enabled statuses for Level-1 AccountPanel.
        for (LinearLayout row : driveRows) {
            harvestDriveRowStatus(a, row);
        }
        final String targetKey = pendingForwardDriveKey;
        if (targetKey == null) {
            return false;
        }
        final boolean toggleOnly = pendingForwardToggleEnable;
        final View targetBtn = findDriveActionView(driveRows, targetKey, toggleOnly);
        clearDirectDriveForward();
        if (targetBtn == null) {
            a.toast("当前片源未提供该网盘的快捷扫码入口，请在列表中选择");
            return false;
        }
        AUTO_FORWARDED_DECORS.add(decor);
        AUTO_FORWARDED_AT_MS.put(decor, SystemClock.uptimeMillis());
        pendingDismissIntermediateDecor = new WeakReference<>(decor);
        decor.setAlpha(0f);
        if (Build.VERSION.SDK_INT >= 18) {
            decor.getViewTreeObserver()
                    .addOnWindowFocusChangeListener(
                            hasFocus -> {
                                if (hasFocus && AUTO_FORWARDED_DECORS.contains(decor)) {
                                    decor.setAlpha(0f);
                                    mainHandler().post(() -> dismissPluginDecor(decor, content));
                                }
                            });
        }
        mainHandler()
                .post(
                        () -> {
                            try {
                                if (!decor.isAttachedToWindow()) return;
                                targetBtn.performClick();
                                if (toggleOnly) {
                                    mainHandler()
                                            .postDelayed(
                                                    () -> {
                                                        try {
                                                            List<LinearLayout> refreshed =
                                                                    new ArrayList<>();
                                                            collectSpiderDriveRows(
                                                                    content, refreshed, 0);
                                                            for (LinearLayout row : refreshed) {
                                                                harvestDriveRowStatus(a, row);
                                                            }
                                                            a.toast("已切换网盘启用状态");
                                                            dismissPluginDecor(decor, content);
                                                        } catch (Throwable ignored) {
                                                        }
                                                    },
                                                    260);
                                } else {
                                    watch(a);
                                }
                            } catch (Throwable t) {
                                AUTO_FORWARDED_DECORS.remove(decor);
                                AUTO_FORWARDED_AT_MS.remove(decor);
                                decor.setAlpha(1f);
                                stylePluginDecor(a, decor, content);
                            }
                        });
        return true;
    }

    private static void collectSpiderDriveRows(View v, List<LinearLayout> out, int depth) {
        if (v == null || depth > 14) return;
        if (v instanceof LinearLayout && isSpiderDriveRow((LinearLayout) v)) {
            out.add((LinearLayout) v);
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectSpiderDriveRows(vg.getChildAt(i), out, depth + 1);
            }
        }
    }

    private static void harvestDriveRowStatus(MainActivity a, LinearLayout row) {
        TextView accountView = null;
        TextView statusView = null;
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            if (!(child instanceof TextView)) continue;
            String label = textOf((TextView) child);
            if (isChevronLabel(label)) continue;
            if (isDriveStatusToggleLabel(label) || isDriveLoginBadgeLabel(label)) {
                if (statusView == null) statusView = (TextView) child;
            } else if (detectDriveKeyFromLabel(label) != null || accountView == null) {
                accountView = (TextView) child;
            }
        }
        if (accountView != null) {
            AccountPanel.recordObservedSpiderRow(
                    a, textOf(accountView), statusView == null ? "" : textOf(statusView));
        }
    }

    private static View findDriveActionView(
            List<LinearLayout> driveRows, String targetDriveKey, boolean toggleOnly) {
        for (LinearLayout row : driveRows) {
            View accountBtn = null;
            View statusBtn = null;
            boolean rowMatchesDrive = false;
            for (int i = 0; i < row.getChildCount(); i++) {
                View child = row.getChildAt(i);
                if (!(child instanceof TextView)) continue;
                String label = textOf((TextView) child);
                if (isDirectDriveLoginTarget(targetDriveKey, label)) {
                    rowMatchesDrive = true;
                    accountBtn = child;
                } else if (isDriveStatusToggleLabel(label)) {
                    statusBtn = child;
                }
            }
            if (rowMatchesDrive) {
                if (toggleOnly) {
                    return statusBtn != null ? statusBtn : accountBtn;
                }
                if (accountBtn != null
                        && !accountBtn.hasOnClickListeners()
                        && (row.hasOnClickListeners() || row.isClickable())) {
                    return row;
                }
                return accountBtn;
            }
        }
        return null;
    }

    private static void dismissPluginDecor(ViewGroup decor, ViewGroup content) {
        if (decor == null || !decor.isAttachedToWindow()) return;
        try {
            if (tryDismissOwningDialog(decor)) {
                return;
            }
            if (tryDismissEnclosingPopupWindow(decor)) {
                return;
            }
            View cancel = findDismissButton(content, 0);
            if (cancel != null && cancel.isClickable()) {
                cancel.performClick();
                return;
            }
            KeyEvent down = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK);
            KeyEvent up = new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK);
            decor.dispatchKeyEvent(down);
            decor.dispatchKeyEvent(up);
        } catch (Throwable ignored) {
        }
    }

    private static boolean tryDismissOwningDialog(ViewGroup decor) {
        if (decor == null) return false;
        for (Class<?> cls = decor.getClass();
                cls != null && cls != Object.class;
                cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                try {
                    if (!android.view.Window.class.isAssignableFrom(f.getType())) continue;
                    f.setAccessible(true);
                    Object winObj = f.get(decor);
                    if (winObj instanceof android.view.Window) {
                        android.view.Window.Callback cb =
                                ((android.view.Window) winObj).getCallback();
                        if (cb instanceof android.app.Dialog) {
                            ((android.app.Dialog) cb).dismiss();
                            return true;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    private static boolean tryDismissEnclosingPopupWindow(ViewGroup decor) {
        if (decor == null || !decor.getClass().getName().contains("PopupWindow$")) {
            return false;
        }
        try {
            Field outerField = decor.getClass().getDeclaredField("this$0");
            outerField.setAccessible(true);
            Object popup = outerField.get(decor);
            if (popup instanceof android.widget.PopupWindow) {
                ((android.widget.PopupWindow) popup).dismiss();
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static View findDismissButton(View v, int depth) {
        if (v == null || depth > 12) return null;
        if (v instanceof TextView
                && !(v instanceof EditText)
                && !isPluginToggleWidget(v)
                && v.getVisibility() == View.VISIBLE) {
            int id = v.getId();
            String label = textOf((TextView) v);
            boolean interactive =
                    v instanceof Button || v.hasOnClickListeners() || v.isClickable();
            if (id == android.R.id.button2 || (interactive && isCancelLabel(label))) {
                return v;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findDismissButton(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean belongsToApp(Context ctx, MainActivity a) {
        if (ctx == null || a == null) return false;
        try {
            return a.getPackageName().equals(ctx.getPackageName());
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean isAppOwnedWindow(View decor) {
        if (decor == null) return false;
        Object tag = decor.getTag();
        if (isAppOwnedTagValue(tag)) {
            return true;
        }
        if (decor.getClass().getName().startsWith("com.pilipala.")) {
            return true;
        }
        return containsAppOwnedMarker(decor, 0);
    }

    static boolean isExemptTagForTest(Object tag) {
        return isAppOwnedTagValue(tag);
    }

    private static boolean isAppOwnedTagValue(Object tag) {
        return "app-dialog".equals(tag)
                || "source-picker".equals(tag)
                || "player-bubble".equals(tag)
                || "mobile-drawer".equals(tag)
                || MobileBottomSheet.DRAWER_TAG.equals(tag)
                || "detail-season-popover-bubble".equals(tag)
                || "mobile-speed-adjust-panel".equals(tag)
                || "account-panel".equals(tag)
                || "config-action-dialog".equals(tag);
    }

    private static boolean containsAppOwnedMarker(View v, int depth) {
        if (v == null || depth > 10) return false;
        if (isAppOwnedTagValue(v.getTag())) {
            return true;
        }
        String className = v.getClass().getName();
        if (className.startsWith("com.pilipala.")) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            int n = vg.getChildCount();
            for (int i = 0; i < n; i++) {
                if (containsAppOwnedMarker(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static List<View> getGlobalWindowViews() {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Method m =
                        Class.forName("android.view.inspector.WindowInspector")
                                .getMethod("getGlobalWindowViews");
                Object res = m.invoke(null);
                if (res instanceof List) {
                    return new ArrayList<>((List<View>) res);
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            Class<?> wmgClass = Class.forName("android.view.WindowManagerGlobal");
            Object wmg = wmgClass.getMethod("getInstance").invoke(null);
            Field viewsField = wmgClass.getDeclaredField("mViews");
            viewsField.setAccessible(true);
            Object raw = viewsField.get(wmg);
            if (raw instanceof List) {
                return new ArrayList<>((List<View>) raw);
            }
        } catch (Throwable ignored) {
        }
        return Collections.emptyList();
    }

    static int resolveDialogWidthPx(int winW, int marginH, int maxCap) {
        int safeWin = Math.max(240, winW);
        int bounded = safeWin - Math.max(0, marginH);
        return Math.max(200, Math.min(bounded, maxCap));
    }

    static int resolveMaxQrSizePx(int winH, int dpMin, int dpMax, boolean tv) {
        int ratio = Math.round(Math.max(1, winH) * (tv ? 0.27f : 0.30f));
        return Math.min(dpMax, Math.max(dpMin, ratio));
    }

    static void applyHorizontalMargins(
            ViewGroup.MarginLayoutParams mlp, int left, int top, int right, int bottom) {
        if (mlp == null) return;
        zeroRelativeMargins(mlp);
        mlp.setMargins(left, top, right, bottom);
        if (Build.VERSION.SDK_INT >= 17) {
            mlp.setMarginStart(left);
            mlp.setMarginEnd(right);
        }
    }

    private static void stylePluginDecor(
            final MainActivity a, final ViewGroup decor, final ViewGroup content) {
        try {
            final boolean firstPass = STYLED_DECORS.add(decor);
            DisplayMetrics dm = a.getResources().getDisplayMetrics();
            int winW = a.windowWidth() > 0 ? a.windowWidth() : dm.widthPixels;
            int winH = a.windowHeight() > 0 ? a.windowHeight() : dm.heightPixels;
            final boolean tv = a.isTvDevice();
            final int maxDialogWidth =
                    tv
                            ? resolveDialogWidthPx(winW, a.dp(88), a.dp(660))
                            : (a.isPortrait()
                                    ? resolveDialogWidthPx(winW, a.dp(16), a.dp(540))
                                    : resolveDialogWidthPx(winW, a.dp(32), a.dp(520)));

            decor.setBackground(new ColorDrawable(Color.TRANSPARENT));
            decor.setPadding(0, 0, 0, 0);
            decor.setMinimumWidth(0);
            decor.setMinimumHeight(0);
            adjustWindowLayoutParams(a, decor, maxDialogWidth, winH, false);

            if (firstPass) {
                final ViewTreeObserver.OnWindowFocusChangeListener focusListener =
                        Build.VERSION.SDK_INT >= 18
                                ? hasFocus -> {
                                    try {
                                        if (a.isTerminating()) return;
                                        if (!hasFocus) {
                                            allowInteractivePluginUi(12000L);
                                            watch(a);
                                        } else {
                                            styleHierarchyPass(
                                                    a, decor, content, maxDialogWidth, winH);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                }
                                : null;
                if (Build.VERSION.SDK_INT >= 18 && focusListener != null) {
                    decor.getViewTreeObserver().addOnWindowFocusChangeListener(focusListener);
                }
                decor.addOnAttachStateChangeListener(
                        new View.OnAttachStateChangeListener() {
                            @Override
                            public void onViewAttachedToWindow(View v) {}

                            @Override
                            public void onViewDetachedFromWindow(View v) {
                                v.removeOnAttachStateChangeListener(this);
                                STYLED_DECORS.remove(v);
                                if (Build.VERSION.SDK_INT >= 18 && focusListener != null) {
                                    try {
                                        v.getViewTreeObserver()
                                                .removeOnWindowFocusChangeListener(focusListener);
                                    } catch (Throwable ignored) {
                                    }
                                }
                                if (!a.isTerminating()) {
                                    allowInteractivePluginUi(12000L);
                                    watch(a);
                                }
                            }
                        });
                decor.getViewTreeObserver()
                        .addOnPreDrawListener(
                                new ViewTreeObserver.OnPreDrawListener() {
                                    private long lastPassUptimeMs = 0L;
                                    private int lastClampedH = -1;

                                    @Override
                                    public boolean onPreDraw() {
                                        try {
                                            if (!decor.isAttachedToWindow()) {
                                                decor.getViewTreeObserver()
                                                        .removeOnPreDrawListener(this);
                                                return true;
                                            }
                                            if (decor.getPaddingLeft() != 0
                                                    || decor.getPaddingRight() != 0) {
                                                decor.setPadding(0, 0, 0, 0);
                                            }
                                            long now = SystemClock.uptimeMillis();
                                            if (lastPassUptimeMs == 0L
                                                    || now - lastPassUptimeMs >= 200L) {
                                                lastPassUptimeMs = now;
                                                refreshSpiderButtonStates(a, content);
                                            }
                                            if (!tv) {
                                                int maxH =
                                                        MobileBottomSheet
                                                                .computeSafeSheetMaxHeightPx(
                                                                        winH,
                                                                        a.statusBarHeight(),
                                                                        a.navigationBarHeight());
                                                View first = content.getChildAt(0);
                                                int curH = first != null ? first.getHeight() : 0;
                                                if (maxH > 0
                                                        && curH > maxH
                                                        && curH != lastClampedH) {
                                                    lastClampedH = curH;
                                                    adjustWindowLayoutParams(
                                                            a, decor, maxDialogWidth, winH, true);
                                                    if (first instanceof ViewGroup) {
                                                        ensureMobileDialogScrollable(
                                                                a, (ViewGroup) first, winH, true);
                                                    }
                                                }
                                            }
                                        } catch (Throwable ignored) {
                                        }
                                        return true;
                                    }
                                });
            }

            styleHierarchyPass(a, decor, content, maxDialogWidth, winH);
        } catch (Throwable t) {
            AppLog.w("PluginDialogStyler", "stylePluginDecor skipped", t);
        }
    }

    private static void adjustWindowLayoutParams(
            MainActivity a,
            ViewGroup decor,
            int targetWidth,
            int screenHeight,
            boolean forceClampHeight) {
        try {
            ViewGroup.LayoutParams raw = decor.getLayoutParams();
            if (!(raw instanceof WindowManager.LayoutParams)) return;
            WindowManager.LayoutParams wlp = (WindowManager.LayoutParams) raw;
            boolean tv = a.isTvDevice();
            boolean changed = false;
            if (wlp.width != targetWidth) {
                wlp.width = targetWidth;
                changed = true;
            }
            int maxHeight =
                    tv
                            ? Math.round(screenHeight * 0.88f)
                            : MobileBottomSheet.computeSafeSheetMaxHeightPx(
                                    screenHeight, a.statusBarHeight(), a.navigationBarHeight());
            if (maxHeight > 0
                    && ((forceClampHeight && wlp.height != maxHeight)
                            || wlp.height > maxHeight
                            || (!tv
                                    && wlp.height == ViewGroup.LayoutParams.WRAP_CONTENT
                                    && decor.getHeight() > maxHeight))) {
                wlp.height = maxHeight;
                changed = true;
            }
            int desiredGravity = tv ? Gravity.CENTER : (Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            int desiredY = tv ? 0 : Math.max(a.dp(10), a.navigationBarHeight() + a.dp(8));
            if (wlp.gravity != desiredGravity
                    || wlp.x != 0
                    || wlp.y != desiredY
                    || wlp.horizontalMargin != 0f) {
                wlp.gravity = desiredGravity;
                wlp.x = 0;
                wlp.y = desiredY;
                wlp.horizontalMargin = 0f;
                changed = true;
            }
            MobileTheme.Palette mp = tv ? null : MobileTheme.of(a);
            float minDim = tv ? 0.58f : (mp.isDark ? 0.62f : 0.40f);
            float targetDim = tv ? 0.68f : (mp.isDark ? 0.66f : 0.44f);
            if ((wlp.flags & WindowManager.LayoutParams.FLAG_DIM_BEHIND) == 0
                    || Math.abs(wlp.dimAmount - targetDim) > 0.08f
                    || wlp.dimAmount < minDim) {
                wlp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
                wlp.dimAmount = targetDim;
                changed = true;
            }
            if (!tv
                    && (wlp.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
                    && (wlp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0) {
                wlp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
                changed = true;
            }
            if (changed) {
                WindowManager wm = (WindowManager) a.getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) wm.updateViewLayout(decor, wlp);
                decor.requestLayout();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void styleHierarchyPass(
            MainActivity a, ViewGroup decor, ViewGroup content, int maxDialogWidth, int winH) {
        // Strip OEM 9-patch backgrounds, inset paddings, and margins from content up to DecorView
        clearAncestorsUpToDecor(content, decor);

        View firstChild = content.getChildAt(0);
        if (!(firstChild instanceof ViewGroup)) return;
        ViewGroup cardRoot = (ViewGroup) firstChild;
        boolean tv = a.isTvDevice();
        int cardPadH = a.dp(tv ? 20 : 18);
        int cardPadTop = a.dp(16);
        int cardPadBot = a.dp(tv ? 14 : 16);
        boolean isAlertParent = isAlertDialogParentPanel(cardRoot, resourceEntryName(cardRoot));

        ViewGroup.LayoutParams cardLp = cardRoot.getLayoutParams();
        if (cardLp != null) {
            boolean lpDirty = false;
            if (cardLp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                cardLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                lpDirty = true;
            }
            if (cardLp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) cardLp;
                if (mlp.leftMargin != 0
                        || mlp.rightMargin != 0
                        || mlp.topMargin != 0
                        || mlp.bottomMargin != 0) {
                    mlp.setMargins(0, 0, 0, 0);
                    zeroRelativeMargins(mlp);
                    lpDirty = true;
                }
            }
            if (lpDirty) cardRoot.setLayoutParams(cardLp);
        }

        // CRITICAL AOSP FIX: AlertDialogLayout.tryOnMeasure() passes raw parent widthMeasureSpec
        // to topPanel/contentPanel/customPanel/buttonPanel without subtracting cardRoot horizontal
        // padding, shifting every panel right by cardPadH and clipping trailing buttons & badges.
        // Keep horizontal padding = 0 on AlertDialogLayout and apply cardPadH to its direct panels.
        int rootPadH = isAlertParent ? 0 : cardPadH;
        if (tv) {
            if (STYLED_CARD_ROOTS.add(cardRoot)) {
                GradientDrawable glassCard =
                        new GradientDrawable(
                                GradientDrawable.Orientation.TOP_BOTTOM,
                                new int[] {0xf524242a, 0xf816161b});
                glassCard.setCornerRadius(a.dp(24));
                glassCard.setStroke(Math.max(1, a.dp(0.9f)), 0x34ffffff);
                cardRoot.setBackground(glassCard);
                cardRoot.setPadding(rootPadH, cardPadTop, rootPadH, cardPadBot);
                cardRoot.setMinimumWidth(0);
                cardRoot.setClipToPadding(true);
                cardRoot.setClipChildren(true);
                if (Build.VERSION.SDK_INT >= 21) cardRoot.setClipToOutline(true);
            } else if (isAlertParent
                    && (cardRoot.getPaddingLeft() != 0 || cardRoot.getPaddingRight() != 0)) {
                cardRoot.setPadding(0, cardPadTop, 0, cardPadBot);
            }
        } else {
            MobileTheme.Palette p = MobileTheme.of(a);
            String cardKey = "v2:" + (p.isDark ? "d:" : "l:") + p.bgSheet;
            if (STYLED_CARD_ROOTS.add(cardRoot)
                    || !hasAppliedKey(cardRoot.getBackground(), cardKey)) {
                StyledSpiderButtonBg sheetBg = new StyledSpiderButtonBg(cardKey);
                if (a.isReducedTransparency()) {
                    sheetBg.setColor(p.bgSheet);
                } else {
                    sheetBg.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
                    sheetBg.setColors(
                            p.isDark
                                    ? new int[] {
                                        MobileTheme.blend(0xFF1E222E, p.accent, 0.025f),
                                        p.bgSheet,
                                        0xFF12151D
                                    }
                                    : new int[] {0xFFFFFFFF, 0xFFFCFDFF, 0xFFF5F8FC});
                }
                sheetBg.setCornerRadius(a.dp(28));
                sheetBg.setStroke(
                        Math.max(1, Math.round(a.dp(0.75f))), p.isDark ? 0x26FFFFFF : 0x160F172A);
                cardRoot.setBackground(sheetBg);
                cardRoot.setPadding(rootPadH, cardPadTop, rootPadH, cardPadBot);
                cardRoot.setMinimumWidth(0);
                cardRoot.setClipToPadding(true);
                cardRoot.setClipChildren(true);
                if (Build.VERSION.SDK_INT >= 21) cardRoot.setClipToOutline(true);
            } else if (isAlertParent
                    && (cardRoot.getPaddingLeft() != 0 || cardRoot.getPaddingRight() != 0)) {
                cardRoot.setPadding(0, cardPadTop, 0, cardPadBot);
            }
        }

        int alertChildPadH = isAlertParent ? cardPadH : 0;
        int maxInnerW = Math.max(a.dp(200), maxDialogWidth - cardPadH * 2);
        styleSubtree(a, cardRoot, cardRoot, maxInnerW, winH, 0, alertChildPadH);
        styleAlertButtonBar(a, cardRoot, maxInnerW, alertChildPadH);
        if (!tv) {
            int maxDialogH =
                    MobileBottomSheet.computeSafeSheetMaxHeightPx(
                            winH, a.statusBarHeight(), a.navigationBarHeight());
            cardRoot.measure(
                    View.MeasureSpec.makeMeasureSpec(maxDialogWidth, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            boolean overflows =
                    maxDialogH > 0
                            && Math.max(cardRoot.getMeasuredHeight(), cardRoot.getHeight())
                                    > maxDialogH;
            if (overflows) {
                adjustWindowLayoutParams(a, decor, maxDialogWidth, winH, true);
            }
            ensureMobileDialogScrollable(a, cardRoot, winH, overflows);
        }
        cardRoot.requestLayout();
    }

    /**
     * Issue #246: Ensures tall mobile plugin authorization dialogs (custom AlertDialog panels or
     * direct LinearLayout cards) never clip controls off-screen by wrapping non-scrollable custom
     * content inside a ScrollView while keeping title and action buttons reachable.
     */
    private static void ensureMobileDialogScrollable(
            MainActivity a, ViewGroup cardRoot, int winH, boolean clampedHeight) {
        if (cardRoot == null) return;
        int maxDialogH =
                MobileBottomSheet.computeSafeSheetMaxHeightPx(
                        winH, a.statusBarHeight(), a.navigationBarHeight());
        View customHolder = cardRoot.findViewById(android.R.id.custom);
        if (customHolder instanceof ViewGroup) {
            ViewGroup custom = (ViewGroup) customHolder;
            if (custom.getChildCount() == 1) {
                View only = custom.getChildAt(0);
                if (only != null
                        && !"plugin-dialog-auto-scroll".equals(only.getTag())
                        && !containsVerticalScrollContainer(only)) {
                    custom.removeView(only);
                    ScrollView sv = new ScrollView(a);
                    sv.setTag("plugin-dialog-auto-scroll");
                    sv.setFillViewport(false);
                    sv.setVerticalScrollBarEnabled(false);
                    sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
                    sv.addView(
                            only,
                            new FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT));
                    custom.addView(
                            sv,
                            new FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT));
                }
            }
            if (custom.getParent() instanceof ViewGroup) {
                View customPanel = (View) custom.getParent();
                ViewGroup.LayoutParams cplp = customPanel.getLayoutParams();
                if (cplp instanceof LinearLayout.LayoutParams && maxDialogH > 0) {
                    LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) cplp;
                    if (clampedHeight) {
                        if (llp.height != 0 || llp.weight <= 0f) {
                            llp.height = 0;
                            llp.weight = 1f;
                            customPanel.setLayoutParams(llp);
                        }
                    } else if (llp.weight <= 0f) {
                        llp.weight = 1f;
                        customPanel.setLayoutParams(llp);
                    }
                }
            }
            return;
        }
        if (cardRoot instanceof LinearLayout
                && ((LinearLayout) cardRoot).getOrientation() == LinearLayout.VERTICAL
                && cardRoot.getChildCount() >= 2) {
            View existingAutoSv = cardRoot.findViewWithTag("plugin-dialog-auto-scroll");
            if (existingAutoSv != null) {
                if (clampedHeight
                        && existingAutoSv.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams svLp =
                            (LinearLayout.LayoutParams) existingAutoSv.getLayoutParams();
                    if (svLp.height != 0 || svLp.weight <= 0f) {
                        svLp.height = 0;
                        svLp.weight = 1f;
                        existingAutoSv.setLayoutParams(svLp);
                    }
                }
                return;
            }
            if (!containsVerticalScrollContainer(cardRoot) && clampedHeight) {
                View pinnedButtons = null;
                List<View> scrollChildren = new ArrayList<>();
                int count = cardRoot.getChildCount();
                for (int i = 0; i < count; i++) {
                    View ch = cardRoot.getChildAt(i);
                    boolean isTrailingBtnRow =
                            "buttonPanel".equals(resourceEntryName(ch))
                                    || isAlertButtonBarContainer(ch)
                                    || (i == count - 1
                                            && ch instanceof LinearLayout
                                            && (isPluginHorizontalButtonBar((LinearLayout) ch)
                                                    || isClickableTextButtonRow(
                                                            (LinearLayout) ch)));
                    if (isTrailingBtnRow && pinnedButtons == null) {
                        pinnedButtons = ch;
                    } else {
                        scrollChildren.add(ch);
                    }
                }
                if (!scrollChildren.isEmpty()) {
                    cardRoot.removeAllViews();
                    ScrollView sv = new ScrollView(a);
                    sv.setTag("plugin-dialog-auto-scroll");
                    sv.setFillViewport(false);
                    sv.setVerticalScrollBarEnabled(false);
                    sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
                    LinearLayout inner = new LinearLayout(a);
                    inner.setOrientation(LinearLayout.VERTICAL);
                    for (View ch : scrollChildren) {
                        inner.addView(ch);
                    }
                    sv.addView(
                            inner,
                            new FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT));
                    LinearLayout.LayoutParams svLp =
                            new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
                    cardRoot.addView(sv, svLp);
                    if (pinnedButtons != null) {
                        cardRoot.addView(pinnedButtons);
                    }
                }
            }
        }
    }

    private static boolean containsVerticalScrollContainer(View v) {
        if (v == null) return false;
        if (v instanceof ScrollView
                || v instanceof ListView
                || v instanceof android.webkit.WebView
                || "plugin-dialog-auto-scroll".equals(v.getTag())) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsVerticalScrollContainer(vg.getChildAt(i))) return true;
            }
        }
        return false;
    }

    private static void clearAncestorsUpToDecor(View start, View stop) {
        View cur = start;
        while (cur != null) {
            cur.setBackground(new ColorDrawable(Color.TRANSPARENT));
            if (cur.getPaddingLeft() != 0
                    || cur.getPaddingTop() != 0
                    || cur.getPaddingRight() != 0
                    || cur.getPaddingBottom() != 0) {
                cur.setPadding(0, 0, 0, 0);
            }
            ViewGroup.LayoutParams lp = cur.getLayoutParams();
            if (cur != stop && lp != null) {
                boolean changed = false;
                if (lp.width > 0) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    changed = true;
                }
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                    if (mlp.leftMargin != 0
                            || mlp.rightMargin != 0
                            || mlp.topMargin != 0
                            || mlp.bottomMargin != 0) {
                        mlp.setMargins(0, 0, 0, 0);
                        zeroRelativeMargins(mlp);
                        changed = true;
                    }
                }
                if (changed) cur.setLayoutParams(lp);
            }
            if (cur == stop || !(cur.getParent() instanceof View)) break;
            cur = (View) cur.getParent();
        }
    }

    private static void zeroRelativeMargins(ViewGroup.MarginLayoutParams mlp) {
        if (Build.VERSION.SDK_INT >= 17) {
            mlp.setMarginStart(0);
            mlp.setMarginEnd(0);
        }
    }

    private static void styleSubtree(
            final MainActivity a,
            final View v,
            final ViewGroup cardRoot,
            final int maxInnerW,
            final int winH,
            final int depth,
            final int alertChildPadH) {
        if (v == null || depth > 16) return;
        ensureMobileTouchResponsive(a, v);

        String resName = resourceEntryName(v);
        if ("titleDividerNoCustom".equals(resName)
                || "titleDivider".equals(resName)
                || "scrollIndicatorUp".equals(resName)
                || "scrollIndicatorDown".equals(resName)
                || "textSpacerNoButtons".equals(resName)
                || "textSpacerNoTitle".equals(resName)) {
            v.setVisibility(View.GONE);
            return;
        }

        boolean inHScroll = v.getParent() instanceof HorizontalScrollView;
        boolean inHorizontalRow =
                v.getParent() instanceof LinearLayout
                        && ((LinearLayout) v.getParent()).getOrientation()
                                == LinearLayout.HORIZONTAL;
        boolean inRelativeRow = v.getParent() instanceof RelativeLayout;

        if (v != cardRoot && !inHScroll) {
            clampOversizedBounds(a, v, maxInnerW, winH, inHorizontalRow || inRelativeRow);
        }

        // Never run generic horizontal normalizer on Android AlertDialog's ButtonBarLayout;
        // styleAlertButtonBar owns it cleanly.
        if (v instanceof LinearLayout && isAlertButtonBarContainer(v)) {
            return;
        }

        // Detect Pan.java LoginShow row: Horizontal LinearLayout containing account + status toggle
        if (v instanceof LinearLayout && isSpiderDriveRow((LinearLayout) v)) {
            styleSpiderDriveRow(a, (LinearLayout) v);
            return;
        }

        // Detect generic horizontal button row inside spider custom layouts (Buttons OR clickable
        // pill TextViews such as [关闭] [刷新状态] or [确定])
        if (v != cardRoot
                && v instanceof LinearLayout
                && !"buttonPanel".equals(resName)
                && (isPluginHorizontalButtonBar((LinearLayout) v)
                        || isClickableTextButtonRow((LinearLayout) v))) {
            stylePluginHorizontalButtonBar(a, (LinearLayout) v, maxInnerW);
            return;
        }

        // Detect any other horizontal multi-child LinearLayout and lay out proportionally while
        // strictly preserving fixed dots, icons, toggles, and chevrons!
        if (v != cardRoot
                && v instanceof LinearLayout
                && !"buttonPanel".equals(resName)
                && ((LinearLayout) v).getOrientation() == LinearLayout.HORIZONTAL
                && ((LinearLayout) v).getChildCount() >= 1
                && !inHScroll) {
            normalizeHorizontalOverflowRow(a, (LinearLayout) v, maxInnerW);
        }

        if (v instanceof TableLayout) {
            TableLayout tl = (TableLayout) v;
            tl.setShrinkAllColumns(true);
            tl.setStretchAllColumns(true);
        }

        // Normalize intermediate ViewGroups so hardcoded dialog widths (e.g. 500dp) or OEM 24dp
        // AlertDialog panel paddings never clip content, while preserving small fixed icon/badge
        // containers (<= 72dp) and purposeful colored card backgrounds.
        if (v != cardRoot
                && v instanceof ViewGroup
                && shouldExpandToMatchParent(inHScroll, inHorizontalRow || inRelativeRow)) {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            boolean isFrameworkPanel = isFrameworkPanelName(resName);
            boolean keepFixedBox =
                    lp != null
                            && shouldPreserveFixedViewGroupBox(
                                    lp.width, lp.height, a.dp(72), isFrameworkPanel);
            if (lp != null && !keepFixedBox) {
                boolean changed = false;
                boolean shouldFillWidth =
                        lp.width > maxInnerW
                                || (lp.width > a.dp(72))
                                || v instanceof ScrollView
                                || v instanceof FrameLayout
                                || v instanceof ListView
                                || v instanceof TableLayout
                                || (v instanceof LinearLayout
                                        && ((LinearLayout) v).getOrientation()
                                                == LinearLayout.VERTICAL)
                                || isFrameworkPanel;
                if (shouldFillWidth && lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    changed = true;
                }
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                    if (mlp.leftMargin != 0 || mlp.rightMargin != 0) {
                        mlp.leftMargin = 0;
                        mlp.rightMargin = 0;
                        zeroRelativeMargins(mlp);
                        changed = true;
                    }
                }
                if (changed) v.setLayoutParams(lp);
            }
            v.setMinimumWidth(0);
            if (isFrameworkPanel) {
                v.setMinimumHeight(0);
            }
            if (!(v instanceof ListView) && !keepFixedBox) {
                boolean isDirectAlertChild =
                        alertChildPadH > 0 && depth == 1 && v.getParent() == cardRoot;
                boolean isClickableRow =
                        v instanceof LinearLayout
                                && ((LinearLayout) v).getOrientation() == LinearLayout.HORIZONTAL
                                && (v.hasOnClickListeners() || v.isClickable());
                boolean preserveCustomSurface =
                        !isFrameworkPanel
                                && !isDirectAlertChild
                                && hasPurposefulNonWhiteBackground(v.getBackground());
                if (v.getBackground() != null
                        && !preserveCustomSurface
                        && !(v.getBackground() instanceof StyledSpiderStateBg)
                        && !(v.getBackground() instanceof StyledSpiderButtonBg)) {
                    v.setBackgroundColor(Color.TRANSPARENT);
                }
                if (isDirectAlertChild) {
                    int topP = Math.min(v.getPaddingTop(), a.dp(4));
                    int botP = Math.min(v.getPaddingBottom(), a.dp(4));
                    if (v.getPaddingLeft() != alertChildPadH
                            || v.getPaddingRight() != alertChildPadH
                            || v.getPaddingTop() != topP
                            || v.getPaddingBottom() != botP) {
                        v.setPadding(alertChildPadH, topP, alertChildPadH, botP);
                    }
                } else if (!isClickableRow
                        && !preserveCustomSurface
                        && (v.getPaddingLeft() > a.dp(16)
                                || v.getPaddingRight() > a.dp(16)
                                || isFrameworkPanel)) {
                    int newH = isFrameworkPanel ? 0 : Math.min(v.getPaddingLeft(), a.dp(12));
                    int topP = Math.min(v.getPaddingTop(), a.dp(6));
                    int botP = Math.min(v.getPaddingBottom(), a.dp(6));
                    v.setPadding(newH, topP, newH, botP);
                }
                if (v instanceof ScrollView) {
                    ((ScrollView) v).setVerticalScrollBarEnabled(false);
                }
            }
        }

        if (v instanceof ListView) {
            styleListView(a, (ListView) v, maxInnerW);
            return;
        }

        if (v instanceof ImageView) {
            styleQrOrIconImageView(a, (ImageView) v, resName, winH);
            return;
        }

        if (v instanceof EditText) {
            styleEditText(a, (EditText) v, inHScroll, inHorizontalRow || inRelativeRow);
            return;
        }

        // CRITICAL: Check CompoundButton / Switch / CheckBox / RadioButton BEFORE Button,
        // because Android CompoundButton subclasses Button!
        if (isPluginToggleWidget(v)) {
            styleCompoundToggle(a, v);
            return;
        }

        if (v instanceof Spinner) {
            styleSpinner(a, (Spinner) v);
            return;
        }

        if (v instanceof SeekBar) {
            styleSeekBar(a, (SeekBar) v);
            return;
        }

        if (v instanceof Button) {
            styleGenericPluginButton(a, (Button) v, inHScroll, inHorizontalRow || inRelativeRow);
            ((Button) v).setMaxWidth(maxInnerW);
            return;
        }

        if (v instanceof TextView) {
            stylePluginTextView(
                    a, (TextView) v, resName, inHScroll, inHorizontalRow || inRelativeRow);
            ((TextView) v).setMaxWidth(maxInnerW);
            return;
        }

        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            if (vg instanceof RelativeLayout && vg.getChildCount() >= 2) {
                normalizeRelativeOverflowRow(a, (RelativeLayout) vg, maxInnerW);
            }
            for (int i = 0; i < vg.getChildCount(); i++) {
                styleSubtree(
                        a, vg.getChildAt(i), cardRoot, maxInnerW, winH, depth + 1, alertChildPadH);
            }
        }
    }

    private static boolean hasPurposefulNonWhiteBackground(Drawable bg) {
        if (bg == null) return false;
        if (bg instanceof StyledSpiderButtonBg || bg instanceof StyledSpiderStateBg) return true;
        if (bg instanceof GradientDrawable) {
            if (Build.VERSION.SDK_INT >= 24) {
                try {
                    ColorStateList csl = ((GradientDrawable) bg).getColor();
                    if (csl != null) {
                        int col = csl.getDefaultColor();
                        return isChromaticOrTintedBadgeColor(col);
                    }
                } catch (Throwable ignored) {
                }
            }
            return true;
        }
        if (bg instanceof ColorDrawable) {
            return isChromaticOrTintedBadgeColor(((ColorDrawable) bg).getColor());
        }
        return false;
    }

    private static boolean isChromaticOrTintedBadgeColor(int col) {
        int a = (col >>> 24) & 0xFF;
        if (a < 28) return false;
        int r = (col >>> 16) & 0xFF;
        int g = (col >>> 8) & 0xFF;
        int b = col & 0xFF;
        int chroma = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
        return chroma >= 28;
    }

    private static boolean hasOpaqueColoredBackground(View v) {
        if (v == null) return false;
        Drawable bg = v.getBackground();
        if (bg == null) return false;
        if (bg instanceof StyledSpiderButtonBg || bg instanceof StyledSpiderStateBg) return true;
        if (bg instanceof ColorDrawable) {
            int col = ((ColorDrawable) bg).getColor();
            int a = (col >>> 24) & 0xFF;
            if (a < 180) return false;
            int r = (col >>> 16) & 0xFF;
            int g = (col >>> 8) & 0xFF;
            int b = col & 0xFF;
            int chroma = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
            return chroma >= 36;
        }
        if (bg instanceof GradientDrawable && Build.VERSION.SDK_INT >= 24) {
            try {
                ColorStateList csl = ((GradientDrawable) bg).getColor();
                if (csl != null) {
                    int col = csl.getDefaultColor();
                    int a = (col >>> 24) & 0xFF;
                    if (a < 180) return false;
                    int r = (col >>> 16) & 0xFF;
                    int g = (col >>> 8) & 0xFF;
                    int b = col & 0xFF;
                    int chroma = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
                    return chroma >= 36;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static void clampOversizedBounds(
            MainActivity a, View v, int maxInnerW, int winH, boolean inHorizontalRow) {
        if (Math.abs(v.getTranslationX()) > a.dp(4)) {
            v.setTranslationX(0f);
        }
        if (Math.abs(v.getTranslationY()) > a.dp(4)) {
            v.setTranslationY(0f);
        }
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp == null) return;
        boolean changed = false;
        int maxChildH = Math.max(a.dp(180), Math.round(winH * 0.68f));
        if (lp.width > maxInnerW) {
            lp.width = inHorizontalRow ? maxInnerW : ViewGroup.LayoutParams.MATCH_PARENT;
            changed = true;
        }
        if (lp.height > maxChildH && !(v instanceof ScrollView) && !(v instanceof ListView)) {
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            changed = true;
        }
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            int capM = a.dp(14);
            int leftM = Math.max(0, Math.min(mlp.leftMargin, capM));
            int rightM = Math.max(0, Math.min(mlp.rightMargin, capM));
            int topM = Math.max(0, mlp.topMargin);
            int botM = Math.max(0, mlp.bottomMargin);
            if (leftM != mlp.leftMargin
                    || rightM != mlp.rightMargin
                    || topM != mlp.topMargin
                    || botM != mlp.bottomMargin) {
                applyHorizontalMargins(mlp, leftM, topM, rightM, botM);
                changed = true;
            }
        }
        if (changed) {
            v.setLayoutParams(lp);
        }
    }

    private static void normalizeRelativeOverflowRow(
            MainActivity a, RelativeLayout row, int maxInnerW) {
        row.setMinimumWidth(0);
        row.setClipChildren(true);
        row.setClipToPadding(true);
        ViewGroup.LayoutParams rowLp = row.getLayoutParams();
        if (rowLp != null) {
            boolean nestedHorizontal =
                    row.getParent() instanceof HorizontalScrollView
                            || row.getParent() instanceof RelativeLayout
                            || (row.getParent() instanceof LinearLayout
                                    && ((LinearLayout) row.getParent()).getOrientation()
                                            == LinearLayout.HORIZONTAL);
            if (!nestedHorizontal && rowLp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                rowLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                row.setLayoutParams(rowLp);
            } else if (nestedHorizontal && rowLp.width > maxInnerW) {
                rowLp.width = maxInnerW;
                row.setLayoutParams(rowLp);
            }
        }
        if (row.getPaddingLeft() > a.dp(16) || row.getPaddingRight() > a.dp(16)) {
            row.setPadding(
                    Math.min(row.getPaddingLeft(), a.dp(12)),
                    row.getPaddingTop(),
                    Math.min(row.getPaddingRight(), a.dp(12)),
                    row.getPaddingBottom());
        }
        int capM = a.dp(10);
        int rightReserved = 0;
        View rightAnchor = null;
        int childCount = row.getChildCount();
        for (int i = 0; i < childCount; i++) {
            View c = row.getChildAt(i);
            c.setMinimumWidth(0);
            if (Math.abs(c.getTranslationX()) > a.dp(4)) c.setTranslationX(0f);
            if (Math.abs(c.getTranslationY()) > a.dp(4)) c.setTranslationY(0f);
            if (c.getVisibility() == View.GONE) continue;
            if (c.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
                RelativeLayout.LayoutParams rlp = (RelativeLayout.LayoutParams) c.getLayoutParams();
                int lm = Math.max(0, Math.min(rlp.leftMargin, capM));
                int rm = Math.max(0, Math.min(rlp.rightMargin, capM));
                int tm = Math.max(0, rlp.topMargin);
                int bm = Math.max(0, rlp.bottomMargin);
                if (lm != rlp.leftMargin
                        || rm != rlp.rightMargin
                        || tm != rlp.topMargin
                        || bm != rlp.bottomMargin) {
                    applyHorizontalMargins(rlp, lm, tm, rm, bm);
                    c.setLayoutParams(rlp);
                }
                int[] rules = rlp.getRules();
                boolean alignedRight =
                        rules[RelativeLayout.ALIGN_PARENT_RIGHT] != 0
                                || (Build.VERSION.SDK_INT >= 17
                                        && rules[RelativeLayout.ALIGN_PARENT_END] != 0)
                                || (childCount == 2
                                        && i == 1
                                        && (isPluginToggleWidget(c) || c instanceof Button));
                if (alignedRight) {
                    if (rlp.width == ViewGroup.LayoutParams.MATCH_PARENT
                            || rlp.width > maxInnerW / 2) {
                        rlp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                        c.setLayoutParams(rlp);
                    }
                    if (isPluginToggleWidget(c) && rightAnchor == null) {
                        rightAnchor = c;
                    } else if (rightAnchor == null) {
                        rightAnchor = c;
                    }
                    int estW = c.getMeasuredWidth() > 0 ? c.getMeasuredWidth() : rlp.width;
                    if (estW <= 0) estW = isPluginToggleWidget(c) ? a.dp(76) : a.dp(92);
                    estW = Math.min(estW, maxInnerW / 2);
                    rightReserved = Math.max(rightReserved, estW + a.dp(10) + rm);
                }
            }
        }
        int leftBudget = Math.max(a.dp(88), maxInnerW - rightReserved);
        if (rightAnchor != null && rightAnchor.getId() == View.NO_ID) {
            rightAnchor.setId(View.generateViewId());
        }
        for (int i = 0; i < childCount; i++) {
            View c = row.getChildAt(i);
            if (c == rightAnchor || c.getVisibility() == View.GONE) continue;
            if (c.getLayoutParams() instanceof RelativeLayout.LayoutParams) {
                RelativeLayout.LayoutParams rlp = (RelativeLayout.LayoutParams) c.getLayoutParams();
                int[] rules = rlp.getRules();
                boolean alignedRight =
                        rules[RelativeLayout.ALIGN_PARENT_RIGHT] != 0
                                || (Build.VERSION.SDK_INT >= 17
                                        && rules[RelativeLayout.ALIGN_PARENT_END] != 0);
                if (!alignedRight) {
                    if (rightAnchor != null
                            && rules[RelativeLayout.LEFT_OF] == 0
                            && (Build.VERSION.SDK_INT < 17
                                    || rules[RelativeLayout.START_OF] == 0)) {
                        rlp.addRule(RelativeLayout.LEFT_OF, rightAnchor.getId());
                    }
                    if (rlp.width > leftBudget) {
                        rlp.width = leftBudget;
                    }
                    c.setLayoutParams(rlp);
                }
            }
            if (c instanceof TextView) {
                ((TextView) c).setMaxWidth(leftBudget);
            }
        }
    }

    private static boolean isFrameworkPanelName(String resName) {
        return "parentPanel".equals(resName)
                || "topPanel".equals(resName)
                || "title_template".equals(resName)
                || "contentPanel".equals(resName)
                || "scrollView".equals(resName)
                || "customPanel".equals(resName)
                || "custom".equals(resName)
                || "buttonPanel".equals(resName);
    }

    private static boolean isSpiderDriveRow(LinearLayout row) {
        if (row.getOrientation() != LinearLayout.HORIZONTAL) return false;
        int count = row.getChildCount();
        if (count < 2 || count > 3) return false;
        boolean hasDriveLabel = false;
        boolean hasStatusOrButton = false;
        for (int i = 0; i < count; i++) {
            View child = row.getChildAt(i);
            if (isPluginToggleWidget(child)) return false;
            if (child instanceof TextView) {
                String t = textOf((TextView) child);
                if (isChevronLabel(t))
                    return false; // 4-col status list rows handled cleanly by row normalizer
                if (!isDriveLoginBadgeLabel(t)
                        && (detectDriveKeyFromLabel(t) != null || t.contains("登录"))) {
                    hasDriveLabel = true;
                }
                if (isDriveStatusToggleLabel(t) || child instanceof Button) {
                    hasStatusOrButton = true;
                }
            } else if (!(child instanceof ImageView)) {
                return false;
            }
        }
        return hasDriveLabel && hasStatusOrButton;
    }

    private static boolean isLeadingFixedIconOrDot(View c, int maxFixedPx) {
        if (c == null || isPluginToggleWidget(c)) return false;
        if (c instanceof ImageView) return true;
        if (!(c instanceof TextView) && !(c instanceof ViewGroup)) {
            return true;
        }
        ViewGroup.LayoutParams lp = c.getLayoutParams();
        if (lp != null && lp.width > 0 && lp.width <= maxFixedPx) {
            if (c instanceof ViewGroup) return true;
            if (c instanceof TextView && !(c instanceof EditText) && !(c instanceof Button)) {
                String t = textOf((TextView) c);
                return t.length() <= 3;
            }
        }
        return false;
    }

    private static boolean isPlainDisplayTextView(View v) {
        return v instanceof TextView
                && !(v instanceof EditText)
                && !(v instanceof Button)
                && !isPluginToggleWidget(v);
    }

    private static void normalizeHorizontalOverflowRow(
            MainActivity a, LinearLayout row, int maxInnerW) {
        row.setMinimumWidth(0);
        row.setWeightSum(-1f);
        row.setClipChildren(true);
        row.setClipToPadding(true);
        boolean isClickableRow = row.hasOnClickListeners() || row.isClickable();
        if (row.getPaddingLeft() > a.dp(16) || row.getPaddingRight() > a.dp(16)) {
            row.setPadding(
                    Math.min(row.getPaddingLeft(), a.dp(12)),
                    row.getPaddingTop(),
                    Math.min(row.getPaddingRight(), a.dp(12)),
                    row.getPaddingBottom());
        }
        ViewGroup.LayoutParams rawLp = row.getLayoutParams();
        if (rawLp != null) {
            boolean nestedInConstrainedParent =
                    row.getParent() instanceof HorizontalScrollView
                            || row.getParent() instanceof RelativeLayout
                            || (row.getParent() instanceof LinearLayout
                                    && ((LinearLayout) row.getParent()).getOrientation()
                                            == LinearLayout.HORIZONTAL);
            if (!nestedInConstrainedParent) {
                rawLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            } else if (rawLp.width > maxInnerW) {
                rawLp.width = maxInnerW;
            }
            if (rawLp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) rawLp;
                applyHorizontalMargins(
                        mlp, 0, Math.max(0, mlp.topMargin), 0, Math.max(0, mlp.bottomMargin));
            }
            row.setLayoutParams(rawLp);
        }

        List<View> visible = new ArrayList<>();
        for (int i = 0; i < row.getChildCount(); i++) {
            View c = row.getChildAt(i);
            if (c.getVisibility() != View.GONE) visible.add(c);
        }
        if (visible.isEmpty()) return;

        int maxFixedBadgePx = a.dp(68);
        int gap = a.dp(8);

        if (visible.size() == 1) {
            View only = visible.get(0);
            only.setMinimumWidth(0);
            if (only.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) only.getLayoutParams();
                if (isPluginToggleWidget(only) || isLeadingFixedIconOrDot(only, maxFixedBadgePx)) {
                    clp.weight = 0f;
                    if (isPluginToggleWidget(only)) clp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                    only.setLayoutParams(clp);
                } else if (clp.width > maxInnerW
                        || (only instanceof ViewGroup && clp.width > maxFixedBadgePx)) {
                    clp.width = 0;
                    clp.weight = 1f;
                    applyHorizontalMargins(
                            clp, 0, Math.max(0, clp.topMargin), 0, Math.max(0, clp.bottomMargin));
                    only.setLayoutParams(clp);
                }
            }
            return;
        }

        // Pattern 1: 3- or 4-child status list row with trailing chevron
        // e.g. [green dot View, "夸克网盘" TextView, "未登录" TextView, ">" TextView] (Screenshot 1!)
        boolean leadingDeco4 =
                visible.size() == 4 && isLeadingFixedIconOrDot(visible.get(0), maxFixedBadgePx);
        boolean lastChevron =
                visible.size() >= 3
                        && isPlainDisplayTextView(visible.get(visible.size() - 1))
                        && isChevronLabel(textOf((TextView) visible.get(visible.size() - 1)));
        if (visible.size() == 4 || visible.size() == 3) {
            boolean hasLead = visible.size() == 4 ? leadingDeco4 : false;
            int titleIdx = hasLead ? 1 : 0;
            int statusIdx = titleIdx + 1;
            int chevIdx = statusIdx + 1;
            if (chevIdx == visible.size() - 1
                    && isStatusListRowWithChevron(
                            visible.size(),
                            hasLead,
                            isPlainDisplayTextView(visible.get(titleIdx)),
                            isPlainDisplayTextView(visible.get(statusIdx)),
                            lastChevron)) {
                row.setGravity(Gravity.CENTER_VERTICAL);
                int rowContentW =
                        Math.max(
                                a.dp(160),
                                maxInnerW - row.getPaddingLeft() - row.getPaddingRight());
                int titleMaxW = resolveOptionTitleMaxWidth(rowContentW, a.dp(104));
                for (int i = 0; i < visible.size(); i++) {
                    View c = visible.get(i);
                    c.setMinimumWidth(0);
                    if (!(c.getLayoutParams() instanceof LinearLayout.LayoutParams)) continue;
                    LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) c.getLayoutParams();
                    clp.gravity = Gravity.CENTER_VERTICAL;
                    if (hasLead && i == 0) {
                        // Preserve exact dot / icon dimensions!
                        clp.weight = 0f;
                        applyHorizontalMargins(
                                clp,
                                0,
                                Math.max(0, clp.topMargin),
                                a.dp(10),
                                Math.max(0, clp.bottomMargin));
                    } else if (i == titleIdx) {
                        TextView tv = (TextView) c;
                        tv.setMinWidth(0);
                        tv.setSingleLine(true);
                        tv.setEllipsize(TextUtils.TruncateAt.END);
                        tv.setMaxWidth(titleMaxW);
                        tv.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                        clp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                        clp.weight = 0f;
                        applyHorizontalMargins(
                                clp,
                                0,
                                Math.max(0, clp.topMargin),
                                a.dp(10),
                                Math.max(0, clp.bottomMargin));
                    } else if (i == statusIdx) {
                        TextView tv = (TextView) c;
                        tv.setMinWidth(0);
                        tv.setSingleLine(true);
                        tv.setEllipsize(TextUtils.TruncateAt.END);
                        tv.setMaxWidth(rowContentW);
                        tv.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                        clp.width = 0;
                        clp.weight = 1f;
                        applyHorizontalMargins(
                                clp,
                                0,
                                Math.max(0, clp.topMargin),
                                a.dp(8),
                                Math.max(0, clp.bottomMargin));
                    } else if (i == chevIdx) {
                        TextView tv = (TextView) c;
                        tv.setMinWidth(0);
                        tv.setSingleLine(true);
                        clp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                        clp.weight = 0f;
                        applyHorizontalMargins(
                                clp,
                                0,
                                Math.max(0, clp.topMargin),
                                0,
                                Math.max(0, clp.bottomMargin));
                    }
                    c.setLayoutParams(clp);
                }
                return;
            }
        }

        // Pattern 2: 2-child header row with leading fixed icon/badge + text or vertical column
        // e.g. [44dp blue icon View/FrameLayout/ImageView, LinearLayout("夸克网盘" / "未登录")]
        // (Screenshot 2!)
        if (visible.size() == 2
                && isLeadingFixedIconOrDot(visible.get(0), maxFixedBadgePx)
                && (visible.get(1) instanceof ViewGroup
                        || isPlainDisplayTextView(visible.get(1)))) {
            row.setGravity(Gravity.CENTER_VERTICAL);
            View iconView = visible.get(0);
            View bodyView = visible.get(1);
            if (iconView.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams ilp =
                        (LinearLayout.LayoutParams) iconView.getLayoutParams();
                ilp.weight = 0f;
                ilp.gravity = Gravity.CENTER_VERTICAL;
                if (ilp.width <= 0 && !(iconView instanceof ImageView)) {
                    ilp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                }
                applyHorizontalMargins(
                        ilp,
                        0,
                        Math.max(0, ilp.topMargin),
                        a.dp(12),
                        Math.max(0, ilp.bottomMargin));
                iconView.setLayoutParams(ilp);
            }
            if (bodyView.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams blp =
                        (LinearLayout.LayoutParams) bodyView.getLayoutParams();
                blp.width = 0;
                blp.weight = 1f;
                blp.gravity = Gravity.CENTER_VERTICAL;
                applyHorizontalMargins(
                        blp, 0, Math.max(0, blp.topMargin), 0, Math.max(0, blp.bottomMargin));
                bodyView.setLayoutParams(blp);
            }
            return;
        }

        // Pattern 3: 2- or 3-child uniform option row: [optional dot/icon, title, trailing hint]
        boolean leadingDecorative3 =
                visible.size() == 3 && isLeadingFixedIconOrDot(visible.get(0), maxFixedBadgePx);
        View optTitle =
                visible.size() == 3
                        ? visible.get(1)
                        : (visible.size() == 2 ? visible.get(0) : null);
        View optHint =
                visible.size() == 3
                        ? visible.get(2)
                        : (visible.size() == 2 ? visible.get(1) : null);
        boolean optTitlePlain = isPlainDisplayTextView(optTitle);
        boolean optHintPlain = isPlainDisplayTextView(optHint);
        String optHintLabel = optHintPlain ? textOf((TextView) optHint) : "";
        boolean optHintBadge =
                optHintPlain
                        && (isGenericToggleLabel(optHintLabel)
                                || isDriveStatusToggleLabel(optHintLabel)
                                || isDriveLoginBadgeLabel(optHintLabel));
        if ((isClickableRow || leadingDecorative3)
                && isLabelWithTrailingHintRow(
                        visible.size(),
                        leadingDecorative3,
                        optTitlePlain,
                        optHintPlain,
                        optHintBadge)) {
            int titleIdx = leadingDecorative3 ? 1 : 0;
            int hintIdx = titleIdx + 1;
            row.setGravity(Gravity.CENTER_VERTICAL);
            int rowContentW =
                    Math.max(a.dp(160), maxInnerW - row.getPaddingLeft() - row.getPaddingRight());
            int titleMaxW = resolveOptionTitleMaxWidth(rowContentW, a.dp(116));
            for (int i = 0; i < visible.size(); i++) {
                View c = visible.get(i);
                c.setMinimumWidth(0);
                if (!(c.getLayoutParams() instanceof LinearLayout.LayoutParams)) continue;
                LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) c.getLayoutParams();
                clp.gravity = Gravity.CENTER_VERTICAL;
                if (i < titleIdx) {
                    clp.weight = 0f;
                    applyHorizontalMargins(
                            clp,
                            0,
                            Math.max(0, clp.topMargin),
                            a.dp(10),
                            Math.max(0, clp.bottomMargin));
                } else if (i == titleIdx) {
                    TextView tv = (TextView) c;
                    tv.setMinWidth(0);
                    tv.setSingleLine(true);
                    tv.setEllipsize(TextUtils.TruncateAt.END);
                    tv.setMaxWidth(titleMaxW);
                    tv.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                    clp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                    clp.weight = 0f;
                    applyHorizontalMargins(
                            clp,
                            0,
                            Math.max(0, clp.topMargin),
                            a.dp(10),
                            Math.max(0, clp.bottomMargin));
                } else if (i == hintIdx) {
                    TextView tv = (TextView) c;
                    tv.setMinWidth(0);
                    tv.setSingleLine(true);
                    tv.setEllipsize(TextUtils.TruncateAt.END);
                    tv.setMaxWidth(rowContentW);
                    tv.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                    clp.width = 0;
                    clp.weight = 1f;
                    applyHorizontalMargins(
                            clp, 0, Math.max(0, clp.topMargin), 0, Math.max(0, clp.bottomMargin));
                }
                c.setLayoutParams(clp);
            }
            return;
        }

        // Pattern 4: 2-child setting row with trailing Switch / CheckBox / Spinner / Badge / Button
        boolean isTwoColWithTrailingControl =
                visible.size() == 2
                        && (visible.get(0) instanceof TextView
                                || visible.get(0) instanceof ViewGroup)
                        && !(visible.get(0) instanceof EditText)
                        && (isPluginToggleWidget(visible.get(1))
                                || visible.get(1) instanceof Spinner
                                || (visible.get(1) instanceof TextView
                                        && !(visible.get(1) instanceof EditText)
                                        && (isGenericToggleLabel(textOf((TextView) visible.get(1)))
                                                || isDriveStatusToggleLabel(
                                                        textOf((TextView) visible.get(1)))
                                                || isDriveLoginBadgeLabel(
                                                        textOf((TextView) visible.get(1)))
                                                || isChevronLabel(textOf((TextView) visible.get(1)))
                                                || (visible.get(1).getLayoutParams() != null
                                                        && visible.get(1).getLayoutParams().width
                                                                == ViewGroup.LayoutParams
                                                                        .WRAP_CONTENT))));

        for (int i = 0; i < visible.size(); i++) {
            View c = visible.get(i);
            c.setMinimumWidth(0);
            boolean isToggle = isPluginToggleWidget(c);
            boolean isBtnOrInput = (c instanceof Button && !isToggle) || c instanceof EditText;
            boolean isShortLabel =
                    c instanceof TextView
                            && !isToggle
                            && !isBtnOrInput
                            && textOf((TextView) c).length() <= 6
                            && c.getLayoutParams() != null
                            && c.getLayoutParams().width == ViewGroup.LayoutParams.WRAP_CONTENT;
            if (c instanceof TextView && !isToggle) {
                ((TextView) c).setMinWidth(0);
                if (c.getPaddingLeft() > a.dp(18) || c.getPaddingRight() > a.dp(18)) {
                    c.setPadding(
                            Math.min(c.getPaddingLeft(), a.dp(12)),
                            c.getPaddingTop(),
                            Math.min(c.getPaddingRight(), a.dp(12)),
                            c.getPaddingBottom());
                }
                if (isBtnOrInput || isShortLabel) {
                    ((TextView) c).setSingleLine(true);
                    ((TextView) c).setEllipsize(TextUtils.TruncateAt.END);
                }
                ((TextView) c).setMaxWidth(maxInnerW);
            }
            if (c.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) c.getLayoutParams();
                // Transparent empty spacer View
                if (!(c instanceof TextView)
                        && !isToggle
                        && !(c instanceof ViewGroup)
                        && !(c instanceof ImageView)
                        && c.getBackground() == null
                        && (clp.width > a.dp(24) || clp.weight > 0f)) {
                    clp.width = 0;
                    clp.weight = 1f;
                    applyHorizontalMargins(
                            clp,
                            0,
                            Math.max(0, clp.topMargin),
                            i < visible.size() - 1 ? gap : 0,
                            Math.max(0, clp.bottomMargin));
                    c.setLayoutParams(clp);
                    continue;
                }
                if (isTwoColWithTrailingControl) {
                    if (i == 0) {
                        clp.width = 0;
                        clp.weight = 1f;
                    } else {
                        clp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                        clp.weight = 0f;
                        if (c instanceof TextView && !isToggle) {
                            TextView badge = (TextView) c;
                            badge.setSingleLine(true);
                            badge.setEllipsize(TextUtils.TruncateAt.END);
                            badge.setMaxWidth(Math.max(a.dp(72), (maxInnerW * 44) / 100));
                        }
                    }
                    applyHorizontalMargins(
                            clp,
                            0,
                            Math.max(0, clp.topMargin),
                            i < visible.size() - 1 ? gap : 0,
                            Math.max(0, clp.bottomMargin));
                    c.setLayoutParams(clp);
                    continue;
                }
                boolean keepFixed =
                        isShortLabel || shouldPreserveRowWidgetWidth(c, clp.width, maxFixedBadgePx);
                if (keepFixed) {
                    clp.weight = 0f;
                    if (clp.width > maxInnerW / 2) {
                        clp.width = maxInnerW / 2;
                    }
                } else {
                    clp.width = 0;
                    clp.weight = 1f;
                }
                applyHorizontalMargins(
                        clp,
                        0,
                        Math.max(0, clp.topMargin),
                        i < visible.size() - 1 ? gap : 0,
                        Math.max(0, clp.bottomMargin));
                c.setLayoutParams(clp);
            }
        }
    }

    private static boolean isPluginHorizontalButtonBar(LinearLayout row) {
        if (row.getOrientation() != LinearLayout.HORIZONTAL) return false;
        int n = row.getChildCount();
        if (n == 0 || n > 8) return false;
        int btnCount = 0;
        for (int i = 0; i < n; i++) {
            View c = row.getChildAt(i);
            int id = c.getId();
            if (id == android.R.id.button1
                    || id == android.R.id.button2
                    || id == android.R.id.button3) {
                return false;
            }
            if (isPluginToggleWidget(c)) return false;
            if (c instanceof Button) {
                btnCount++;
            } else if (c.getVisibility() == View.VISIBLE
                    && (c instanceof TextView
                            || c instanceof ViewGroup
                            || c instanceof ImageView
                            || c instanceof EditText)) {
                return false;
            }
        }
        return btnCount >= 1;
    }

    /**
     * Detects custom horizontal button bars built from clickable pill {@link TextView}s (used by
     * modern ConfigCenter JARs such as {@code [关闭] [刷新状态]} or {@code [确定]}).
     */
    private static boolean isClickableTextButtonRow(LinearLayout row) {
        if (row.getOrientation() != LinearLayout.HORIZONTAL) return false;
        if (row.hasOnClickListeners() || row.isClickable()) return false;
        int n = row.getChildCount();
        if (n == 0 || n > 4) return false;
        int actionCount = 0;
        for (int i = 0; i < n; i++) {
            View c = row.getChildAt(i);
            if (c.getVisibility() == View.GONE) continue;
            if (isPluginToggleWidget(c)) return false;
            if (c instanceof TextView && !(c instanceof EditText)) {
                String label = textOf((TextView) c);
                boolean looksLikeBtn =
                        c instanceof Button
                                || c.hasOnClickListeners()
                                || c.isClickable()
                                || isCancelLabel(label)
                                || isPrimaryActionLabel(label);
                if (!looksLikeBtn || label.isEmpty() || label.length() > 14) return false;
                actionCount++;
            } else if (c instanceof ViewGroup || c instanceof ImageView || c instanceof EditText) {
                return false;
            } else if (c.getBackground() != null) {
                // Non-transparent decorative dot/bar -> not a button bar!
                return false;
            }
        }
        return actionCount >= 1;
    }

    private static boolean isPrimaryActionLabel(String text) {
        if (text == null) return false;
        String t = text.trim();
        return "确定".equals(t)
                || "确认".equals(t)
                || "保存".equals(t)
                || "完成".equals(t)
                || "提交".equals(t)
                || "刷新".equals(t)
                || "刷新状态".equals(t)
                || "重试".equals(t)
                || "登录".equals(t)
                || "扫码登录".equals(t);
    }

    private static void stylePluginHorizontalButtonBar(
            MainActivity a, LinearLayout row, int maxInnerW) {
        STYLED_BUTTON_ROWS.add(row);
        row.setBackgroundColor(Color.TRANSPARENT);
        row.setMinimumWidth(0);
        row.setWeightSum(-1f);
        row.setPadding(0, a.dp(8), 0, a.dp(2));
        ViewGroup.LayoutParams rawLp = row.getLayoutParams();
        if (rawLp != null) {
            boolean nestedInConstrainedParent =
                    row.getParent() instanceof HorizontalScrollView
                            || row.getParent() instanceof RelativeLayout
                            || (row.getParent() instanceof LinearLayout
                                    && ((LinearLayout) row.getParent()).getOrientation()
                                            == LinearLayout.HORIZONTAL);
            if (!nestedInConstrainedParent) {
                rawLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            } else if (rawLp.width > maxInnerW) {
                rawLp.width = maxInnerW;
            }
            if (rawLp instanceof ViewGroup.MarginLayoutParams) {
                applyHorizontalMargins((ViewGroup.MarginLayoutParams) rawLp, 0, 0, 0, 0);
            }
            row.setLayoutParams(rawLp);
        }

        List<TextView> buttons = new ArrayList<>();
        for (int i = 0; i < row.getChildCount(); i++) {
            View c = row.getChildAt(i);
            if (c instanceof TextView
                    && !(c instanceof EditText)
                    && !isPluginToggleWidget(c)
                    && c.getVisibility() != View.GONE) {
                buttons.add((TextView) c);
            } else if (!isPluginToggleWidget(c) && !(c instanceof TextView)) {
                ViewGroup.LayoutParams slp = c.getLayoutParams();
                if (slp instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams lslp = (LinearLayout.LayoutParams) slp;
                    lslp.width = 0;
                    lslp.weight = 0f;
                    applyHorizontalMargins(lslp, 0, 0, 0, 0);
                    c.setLayoutParams(lslp);
                    c.setVisibility(View.GONE);
                }
            }
        }

        int btnH = a.dp(a.isTvDevice() ? 40 : 40);
        if (buttons.size() == 1) {
            TextView only = buttons.get(0);
            row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            only.setMinWidth(a.dp(104));
            only.setMinimumWidth(a.dp(104));
            only.setMaxWidth(maxInnerW);
            only.setMinHeight(btnH);
            only.setMinimumHeight(btnH);
            if (only.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) only.getLayoutParams();
                blp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                blp.height = btnH;
                blp.weight = 0f;
                applyHorizontalMargins(blp, 0, 0, 0, 0);
                only.setLayoutParams(blp);
            }
            only.setPadding(a.dp(22), 0, a.dp(22), 0);
            boolean primary = !isCancelLabel(textOf(only));
            applyIosActionCapsuleStyle(a, only, primary);
        } else if (buttons.size() > 3) {
            row.setOrientation(LinearLayout.VERTICAL);
            row.setGravity(Gravity.CENTER_HORIZONTAL);
            int vGap = a.dp(8);
            for (int i = 0; i < buttons.size(); i++) {
                TextView b = buttons.get(i);
                b.setMinWidth(0);
                b.setMinimumWidth(0);
                b.setMaxWidth(maxInnerW);
                b.setMinHeight(btnH);
                b.setMinimumHeight(btnH);
                if (b.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) b.getLayoutParams();
                    blp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    blp.height = btnH;
                    blp.weight = 0f;
                    applyHorizontalMargins(blp, 0, 0, 0, i < buttons.size() - 1 ? vGap : 0);
                    b.setLayoutParams(blp);
                }
                b.setPadding(a.dp(12), 0, a.dp(12), 0);
                boolean primary =
                        (i == buttons.size() - 1 && !isCancelLabel(textOf(b)))
                                || isPrimaryActionLabel(textOf(b));
                applyIosActionCapsuleStyle(a, b, primary);
            }
        } else if (buttons.size() > 1) {
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setWeightSum((float) buttons.size());
            int gap = a.dp(a.isTvDevice() ? 10 : 8);
            for (int i = 0; i < buttons.size(); i++) {
                TextView b = buttons.get(i);
                b.setMinWidth(0);
                b.setMinimumWidth(0);
                b.setMaxWidth(maxInnerW);
                b.setMinHeight(btnH);
                b.setMinimumHeight(btnH);
                if (b.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) b.getLayoutParams();
                    blp.width = 0;
                    blp.height = btnH;
                    blp.weight = 1f;
                    applyHorizontalMargins(blp, 0, 0, i < buttons.size() - 1 ? gap : 0, 0);
                    b.setLayoutParams(blp);
                }
                b.setPadding(a.dp(10), 0, a.dp(10), 0);
                boolean primary =
                        !isCancelLabel(textOf(b))
                                && (i == buttons.size() - 1 || isPrimaryActionLabel(textOf(b)));
                applyIosActionCapsuleStyle(a, b, primary);
            }
        }
    }

    private static boolean isCancelLabel(String text) {
        return text.contains("取消") || text.contains("关闭") || text.contains("返回");
    }

    private static void styleSpiderDriveRow(MainActivity a, LinearLayout row) {
        TextView accountBtn = null;
        TextView statusBtn = null;
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            if (!(child instanceof TextView)) continue;
            String label = textOf((TextView) child);
            if (isDriveStatusToggleLabel(label)) {
                if (statusBtn == null) statusBtn = (TextView) child;
            } else if (detectDriveKeyFromLabel(label) != null || accountBtn == null) {
                accountBtn = (TextView) child;
            }
        }
        if (accountBtn == null) return;
        String accountLabel = textOf(accountBtn);
        String statusLabel = statusBtn == null ? "" : textOf(statusBtn);
        AccountPanel.recordObservedSpiderRow(a, accountLabel, statusLabel);

        boolean loggedIn =
                accountLabel.contains("已登录")
                        || accountLabel.contains("已绑定")
                        || accountLabel.contains("已配置");
        boolean enabled = statusLabel.contains("启用中") || statusLabel.contains("已启用");

        boolean firstPass = STYLED_DRIVE_ROWS.add(row);
        boolean tv = a.isTvDevice();
        MobileTheme.Palette mp = tv ? null : MobileTheme.of(a);
        String rowStateKey =
                (tv ? "tv:" : (mp.isDark ? "d:" : "l:"))
                        + "row:"
                        + accountLabel
                        + "|"
                        + statusLabel;
        Drawable existingRowBg = row.getBackground();
        if (!(existingRowBg instanceof StyledSpiderButtonBg)
                || !rowStateKey.equals(((StyledSpiderButtonBg) existingRowBg).appliedKey)) {
            if (tv) {
                StyledSpiderButtonBg rowCard =
                        new StyledSpiderButtonBg(
                                rowStateKey,
                                GradientDrawable.Orientation.TOP_BOTTOM,
                                new int[] {0xc42e2e36, 0xc41e1e24});
                rowCard.setCornerRadius(a.dp(16));
                rowCard.setStroke(
                        Math.max(1, a.dp(0.8f)),
                        (loggedIn && enabled) ? 0x7a30d158 : (loggedIn ? 0x4830d158 : 0x24ffffff));
                row.setBackground(rowCard);
            } else {
                StyledSpiderButtonBg rowCard = new StyledSpiderButtonBg(rowStateKey);
                rowCard.setColor(mp.bgSubtle);
                rowCard.setCornerRadius(a.dp(16));
                rowCard.setStroke(
                        MobileTheme.hairlinePx(a),
                        (loggedIn && enabled) ? 0x7a10b981 : (loggedIn ? 0x4810b981 : mp.hairline));
                row.setBackground(rowCard);
            }
        }

        if (firstPass) {
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumWidth(0);
            row.setWeightSum(-1f);
            row.setPadding(a.dp(12), a.dp(8), a.dp(10), a.dp(8));

            ViewGroup.LayoutParams rawLp = row.getLayoutParams();
            if (rawLp != null) {
                rawLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                if (rawLp instanceof ViewGroup.MarginLayoutParams) {
                    applyHorizontalMargins((ViewGroup.MarginLayoutParams) rawLp, 0, 0, 0, a.dp(9));
                }
                row.setLayoutParams(rawLp);
            }

            accountBtn.setMinWidth(0);
            accountBtn.setMinimumWidth(0);
            accountBtn.setMinHeight(0);
            accountBtn.setMinimumHeight(0);
            if (accountBtn.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams leftLp =
                        (LinearLayout.LayoutParams) accountBtn.getLayoutParams();
                leftLp.width = 0;
                leftLp.weight = 1f;
                leftLp.height = a.dp(tv ? 42 : 38);
                applyHorizontalMargins(leftLp, 0, 0, statusBtn != null ? a.dp(10) : 0, 0);
                accountBtn.setLayoutParams(leftLp);
            }
            accountBtn.setPadding(a.dp(12), 0, a.dp(10), 0);

            if (statusBtn != null) {
                statusBtn.setMinWidth(0);
                statusBtn.setMinimumWidth(0);
                statusBtn.setMinHeight(0);
                statusBtn.setMinimumHeight(0);
                if (statusBtn.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams rightLp =
                            (LinearLayout.LayoutParams) statusBtn.getLayoutParams();
                    rightLp.width = a.dp(tv ? 86 : 74);
                    rightLp.weight = 0f;
                    rightLp.height = a.dp(tv ? 36 : 32);
                    applyHorizontalMargins(rightLp, 0, 0, 0, 0);
                    statusBtn.setLayoutParams(rightLp);
                }
                statusBtn.setPadding(a.dp(8), 0, a.dp(8), 0);
            }
        }

        ensureMobileTouchResponsive(a, row);
        ensureMobileTouchResponsive(a, accountBtn);
        if (statusBtn != null) ensureMobileTouchResponsive(a, statusBtn);
        applySpiderDriveAccountButton(a, accountBtn);
        if (statusBtn != null) applySpiderDriveStatusPill(a, statusBtn);
    }

    private static final Set<View> TOUCH_BRIDGED_VIEWS =
            Collections.newSetFromMap(new WeakHashMap<View, Boolean>());

    /**
     * TV spider dialogs (Pan.java, Wex, OK, PG) frequently mark clickable TextViews/rows {@code
     * focusableInTouchMode = true} or bind D-pad {@code OnKeyListener}s without click listeners. On
     * mobile touchscreens {@code focusableInTouchMode = true} swallows the first tap to move focus
     * instead of firing {@code performClick()}. Clearing touch-mode focusability on non-input views
     * makes every button and drive pill respond on the very first tap.
     */
    private static void ensureMobileTouchResponsive(MainActivity a, View v) {
        if (a == null
                || v == null
                || a.isTvDevice()
                || v instanceof EditText
                || v instanceof android.webkit.WebView
                || v instanceof android.widget.AbsListView
                || v instanceof Spinner) {
            return;
        }
        if (v.isFocusableInTouchMode()) {
            v.setFocusableInTouchMode(false);
        }
        if (!v.hasOnClickListeners()
                && !(v instanceof ViewGroup && !(v instanceof LinearLayout))
                && TOUCH_BRIDGED_VIEWS.add(v)
                && hasAttachedOnKeyListener(v)) {
            v.setClickable(true);
            v.setOnClickListener(
                    clicked -> {
                        try {
                            clicked.dispatchKeyEvent(
                                    new KeyEvent(
                                            KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER));
                            clicked.dispatchKeyEvent(
                                    new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER));
                        } catch (Throwable ignored) {
                        }
                    });
        }
    }

    private static boolean hasAttachedOnKeyListener(View v) {
        if (v == null) return false;
        try {
            Field liField = View.class.getDeclaredField("mListenerInfo");
            liField.setAccessible(true);
            Object li = liField.get(v);
            if (li == null) return false;
            Field klField = li.getClass().getDeclaredField("mOnKeyListener");
            klField.setAccessible(true);
            return klField.get(li) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void refreshSpiderButtonStates(MainActivity a, ViewGroup root) {
        if (root == null) return;
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof LinearLayout && isSpiderDriveRow((LinearLayout) child)) {
                styleSpiderDriveRow(a, (LinearLayout) child);
            } else if (child instanceof LinearLayout && STYLED_BUTTON_ROWS.contains(child)) {
                int maxW = child.getWidth() > a.dp(140) ? child.getWidth() : a.dp(460);
                stylePluginHorizontalButtonBar(a, (LinearLayout) child, maxW);
            } else if (child instanceof ListView) {
                ListView lv = (ListView) child;
                int maxW = lv.getWidth() > a.dp(140) ? lv.getWidth() : a.dp(460);
                for (int j = 0; j < lv.getChildCount(); j++) {
                    styleListItem(a, lv.getChildAt(j), maxW);
                }
            } else if (isPluginToggleWidget(child)) {
                styleCompoundToggle(a, child);
            } else if (child instanceof Button) {
                Button btn = (Button) child;
                int id = btn.getId();
                if (id != android.R.id.button1
                        && id != android.R.id.button2
                        && id != android.R.id.button3) {
                    applyIosActionCapsuleStyle(a, btn, false);
                }
            } else if (child instanceof ViewGroup) {
                refreshSpiderButtonStates(a, (ViewGroup) child);
            }
        }
    }

    /** Mobile Day/Night & TV native capsule switch drawable for third-party Switch / Toggle. */
    static final class PluginToggleCapsuleDrawable extends Drawable {
        private final MainActivity activity;
        private final WeakReference<View> ownerRef;
        private final boolean hasTextLabel;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF trackRect = new RectF();

        PluginToggleCapsuleDrawable(MainActivity a, View owner, boolean hasTextLabel) {
            this.activity = a;
            this.ownerRef = new WeakReference<>(owner);
            this.hasTextLabel = hasTextLabel;
            strokePaint.setStyle(Paint.Style.STROKE);
        }

        private float dpPx(float dp) {
            return activity != null ? Math.max(1f, activity.dp(dp)) : Math.max(1f, dp);
        }

        @Override
        public boolean isStateful() {
            return true;
        }

        @Override
        protected boolean onStateChange(int[] state) {
            invalidateSelf();
            return true;
        }

        private boolean isStateChecked() {
            int[] st = getState();
            if (st != null) {
                for (int s : st) {
                    if (s == android.R.attr.state_checked) return true;
                }
            }
            View v = ownerRef.get();
            if (v instanceof Checkable) return ((Checkable) v).isChecked();
            return false;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            boolean checked = isStateChecked();
            boolean tv = activity != null && activity.isTvDevice();
            MobileTheme.Palette mp = tv || activity == null ? null : MobileTheme.of(activity);
            if (hasTextLabel) {
                float outerR = dpPx(12f);
                rect.set(b.left + 1, b.top + 1, b.right - 1, b.bottom - 1);
                fillPaint.setColor(tv ? 0x18ffffff : mp.bgSubtle);
                canvas.drawRoundRect(rect, outerR, outerR, fillPaint);
                strokePaint.setStrokeWidth(dpPx(0.8f));
                strokePaint.setColor(tv ? 0x28ffffff : mp.hairline);
                canvas.drawRoundRect(rect, outerR, outerR, strokePaint);
                float trackW = dpPx(44f);
                float trackH = dpPx(26f);
                float px = b.right - dpPx(12f) - trackW;
                float py = b.top + (b.height() - trackH) * 0.5f;
                trackRect.set(px, py, px + trackW, py + trackH);
                drawTrack(canvas, trackRect, checked, tv, mp);
            } else {
                float trackW = Math.min(b.width(), dpPx(46f));
                float trackH = Math.min(b.height(), dpPx(26f));
                float px = b.left + (b.width() - trackW) * 0.5f;
                float py = b.top + (b.height() - trackH) * 0.5f;
                trackRect.set(px, py, px + trackW, py + trackH);
                drawTrack(canvas, trackRect, checked, tv, mp);
            }
        }

        private void drawTrack(
                Canvas canvas, RectF box, boolean checked, boolean tv, MobileTheme.Palette mp) {
            float r = box.height() * 0.5f;
            int onBg = tv ? 0xff30d158 : (mp != null ? mp.accent : 0xff007aff);
            int offBg = tv ? 0xa63a3a42 : (mp != null && mp.isDark ? 0xff343946 : 0xffcfd6e2);
            fillPaint.setColor(checked ? onBg : offBg);
            canvas.drawRoundRect(box, r, r, fillPaint);
            float thumbR = Math.max(dpPx(6f), box.height() * 0.40f);
            float pad = (box.height() - thumbR * 2f) * 0.5f;
            float cx = checked ? (box.right - pad - thumbR) : (box.left + pad + thumbR);
            float cy = box.centerY();
            thumbPaint.setColor(Color.WHITE);
            canvas.drawCircle(cx, cy, thumbR, thumbPaint);
        }

        @Override
        public void setAlpha(int alpha) {}

        @Override
        public void setColorFilter(ColorFilter colorFilter) {}

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static void styleCompoundToggle(MainActivity a, View v) {
        if (a == null || v == null) return;
        boolean tv = a.isTvDevice();
        MobileTheme.Palette mp = tv ? null : MobileTheme.of(a);
        int textCol = tv ? 0xfff5f5f7 : mp.textPrimary;
        int accentCol = tv ? 0xff0a84ff : mp.accent;
        int mutedCol = tv ? 0x99ffffff : mp.textTertiary;

        if (v instanceof CheckBox || v instanceof RadioButton) {
            CompoundButton cb = (CompoundButton) v;
            cb.setTextColor(textCol);
            cb.setTextSize(14f);
            cb.setMinHeight(a.dp(40));
            cb.setMinimumHeight(a.dp(40));
            cb.setGravity(Gravity.CENTER_VERTICAL);
            if (Build.VERSION.SDK_INT >= 21) {
                ColorStateList tint =
                        new ColorStateList(
                                new int[][] {
                                    new int[] {android.R.attr.state_checked}, new int[] {}
                                },
                                new int[] {accentCol, mutedCol});
                cb.setButtonTintList(tint);
            }
            return;
        }

        if (v instanceof CompoundButton) {
            CompoundButton cb = (CompoundButton) v;
            String label = textOf(cb);
            boolean hasLabel = !label.isEmpty() && !isGenericToggleLabel(label);
            cb.setButtonDrawable(new ColorDrawable(Color.TRANSPARENT));
            if (cb instanceof Switch) {
                Switch sw = (Switch) cb;
                GradientDrawable empty = new GradientDrawable();
                empty.setColor(Color.TRANSPARENT);
                empty.setSize(0, 0);
                sw.setThumbDrawable(empty);
                sw.setTrackDrawable(empty);
                sw.setShowText(false);
            }
            if (!hasLabel) {
                int pillW = a.dp(50);
                int pillH = a.dp(30);
                cb.setTextColor(Color.TRANSPARENT);
                cb.setMinWidth(pillW);
                cb.setMinimumWidth(pillW);
                cb.setMinHeight(pillH);
                cb.setMinimumHeight(pillH);
                cb.setPadding(0, 0, 0, 0);
                ViewGroup.LayoutParams lp = cb.getLayoutParams();
                if (lp != null) {
                    lp.width = pillW;
                    lp.height = pillH;
                    if (lp instanceof LinearLayout.LayoutParams) {
                        ((LinearLayout.LayoutParams) lp).weight = 0f;
                        ((LinearLayout.LayoutParams) lp).gravity = Gravity.CENTER_VERTICAL;
                    }
                    cb.setLayoutParams(lp);
                }
            } else {
                cb.setTextColor(textCol);
                cb.setTextSize(14f);
                cb.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                cb.setPadding(a.dp(12), a.dp(8), a.dp(68), a.dp(8));
                cb.setMinHeight(a.dp(42));
                cb.setMinimumHeight(a.dp(42));
            }
            if (!(cb.getBackground() instanceof PluginToggleCapsuleDrawable)) {
                cb.setBackground(new PluginToggleCapsuleDrawable(a, cb, hasLabel));
            }
            UiCompat.setDefaultFocusHighlightEnabled(cb, false);
            if (Build.VERSION.SDK_INT >= 21) {
                cb.setStateListAnimator(null);
                cb.setElevation(0f);
            }
            return;
        }

        if (v instanceof CheckedTextView) {
            CheckedTextView ctv = (CheckedTextView) v;
            ctv.setTextColor(textCol);
            ctv.setTextSize(14.5f);
            ctv.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            ctv.setMinHeight(a.dp(46));
            ctv.setMinimumHeight(a.dp(46));
            ctv.setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8));
            if (Build.VERSION.SDK_INT >= 21) {
                ctv.setCheckMarkTintList(ColorStateList.valueOf(accentCol));
            }
        }
    }

    private static void styleSpinner(MainActivity a, Spinner sp) {
        if (a == null || sp == null) return;
        boolean tv = a.isTvDevice();
        MobileTheme.Palette mp = tv ? null : MobileTheme.of(a);
        sp.setMinimumHeight(a.dp(40));
        if (!tv) {
            sp.setBackground(MobileTheme.subtleBg(a, 10));
            sp.setPadding(a.dp(10), a.dp(6), a.dp(10), a.dp(6));
        }
        View selected = sp.getSelectedView();
        if (selected instanceof TextView) {
            ((TextView) selected).setTextColor(tv ? 0xfff5f5f7 : mp.textPrimary);
        }
    }

    private static void styleSeekBar(MainActivity a, SeekBar sb) {
        if (a == null || sb == null || Build.VERSION.SDK_INT < 21) return;
        boolean tv = a.isTvDevice();
        int accent = tv ? 0xff0a84ff : MobileTheme.of(a).accent;
        sb.setThumbTintList(ColorStateList.valueOf(accent));
        sb.setProgressTintList(ColorStateList.valueOf(accent));
    }

    private static final class StyledSpiderButtonBg extends GradientDrawable {
        final String appliedKey;

        StyledSpiderButtonBg(String appliedKey) {
            this.appliedKey = appliedKey;
        }

        StyledSpiderButtonBg(String appliedKey, Orientation orientation, int[] colors) {
            super(orientation, colors);
            this.appliedKey = appliedKey;
        }
    }

    private static final class StyledSpiderStateBg extends StateListDrawable {
        final String appliedKey;

        StyledSpiderStateBg(String appliedKey, Drawable normal, Drawable focused) {
            this.appliedKey = appliedKey;
            addState(new int[] {android.R.attr.state_focused}, focused);
            addState(new int[] {android.R.attr.state_pressed}, focused);
            addState(new int[] {}, normal);
        }
    }

    private static Drawable buildStatefulPill(
            MainActivity a,
            String stateKey,
            int radiusPx,
            int normalFill,
            int normalStroke,
            float normalStrokeDp,
            int focusFill,
            int focusStroke) {
        GradientDrawable normal = new GradientDrawable();
        normal.setShape(GradientDrawable.RECTANGLE);
        normal.setCornerRadius(radiusPx);
        normal.setColor(normalFill);
        if (normalStroke != 0) normal.setStroke(Math.max(1, a.dp(normalStrokeDp)), normalStroke);

        GradientDrawable focused = new GradientDrawable();
        focused.setShape(GradientDrawable.RECTANGLE);
        focused.setCornerRadius(radiusPx);
        focused.setColor(focusFill);
        focused.setStroke(Math.max(2, a.dp(2f)), focusStroke);

        return new StyledSpiderStateBg(stateKey, normal, focused);
    }

    private static boolean hasAppliedKey(Drawable existing, String stateKey) {
        if (existing instanceof StyledSpiderStateBg) {
            return stateKey.equals(((StyledSpiderStateBg) existing).appliedKey);
        }
        return existing instanceof StyledSpiderButtonBg
                && stateKey.equals(((StyledSpiderButtonBg) existing).appliedKey);
    }

    private static void applySpiderDriveAccountButton(MainActivity a, TextView btn) {
        String label = textOf(btn);
        boolean tv = a.isTvDevice();
        MobileTheme.Palette mp = tv ? null : MobileTheme.of(a);
        String stateKey = (tv ? "tv:" : (mp.isDark ? "d:" : "l:")) + "acct:" + label;
        if (hasAppliedKey(btn.getBackground(), stateKey)) {
            return;
        }
        boolean loggedIn = label.contains("已登录") || label.contains("已绑定") || label.contains("已配置");

        Drawable bg =
                buildStatefulPill(
                        a,
                        stateKey,
                        a.dp(11),
                        tv
                                ? (loggedIn ? 0x1c30d158 : 0x10ffffff)
                                : (loggedIn ? 0x2210b981 : mp.bgCard),
                        tv
                                ? (loggedIn ? 0x4230d158 : 0x16ffffff)
                                : (loggedIn ? 0x5210b981 : mp.hairline),
                        0.6f,
                        tv
                                ? (loggedIn ? 0x4230d158 : 0x36ffffff)
                                : (loggedIn ? 0x3810b981 : mp.bgPressed),
                        tv ? 0xffffffff : mp.accent);

        btn.setAllCaps(false);
        btn.setIncludeFontPadding(false);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        btn.setTypeface(null, Typeface.BOLD);
        btn.setTextSize(13.5f);
        btn.setTextColor(tv ? (loggedIn ? 0xffffffff : 0xe6f5f5f7) : mp.textPrimary);
        UiCompat.setDefaultFocusHighlightEnabled(btn, false);
        if (Build.VERSION.SDK_INT >= 21) {
            btn.setStateListAnimator(null);
            btn.setElevation(0f);
        }
        btn.setBackground(bg);
    }

    private static void applySpiderDriveStatusPill(MainActivity a, TextView btn) {
        String label = textOf(btn);
        boolean tv = a.isTvDevice();
        MobileTheme.Palette mp = tv ? null : MobileTheme.of(a);
        String stateKey = (tv ? "tv:" : (mp.isDark ? "d:" : "l:")) + "pill:" + label;
        if (hasAppliedKey(btn.getBackground(), stateKey)) {
            return;
        }
        boolean enabled = label.contains("启用中") || label.contains("已启用");

        Drawable bg =
                buildStatefulPill(
                        a,
                        stateKey,
                        a.dp(999),
                        tv
                                ? (enabled ? 0x3330d158 : 0xa63a3a42)
                                : (enabled ? 0x2810b981 : mp.bgCard),
                        tv
                                ? (enabled ? 0x7330d158 : 0x24ffffff)
                                : (enabled ? 0x6010b981 : mp.hairline),
                        0.6f,
                        tv
                                ? (enabled ? 0x6630d158 : 0xd04f5564)
                                : (enabled ? 0x4010b981 : mp.bgPressed),
                        tv ? 0xffffffff : mp.accent);

        btn.setAllCaps(false);
        btn.setIncludeFontPadding(false);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setGravity(Gravity.CENTER);
        btn.setTypeface(null, Typeface.BOLD);
        btn.setTextSize(tv ? 12.5f : 11.8f);
        btn.setTextColor(
                tv
                        ? (enabled ? 0xff4ade80 : 0xd9f5f5f7)
                        : (enabled ? (mp.isDark ? 0xff4ade80 : 0xff059669) : mp.textSecondary));
        UiCompat.setDefaultFocusHighlightEnabled(btn, false);
        if (Build.VERSION.SDK_INT >= 21) {
            btn.setStateListAnimator(null);
            btn.setElevation(0f);
        }
        btn.setBackground(bg);
    }

    private static void applyIosActionCapsuleStyle(
            MainActivity a, TextView btn, boolean highlightPrimary) {
        String label = textOf(btn);
        boolean tv = a.isTvDevice();
        MobileTheme.Palette mp = tv ? null : MobileTheme.of(a);
        String stateKey =
                (tv ? "tv:" : (mp.isDark ? "d:" : "l:"))
                        + (highlightPrimary ? "pri:" : "sec:")
                        + label;
        if (hasAppliedKey(btn.getBackground(), stateKey)) {
            return;
        }

        boolean positive = label.contains("已登录") || label.contains("启用中") || label.contains("已启用");
        boolean cancel = isCancelLabel(label);

        int fill;
        int stroke;
        int focusFill;
        int textCol;
        if (!tv) {
            if (highlightPrimary && !cancel) {
                fill = mp.accent;
                stroke = 0x00000000;
                focusFill = MobileTheme.withAlpha(mp.accent, 0xD8);
                textCol = mp.accentOnFill;
            } else if (positive) {
                fill = MobileTheme.withAlpha(0xFF10B981, mp.isDark ? 0x33 : 0x1E);
                stroke = MobileTheme.withAlpha(0xFF10B981, 0x70);
                focusFill = MobileTheme.withAlpha(0xFF10B981, 0x48);
                textCol = mp.isDark ? 0xff4ade80 : 0xff059669;
            } else if (cancel) {
                fill = mp.bgSubtle;
                stroke = mp.hairline;
                focusFill = mp.bgPressed;
                textCol = mp.textPrimary;
            } else {
                fill = MobileTheme.withAlpha(mp.accent, mp.isDark ? 0x26 : 0x18);
                stroke = MobileTheme.withAlpha(mp.accent, 0x55);
                focusFill = MobileTheme.withAlpha(mp.accent, 0x40);
                textCol = mp.accent;
            }
        } else if (highlightPrimary && !cancel) {
            fill = 0xfff5f5f7;
            stroke = 0x00000000;
            focusFill = 0xffffffff;
            textCol = 0xff111114;
        } else if (positive) {
            fill = 0x3330d158;
            stroke = 0x7330d158;
            focusFill = 0x6630d158;
            textCol = 0xff4ade80;
        } else if (cancel) {
            fill = 0x8c3a3a42;
            stroke = 0x26ffffff;
            focusFill = 0xcc505664;
            textCol = 0xe6f5f5f7;
        } else {
            fill = 0x280a84ff;
            stroke = 0x660a84ff;
            focusFill = 0x5c0a84ff;
            textCol = 0xff82c4ff;
        }

        Drawable bg =
                buildStatefulPill(
                        a,
                        stateKey,
                        a.dp(999),
                        fill,
                        stroke,
                        0.8f,
                        focusFill,
                        highlightPrimary && !cancel ? (tv ? 0xff0a84ff : mp.accent) : 0xffffffff);

        btn.setAllCaps(false);
        btn.setIncludeFontPadding(false);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setGravity(Gravity.CENTER);
        btn.setTypeface(null, Typeface.BOLD);
        btn.setTextSize(13.5f);
        btn.setTextColor(textCol);
        UiCompat.setDefaultFocusHighlightEnabled(btn, false);
        if (Build.VERSION.SDK_INT >= 21) {
            btn.setStateListAnimator(null);
            btn.setElevation(0f);
        }
        btn.setBackground(bg);
    }

    private static void styleGenericPluginButton(
            MainActivity a, Button btn, boolean inHScroll, boolean inHorizontalRow) {
        if (isPluginToggleWidget(btn)) {
            styleCompoundToggle(a, btn);
            return;
        }
        int id = btn.getId();
        if (id == android.R.id.button1
                || id == android.R.id.button2
                || id == android.R.id.button3) {
            return;
        }
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setMinHeight(a.dp(38));
        btn.setMinimumHeight(a.dp(38));
        if (shouldExpandToMatchParent(inHScroll, inHorizontalRow)) {
            ViewGroup.LayoutParams lp = btn.getLayoutParams();
            if (lp != null && lp.width > 0) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                btn.setLayoutParams(lp);
            }
        }
        btn.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
        applyIosActionCapsuleStyle(a, btn, isPrimaryActionLabel(textOf(btn)));
    }

    private static void styleAlertButtonBar(
            MainActivity a, ViewGroup cardRoot, int maxInnerW, int alertChildPadH) {
        int[] ids = {android.R.id.button3, android.R.id.button2, android.R.id.button1};
        List<Button> visibleBtns = new ArrayList<>();
        ViewGroup bar = null;
        for (int id : ids) {
            View found = cardRoot.findViewById(id);
            if (!(found instanceof Button) || found.getVisibility() != View.VISIBLE) continue;
            Button b = (Button) found;
            visibleBtns.add(b);
            if (bar == null && b.getParent() instanceof ViewGroup) {
                bar = (ViewGroup) b.getParent();
            }
        }
        if (visibleBtns.isEmpty()) return;
        boolean multi = visibleBtns.size() >= 2;
        if (bar != null) {
            boolean directAlertChild = bar.getParent() == cardRoot && alertChildPadH > 0;
            int padH = directAlertChild ? alertChildPadH : 0;
            bar.setPadding(padH, a.dp(10), padH, 0);
            bar.setBackgroundColor(Color.TRANSPARENT);
            bar.setMinimumWidth(0);
            ViewGroup.LayoutParams plp = bar.getLayoutParams();
            if (plp != null && plp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                plp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                bar.setLayoutParams(plp);
            }
            if (bar instanceof LinearLayout) {
                LinearLayout llBar = (LinearLayout) bar;
                llBar.setWeightSum(-1f);
                llBar.setOrientation(
                        visibleBtns.size() >= 3 && maxInnerW < a.dp(290)
                                ? LinearLayout.VERTICAL
                                : LinearLayout.HORIZONTAL);
                llBar.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            }
            for (int i = 0; i < bar.getChildCount(); i++) {
                View sibling = bar.getChildAt(i);
                if (!(sibling instanceof Button)
                        && sibling.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams slp =
                            (LinearLayout.LayoutParams) sibling.getLayoutParams();
                    slp.width = 0;
                    slp.weight = multi ? 0f : 1f;
                    sibling.setLayoutParams(slp);
                    sibling.setVisibility(multi ? View.GONE : View.INVISIBLE);
                }
            }
        }
        boolean verticalBar =
                bar instanceof LinearLayout
                        && ((LinearLayout) bar).getOrientation() == LinearLayout.VERTICAL;
        int gap = a.dp(8);
        boolean tv = a.isTvDevice();
        MobileTheme.Palette mp = tv ? null : MobileTheme.of(a);
        for (int i = 0; i < visibleBtns.size(); i++) {
            Button b = visibleBtns.get(i);
            int id = b.getId();
            boolean primary = (id == android.R.id.button1);
            int fill =
                    tv ? (primary ? 0xff0a84ff : 0x8c3a3a42) : (primary ? mp.accent : mp.bgSubtle);
            int stroke = tv ? (primary ? 0 : 0x26ffffff) : (primary ? 0 : mp.hairline);
            int focusFill =
                    tv
                            ? (primary ? 0xff309cff : 0xcc505664)
                            : (primary ? MobileTheme.withAlpha(mp.accent, 0xD8) : mp.bgPressed);
            Drawable pill =
                    buildStatefulPill(
                            a,
                            (tv ? "tv:" : (mp.isDark ? "d:" : "l:")) + "alert:" + id,
                            a.dp(999),
                            fill,
                            stroke,
                            0.8f,
                            focusFill,
                            tv ? 0xffffffff : mp.accent);
            b.setAllCaps(false);
            b.setIncludeFontPadding(false);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setTypeface(null, Typeface.BOLD);
            b.setTextSize(13.5f);
            b.setGravity(Gravity.CENTER);
            b.setTextColor(
                    tv
                            ? (primary ? Color.WHITE : 0xe6f5f5f7)
                            : (primary ? mp.accentOnFill : mp.textPrimary));
            b.setMinHeight(a.dp(40));
            b.setMinimumHeight(a.dp(40));
            b.setMinWidth(multi ? 0 : a.dp(108));
            b.setMinimumWidth(multi ? 0 : a.dp(108));
            b.setMaxWidth(maxInnerW);
            b.setPadding(a.dp(multi ? 12 : 22), a.dp(6), a.dp(multi ? 12 : 22), a.dp(6));
            UiCompat.setDefaultFocusHighlightEnabled(b, false);
            if (Build.VERSION.SDK_INT >= 21) {
                b.setStateListAnimator(null);
                b.setElevation(0f);
            }
            b.setBackground(pill);
            ViewGroup.LayoutParams lp = b.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) lp;
                if (verticalBar) {
                    blp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    blp.height = a.dp(40);
                    blp.weight = 0f;
                    applyHorizontalMargins(blp, 0, i == 0 ? a.dp(2) : gap, 0, 0);
                } else if (multi) {
                    blp.width = 0;
                    blp.height = a.dp(40);
                    blp.weight = 1f;
                    applyHorizontalMargins(blp, i == 0 ? 0 : gap, a.dp(2), 0, 0);
                } else {
                    blp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                    blp.height = a.dp(40);
                    blp.weight = 0f;
                    blp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
                    applyHorizontalMargins(blp, a.dp(8), a.dp(2), 0, 0);
                }
                b.setLayoutParams(blp);
            } else if (lp instanceof ViewGroup.MarginLayoutParams) {
                applyHorizontalMargins((ViewGroup.MarginLayoutParams) lp, a.dp(8), a.dp(2), 0, 0);
                b.setLayoutParams(lp);
            }
        }
    }

    private static void stylePluginTextView(
            MainActivity a,
            TextView tv,
            String resName,
            boolean inHScroll,
            boolean inHorizontalRow) {
        if (shouldExpandToMatchParent(inHScroll, inHorizontalRow)) {
            ViewGroup.LayoutParams lp = tv.getLayoutParams();
            if (lp != null && lp.width > a.dp(72)) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                tv.setLayoutParams(lp);
            }
        }
        boolean isTv = a.isTvDevice();
        MobileTheme.Palette mp = isTv ? null : MobileTheme.of(a);
        boolean isAlertTitle = "alertTitle".equals(resName) || tv.getId() == android.R.id.title;
        if (isAlertTitle) {
            tv.setTextSize(isTv ? 15f : 16.5f);
            tv.setTypeface(null, Typeface.BOLD);
            tv.setTextColor(isTv ? 0xfff5f5f7 : mp.textPrimary);
            tv.setSingleLine(false);
            tv.setMaxLines(2);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setLineSpacing(a.dp(2), 1f);
            tv.setPadding(a.dp(2), a.dp(2), a.dp(2), a.dp(10));
            return;
        }
        String label = textOf(tv);
        if (!isTv
                && !inHorizontalRow
                && !label.isEmpty()
                && label.length() <= 14
                && (tv.hasOnClickListeners() || tv.isClickable())
                && (isCancelLabel(label) || isPrimaryActionLabel(label))) {
            tv.setMinHeight(a.dp(38));
            tv.setMinimumHeight(a.dp(38));
            tv.setPadding(a.dp(18), a.dp(6), a.dp(18), a.dp(6));
            applyIosActionCapsuleStyle(a, tv, isPrimaryActionLabel(label) && !isCancelLabel(label));
            return;
        }
        boolean isChevron = isChevronLabel(label);
        if (!isTv) {
            if (tv.getId() == android.R.id.message) {
                tv.setTextColor(mp.textSecondary);
                tv.setTextSize(14f);
                tv.setLineSpacing(a.dp(3), 1f);
            } else {
                int adaptive =
                        resolveAdaptiveTextColor(
                                tv.getCurrentTextColor(),
                                hasOpaqueColoredBackground(tv),
                                mp.isDark,
                                isChevron,
                                mp.textPrimary,
                                mp.textSecondary,
                                mp.textTertiary);
                if (adaptive != tv.getCurrentTextColor()) {
                    tv.setTextColor(adaptive);
                }
            }
            return;
        }
        int adaptiveTv =
                resolveAdaptiveTextColor(
                        tv.getCurrentTextColor(),
                        hasOpaqueColoredBackground(tv),
                        true,
                        isChevron,
                        0xe6f5f5f7,
                        0xd9ebebf5,
                        0x80ebebf5);
        if (tv.getId() == android.R.id.message) {
            tv.setTextColor(0xd9ebebf5);
            tv.setTextSize(13.5f);
            tv.setLineSpacing(a.dp(3), 1f);
        } else if (adaptiveTv != tv.getCurrentTextColor()) {
            tv.setTextColor(adaptiveTv);
        }
    }

    private static void styleEditText(
            MainActivity a, EditText input, boolean inHScroll, boolean inHorizontalRow) {
        if (shouldExpandToMatchParent(inHScroll, inHorizontalRow)) {
            ViewGroup.LayoutParams lp = input.getLayoutParams();
            if (lp != null && lp.width > 0) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                input.setLayoutParams(lp);
            }
        }
        if (!a.isTvDevice()) {
            MobileTheme.Palette mp = MobileTheme.of(a);
            input.setBackground(MobileTheme.subtleBg(a, 12));
            input.setTextColor(mp.textPrimary);
            input.setHintTextColor(mp.textTertiary);
            input.setTextSize(14f);
            input.setPadding(a.dp(14), a.dp(11), a.dp(14), a.dp(11));
            return;
        }
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setCornerRadius(a.dp(14));
        gd.setColor(0x992c2c34);
        gd.setStroke(Math.max(1, a.dp(0.8f)), 0x36ffffff);
        input.setBackground(gd);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(0x73ebebf5);
        input.setTextSize(14f);
        input.setPadding(a.dp(14), a.dp(11), a.dp(14), a.dp(11));
        if (a.isTvDevice() && !inHScroll && !inHorizontalRow) {
            TvQrInputHelper.attachToExistingPluginEditText(a, input);
        }
    }

    private static void styleQrOrIconImageView(
            MainActivity a, ImageView iv, String resName, int winH) {
        if ("icon".equals(resName) || iv.getId() == android.R.id.icon) {
            if (iv.getDrawable() == null) iv.setVisibility(View.GONE);
            return;
        }
        ViewGroup.LayoutParams lp = iv.getLayoutParams();
        int w = lp != null && lp.width > 0 ? lp.width : iv.getMeasuredWidth();
        int h = lp != null && lp.height > 0 ? lp.height : iv.getMeasuredHeight();
        boolean likelyQr =
                (w >= a.dp(105) && h >= a.dp(105))
                        || (iv.getDrawable() != null
                                && iv.getDrawable().getIntrinsicWidth() >= 130
                                && Math.abs(
                                                iv.getDrawable().getIntrinsicWidth()
                                                        - iv.getDrawable().getIntrinsicHeight())
                                        <= 36);
        if (likelyQr) {
            DriveAppHandoff.bindPluginQr(a, iv);
            boolean tv = a.isTvDevice();
            int maxQr = resolveMaxQrSizePx(winH, a.dp(tv ? 132 : 148), a.dp(tv ? 168 : 196), tv);
            if (lp != null) {
                lp.width = maxQr;
                lp.height = maxQr;
                if (lp instanceof LinearLayout.LayoutParams) {
                    ((LinearLayout.LayoutParams) lp).gravity = Gravity.CENTER_HORIZONTAL;
                    ((LinearLayout.LayoutParams) lp).topMargin = a.dp(tv ? 8 : 10);
                    ((LinearLayout.LayoutParams) lp).bottomMargin = a.dp(tv ? 10 : 14);
                } else if (lp instanceof FrameLayout.LayoutParams) {
                    FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) lp;
                    flp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                    flp.topMargin = Math.max(flp.topMargin, a.dp(tv ? 6 : 8));
                    flp.bottomMargin = Math.max(flp.bottomMargin, a.dp(tv ? 10 : 14));
                }
                iv.setLayoutParams(lp);
            }
            GradientDrawable qrPad = new GradientDrawable();
            qrPad.setShape(GradientDrawable.RECTANGLE);
            qrPad.setCornerRadius(a.dp(16));
            qrPad.setColor(Color.WHITE);
            iv.setBackground(qrPad);
            int qPad = a.dp(tv ? 10 : 12);
            iv.setPadding(qPad, qPad, qPad, qPad);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);

            // Issue #224: If a spider places QR + tip TextView directly inside the same
            // FrameLayout (causing text to overlap the QR scan area), separate the text below QR.
            if (iv.getParent() instanceof FrameLayout) {
                FrameLayout parentFl = (FrameLayout) iv.getParent();
                if (parentFl.getChildCount() >= 2) {
                    int qrTop =
                            lp instanceof FrameLayout.LayoutParams
                                    ? ((FrameLayout.LayoutParams) lp).topMargin
                                    : 0;
                    int safeTextTop = qrTop + maxQr + a.dp(14);
                    for (int i = 0; i < parentFl.getChildCount(); i++) {
                        View sibling = parentFl.getChildAt(i);
                        if (sibling == iv || !(sibling instanceof TextView)) continue;
                        ViewGroup.LayoutParams slp = sibling.getLayoutParams();
                        if (slp instanceof FrameLayout.LayoutParams) {
                            FrameLayout.LayoutParams sflp = (FrameLayout.LayoutParams) slp;
                            sflp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                            if (sflp.topMargin < safeTextTop) {
                                sflp.topMargin = safeTextTop;
                                sibling.setLayoutParams(sflp);
                            }
                        }
                    }
                }
            }
        }
    }

    private static void styleListView(final MainActivity a, ListView lv, int maxInnerW) {
        boolean tv = a.isTvDevice();
        MobileTheme.Palette mp = tv ? null : MobileTheme.of(a);
        if (STYLED_LIST_VIEWS.add(lv)) {
            lv.setBackgroundColor(Color.TRANSPARENT);
            lv.setCacheColorHint(Color.TRANSPARENT);
            lv.setDivider(new ColorDrawable(tv ? 0x18ffffff : mp.hairline));
            lv.setDividerHeight(1);
            lv.setSelector(new ColorDrawable(tv ? 0x1cffffff : mp.bgPressed));
        }
        int rowMaxW = lv.getWidth() > a.dp(120) ? lv.getWidth() : maxInnerW;
        for (int i = 0; i < lv.getChildCount(); i++) {
            styleListItem(a, lv.getChildAt(i), rowMaxW);
        }
    }

    private static void styleListItem(MainActivity a, View child, int maxInnerW) {
        if (child == null) return;
        boolean inHorizontalRow =
                (child.getParent() instanceof LinearLayout
                                && ((LinearLayout) child.getParent()).getOrientation()
                                        == LinearLayout.HORIZONTAL)
                        || child.getParent() instanceof RelativeLayout;
        clampOversizedBounds(a, child, maxInnerW, a.windowHeight(), inHorizontalRow);
        if (child instanceof LinearLayout && isSpiderDriveRow((LinearLayout) child)) {
            styleSpiderDriveRow(a, (LinearLayout) child);
            return;
        }
        if (child instanceof LinearLayout
                && ((LinearLayout) child).getOrientation() == LinearLayout.HORIZONTAL
                && ((LinearLayout) child).getChildCount() >= 1) {
            normalizeHorizontalOverflowRow(a, (LinearLayout) child, maxInnerW);
        }
        if (child instanceof RelativeLayout && ((RelativeLayout) child).getChildCount() >= 2) {
            normalizeRelativeOverflowRow(a, (RelativeLayout) child, maxInnerW);
        }
        if (isPluginToggleWidget(child)) {
            styleCompoundToggle(a, child);
            return;
        }
        if (child instanceof Button) {
            styleGenericPluginButton(a, (Button) child, false, inHorizontalRow);
            ((Button) child).setMaxWidth(maxInnerW);
            return;
        }
        if (child instanceof TextView) {
            if (!STYLED_LIST_ITEMS.add(child)) return;
            boolean isTv = a.isTvDevice();
            MobileTheme.Palette mp = isTv ? null : MobileTheme.of(a);
            TextView tv = (TextView) child;
            int adaptive =
                    resolveAdaptiveTextColor(
                            tv.getCurrentTextColor(),
                            hasOpaqueColoredBackground(tv),
                            isTv || mp.isDark,
                            isChevronLabel(textOf(tv)),
                            isTv ? 0xfff5f5f7 : mp.textPrimary,
                            isTv ? 0xd9ebebf5 : mp.textSecondary,
                            isTv ? 0x80ebebf5 : mp.textTertiary);
            tv.setTextColor(adaptive);
            tv.setTextSize(14.5f);
            tv.setMinHeight(a.dp(46));
            tv.setGravity(Gravity.CENTER_VERTICAL);
            tv.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        } else if (child instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) child;
            for (int i = 0; i < vg.getChildCount(); i++) {
                styleListItem(a, vg.getChildAt(i), maxInnerW);
            }
        }
    }

    private static String textOf(TextView tv) {
        return tv == null || tv.getText() == null ? "" : tv.getText().toString().trim();
    }

    private static String resourceEntryName(View v) {
        int id = v.getId();
        if (!isValidFrameworkOrAppResourceId(id)) return "";
        try {
            return v.getResources().getResourceEntryName(id);
        } catch (Throwable ignored) {
            return "";
        }
    }
}
