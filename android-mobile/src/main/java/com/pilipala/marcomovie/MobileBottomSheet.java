package com.pilipala.marcomovie;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.AbsSeekBar;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Unified mobile bottom sheet (and landscape cinema side-sheet) foundation.
 *
 * <p>Guarantees four invariants:
 * <ol>
 *   <li>Every window, backdrop, and sheet container is tagged with {@link #DRAWER_TAG}
 *       ({@code "mobile-drawer"}) so {@link PluginDialogStyler} NEVER misclassifies or hijacks
 *       app-owned mobile sheets.</li>
 *   <li>Sheets always hug {@code WRAP_CONTENT} height capped cleanly at {@code 76%} of window
 *       height ({@link #computeMaxSheetHeightPx(int)}), eliminating full-screen empty blank space
 *       while letting tall sheets scroll smoothly above the navigation bar inset.</li>
 *   <li>All enter/exit transitions use {@link MotionTokens} curves and honor {@link
 *       MobileMotion#isReduced(Context)} (opacity-only {@code 150ms} when reduced).</li>
 *   <li>Interactive finger-tracking drag-to-dismiss with {@link MobileMotion#rubberBand} overpull
 *       resistance and interruptible {@link MotionSpring} spring-back.</li>
 * </ol>
 */
final class MobileBottomSheet {
    static final String DRAWER_TAG = "mobile-drawer";
    private static final java.util.Set<SheetDialog> ACTIVE_SHEETS =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<SheetDialog, Boolean>());

    private MobileBottomSheet() {}

    static boolean hasActiveDialog(MainActivity a) {
        if (a == null) return false;
        synchronized (ACTIVE_SHEETS) {
            for (SheetDialog d : ACTIVE_SHEETS) {
                if (d != null && d.a == a && d.isShowing() && !d.dismissing) {
                    return true;
                }
            }
        }
        return false;
    }

    static void dismissAllActive(MainActivity a) {
        if (a == null) return;
        java.util.List<SheetDialog> doomed = new java.util.ArrayList<>();
        synchronized (ACTIVE_SHEETS) {
            for (SheetDialog d : ACTIVE_SHEETS) {
                if (d != null && d.a == a) doomed.add(d);
            }
        }
        for (SheetDialog d : doomed) {
            d.superDismissQuietly();
        }
    }

    private static void hideDialogSoftInput(Dialog dialog) {
        if (dialog == null) return;
        try {
            Window w = dialog.getWindow();
            if (w == null) return;
            View decor = w.getDecorView();
            if (decor == null) return;
            View focus = w.getCurrentFocus();
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            dialog.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                android.os.IBinder token =
                        focus != null && focus.getWindowToken() != null
                                ? focus.getWindowToken()
                                : decor.getWindowToken();
                if (token != null) {
                    imm.hideSoftInputFromWindow(token, 0);
                }
            }
            if (focus != null) {
                focus.clearFocus();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Lightweight handle allowing callers to update sheet header state or trigger animated exit. */
    static final class SheetHandle {
        final Dialog dialog;
        private final TextView subtitleView;
        private final TextView actionBtn;
        private final Runnable animatedDismiss;

        SheetHandle(
                Dialog dialog,
                TextView subtitleView,
                TextView actionBtn,
                Runnable animatedDismiss) {
            this.dialog = dialog;
            this.subtitleView = subtitleView;
            this.actionBtn = actionBtn;
            this.animatedDismiss = animatedDismiss;
        }

        void setOnUserDismissInitiated(Runnable onUserDismissInitiated) {
            if (dialog instanceof SheetDialog) {
                ((SheetDialog) dialog).setOnUserDismissInitiated(onUserDismissInitiated);
            }
        }

        Dialog dialog() {
            return dialog;
        }

        void setSubtitle(String subtitle) {
            if (subtitleView == null) return;
            String text = subtitle == null ? "" : subtitle;
            boolean show = !text.isEmpty();
            if (show) {
                if (subtitleView.getVisibility() != View.VISIBLE) {
                    subtitleView.setText(text);
                    MobileMotion.crossfadeVisibility(
                            subtitleView, true, 0f, 1f, MotionTokens.DURATION_MICRO_MS, false);
                } else {
                    MobileMotion.crossfadeText(subtitleView, text);
                }
            } else {
                MobileMotion.crossfadeVisibility(
                        subtitleView, false, 0f, 1f, MotionTokens.DURATION_MICRO_MS, false);
            }
        }

        void setAction(String label, boolean visible) {
            if (actionBtn == null) return;
            if (label != null) {
                actionBtn.setText(label);
            }
            boolean shouldShow =
                    visible && actionBtn.getText() != null && actionBtn.getText().length() > 0;
            MobileMotion.crossfadeVisibility(
                    actionBtn, shouldShow, 0f, 0.85f, MotionTokens.DURATION_MICRO_MS, false);
        }

        void setActionVisible(boolean visible) {
            setAction(null, visible);
        }

        void dismiss() {
            if (animatedDismiss != null) {
                animatedDismiss.run();
            } else if (dialog != null) {
                dialog.dismiss();
            }
        }
    }

    /** Pure-JVM sheet max-height policy (76% of window height). */
    static int computeMaxSheetHeightPx(int windowHeightPx) {
        if (windowHeightPx <= 0) return 0;
        return Math.round(windowHeightPx * 0.76f);
    }

    /** Pure-JVM safe sheet max-height bounding ratio cap against top/bottom system bars. */
    static int computeSafeSheetMaxHeightPx(int windowHeightPx, int topInsetPx, int bottomInsetPx) {
        if (windowHeightPx <= 0) return 0;
        int ratioCap = computeMaxSheetHeightPx(windowHeightPx);
        int safeBudget =
                Math.max(
                        120,
                        windowHeightPx - Math.max(0, topInsetPx) - Math.max(0, bottomInsetPx) - 12);
        return Math.min(ratioCap, safeBudget);
    }

    /** Pure-JVM remaining scroll-body budget after subtracting non-scroll chrome heights. */
    static int computeRemainingScrollHeightPx(
            int maxSheetHeightPx, int chromeHeightPx, int minScrollBodyPx) {
        if (maxSheetHeightPx <= 0) return Math.max(0, minScrollBodyPx);
        return Math.max(minScrollBodyPx, maxSheetHeightPx - Math.max(0, chromeHeightPx));
    }

    /** Pure-JVM check for tight IME-compressed viewports (e.g. landscape phone fullscreen). */
    static boolean shouldUseCompactImeLayout(
            int liveHeightPx, int imeBottomPx, int safeTopPx, int thresholdPx) {
        if (imeBottomPx <= 0 || liveHeightPx <= 0) return false;
        int available = liveHeightPx - imeBottomPx - Math.max(0, safeTopPx);
        return available < Math.max(1, thresholdPx);
    }

    /** Pure-JVM sheet height cap above the soft keyboard without double-counting margins. */
    static int computeImeSheetMaxHeightPx(
            int liveHeightPx, int imeBottomPx, int safeTopPx, int bottomMarginPx, int gapPx) {
        if (liveHeightPx <= 0) return 0;
        int usable =
                liveHeightPx
                        - Math.max(0, imeBottomPx)
                        - Math.max(0, safeTopPx)
                        - Math.max(0, bottomMarginPx)
                        - Math.max(0, gapPx);
        return Math.max(1, usable);
    }

    static int boundedWidth(int available, int margin, int cap) {
        int safe = Math.max(0, available);
        return Math.min(cap, safe - Math.min(safe / 4, Math.max(0, margin)));
    }

    /**
     * Uses a centered floating rounded card capped at 520dp on landscape screens AND on portrait
     * large foldables / tablets (&ge; 560dp wide) so dialogs never stretch 700–850dp edge-to-edge.
     */
    static boolean shouldUseCenteredSheetCard(int widthPx, int heightPx, float density) {
        if (widthPx <= 0 || heightPx <= 0) return false;
        if (widthPx > heightPx) return true;
        float safeDensity = density > 0f ? density : 1f;
        return (widthPx / safeDensity) >= 560f;
    }

    private static boolean isActivityGone(MainActivity a) {
        return a == null || a.isFinishing() || (Build.VERSION.SDK_INT >= 17 && a.isDestroyed());
    }

    static Dialog show(MainActivity a, String title, View content) {
        return show(a, title, null, null, null, content, true);
    }

    static SheetHandle showCustom(
            MainActivity a, String title, View content, final Runnable onDismiss) {
        SheetHandle handle = showHandle(a, title, null, null, null, content, true);
        if (handle.dialog != null && onDismiss != null) {
            handle.dialog.setOnDismissListener(d -> onDismiss.run());
        }
        return handle;
    }

    static Dialog show(
            MainActivity a,
            String title,
            String subtitle,
            String actionLabel,
            Runnable onAction,
            View content,
            boolean allowScroll) {
        return showHandle(a, title, subtitle, actionLabel, onAction, content, allowScroll).dialog;
    }

    static float computeExpandProgress(
            int currentHeightPx, int collapsedHeightPx, int expandedHeightPx) {
        int span = Math.max(1, expandedHeightPx - collapsedHeightPx);
        return Math.max(0f, Math.min(1f, (currentHeightPx - collapsedHeightPx) / (float) span));
    }

    static boolean shouldSnapToFullPage(
            float progress, float velocityYPxPerSec, float flingThresholdPx, boolean wasExpanded) {
        float thresh = Math.max(1f, Math.abs(flingThresholdPx));
        if (velocityYPxPerSec <= -thresh) return true;
        if (velocityYPxPerSec >= thresh) return false;
        return wasExpanded ? progress >= 0.65f : progress >= 0.32f;
    }

    static SheetHandle showHandle(
            MainActivity a,
            String title,
            String subtitle,
            String actionLabel,
            Runnable onAction,
            View content,
            boolean allowScroll) {
        return showHandle(
                a, title, subtitle, actionLabel, onAction, content, allowScroll, false, false);
    }

    /**
     * Opens a bottom sheet whose drag handle &amp; header can be pulled upward seamlessly into a
     * full-screen edge-to-edge page (morphing top corners {@code 28dp -> 0dp} and inserting status
     * bar safe padding), or dragged downward back into a half-sheet / dismissed.
     */
    static SheetHandle showExpandableHandle(
            MainActivity a,
            String title,
            String subtitle,
            String actionLabel,
            Runnable onAction,
            View content,
            boolean allowScroll) {
        return showHandle(
                a, title, subtitle, actionLabel, onAction, content, allowScroll, false, true);
    }

    private static SheetHandle showHandle(
            MainActivity a,
            String title,
            String subtitle,
            String actionLabel,
            Runnable onAction,
            View content,
            boolean allowScroll,
            boolean alert) {
        return showHandle(
                a, title, subtitle, actionLabel, onAction, content, allowScroll, alert, false);
    }

    private static SheetHandle showHandle(
            MainActivity a,
            String title,
            String subtitle,
            String actionLabel,
            Runnable onAction,
            View content,
            boolean allowScroll,
            boolean alert,
            boolean expandableToFullPage) {
        if (isActivityGone(a)) {
            return new SheetHandle(null, null, null, null);
        }
        final MobileTheme.Palette p = MobileTheme.of(a);
        final SheetDialog dlg = new SheetDialog(a, false);
        dlg.alert = alert;
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        configureSheetWindow(a, dlg, false);

        final float sheetDensity =
                a.getResources() != null && a.getResources().getDisplayMetrics() != null
                        ? Math.max(1f, a.getResources().getDisplayMetrics().density)
                        : 1f;

        // Outer root holds full-screen dimming scrim (child 0) + inset-padded sheet host (child 1)
        // so animating the scrim alpha NEVER turns the opaque sheet card semi-transparent or forces
        // an offscreen saveLayer across the entire window during drag/dismiss.
        final FrameLayout backdrop = new FrameLayout(a);
        backdrop.setTag(DRAWER_TAG);
        backdrop.setBackgroundColor(Color.TRANSPARENT);

        final View scrim = new View(a);
        scrim.setTag(DRAWER_TAG);
        scrim.setBackgroundColor(p.scrimBackdrop);
        scrim.setOnClickListener(v -> dlg.dismissByUser());
        backdrop.addView(
                scrim,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Match the current window, not the display at the time this sheet was opened.
        final FrameLayout sheetHost =
                new FrameLayout(a) {
                    @Override
                    protected void onMeasure(int w, int h) {
                        if (getChildCount() > 0
                                && MeasureSpec.getMode(w) != MeasureSpec.UNSPECIFIED) {
                            int usable =
                                    MeasureSpec.getSize(w) - getPaddingLeft() - getPaddingRight();
                            boolean wide =
                                    shouldUseCenteredSheetCard(
                                            MeasureSpec.getSize(w),
                                            MeasureSpec.getSize(h),
                                            sheetDensity);
                            ViewGroup.LayoutParams lp = getChildAt(0).getLayoutParams();
                            lp.width =
                                    alert
                                            ? boundedWidth(usable, a.dp(48), a.dp(320))
                                            : wide
                                                    ? boundedWidth(usable, a.dp(48), a.dp(520))
                                                    : LayoutParams.MATCH_PARENT;
                        }
                        super.onMeasure(w, h);
                    }
                };
        sheetHost.setTag(DRAWER_TAG);
        sheetHost.setBackgroundColor(Color.TRANSPARENT);
        sheetHost.setOnClickListener(v -> dlg.dismissByUser());
        backdrop.addView(
                sheetHost,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        boolean portrait = a.isPortrait();
        int winW = a.windowWidth();
        int winH = a.windowHeight();
        boolean centeredCard = alert || shouldUseCenteredSheetCard(winW, winH, sheetDensity);
        final boolean canExpandFull = expandableToFullPage && !alert && !centeredCard;
        int navInset = a.navigationBarHeight();
        int statusH = a.statusBarHeight();
        int maxH = computeSafeSheetMaxHeightPx(winH, statusH, navInset);
        int collapsedH =
                canExpandFull
                        ? Math.max(a.dp(340), Math.min(maxH, Math.round(winH * 0.62f)))
                        : maxH;
        int expandedH = canExpandFull ? Math.max(collapsedH + a.dp(120), winH) : maxH;

        final MaxHeightLinearLayout sheet = new MaxHeightLinearLayout(a, collapsedH, a.dp(100));
        sheet.setTag(DRAWER_TAG);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);
        final int baseTopPad = canExpandFull ? a.dp(4) : a.dp(11);
        sheet.setPadding(
                a.dp(20),
                baseTopPad,
                a.dp(20),
                centeredCard ? a.dp(18) : (portrait ? navInset + a.dp(18) : a.dp(18)));

        final GradientDrawable sheetBg =
                alert
                        ? MobileTheme.modalSurfaceBg(a, 28f)
                        : MobileTheme.sheetSurfaceBg(a, 28f, centeredCard ? 28f : 0f, false);
        if (alert) {
            sheet.setPadding(a.dp(18), a.dp(22), a.dp(18), a.dp(18));
        }
        sheet.setBackground(sheetBg);
        UiCompat.setElevation(sheet, a.dp(20));

        // Centered luminous pill drag handle (with generous touch target for pull-up fullscreen)
        View handle = new View(a);
        GradientDrawable handleBg = a.bg(p.handleColor, 999);
        handleBg.setStroke(MobileTheme.hairlinePx(a), p.isDark ? 0x22FFFFFF : 0x100F172A);
        handle.setBackground(handleBg);
        View handleHitZone = null;
        if (!alert) {
            if (canExpandFull) {
                FrameLayout handleWrap = new FrameLayout(a);
                handleWrap.setTag("sheet-expand-handle");
                handleWrap.setContentDescription("上拉展开全屏或下拉收起");
                handleWrap.setPadding(0, a.dp(8), 0, a.dp(12));
                handleWrap.addView(
                        handle, new FrameLayout.LayoutParams(a.dp(42), a.dp(4.5f), Gravity.CENTER));
                handleWrap.setOnClickListener(v -> sheet.toggleExpandedFullscreen());
                sheet.addView(handleWrap, new LinearLayout.LayoutParams(-1, -2));
                handleHitZone = handleWrap;
            } else {
                LinearLayout.LayoutParams handleLp =
                        new LinearLayout.LayoutParams(a.dp(40), a.dp(4.5f));
                handleLp.gravity = Gravity.CENTER_HORIZONTAL;
                handleLp.bottomMargin = a.dp(13);
                sheet.addView(handle, handleLp);
            }
        }

        // Header bar
        boolean hasTitle = title != null && !title.isEmpty();
        boolean hasSub = subtitle != null && !subtitle.isEmpty();
        boolean hasAction = actionLabel != null && !actionLabel.isEmpty();
        TextView subtitleView = null;
        TextView actionBtn = null;
        LinearLayout headerView = null;
        if (hasTitle || hasSub || hasAction || onAction != null) {
            LinearLayout header =
                    new LinearLayout(a) {
                        @Override
                        protected void onMeasure(int w, int h) {
                            // Preserve space for the close affordance and title even with long
                            // actions.
                            if (getChildCount() == 3
                                    && MeasureSpec.getMode(w) != MeasureSpec.UNSPECIFIED) {
                                TextView action = (TextView) getChildAt(1);
                                int cap = Math.max(1, (MeasureSpec.getSize(w) - a.dp(38)) / 2);
                                if (action.getMaxWidth() != cap) action.setMaxWidth(cap);
                            }
                            super.onMeasure(w, h);
                        }
                    };
            headerView = header;
            header.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout titleCol = a.vertical();
            if (hasTitle) {
                TextView titleView = a.text(title, 17f, p.textPrimary);
                titleView.setTypeface(null, Typeface.BOLD);
                titleView.setSingleLine(true);
                titleView.setEllipsize(TextUtils.TruncateAt.END);
                titleCol.addView(titleView);
            }
            subtitleView = a.text(hasSub ? subtitle : "", 12.5f, p.textSecondary);
            subtitleView.setPadding(0, a.dp(3), 0, 0);
            subtitleView.setMaxLines(2);
            subtitleView.setEllipsize(TextUtils.TruncateAt.END);
            subtitleView.setVisibility(hasSub ? View.VISIBLE : View.GONE);
            titleCol.addView(subtitleView);
            header.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1f));

            if (hasAction || onAction != null) {
                actionBtn = a.text(hasAction ? actionLabel : "", 13f, p.accent);
                actionBtn.setTypeface(null, Typeface.BOLD);
                actionBtn.setGravity(Gravity.CENTER);
                actionBtn.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
                actionBtn.setBackground(MobileTheme.softAccentPillBg(a, 999f));
                actionBtn.setMaxLines(2);
                actionBtn.setEllipsize(TextUtils.TruncateAt.END);
                actionBtn.setVisibility(hasAction ? View.VISIBLE : View.GONE);
                MobileMotion.bindTactilePress(actionBtn, 0.94f);
                actionBtn.setOnClickListener(
                        v -> {
                            if (onAction != null) onAction.run();
                        });
                LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-2, -2);
                alp.rightMargin = a.dp(8);
                header.addView(actionBtn, alp);
            }

            FrameLayout closeBtn = buildCloseButton(a, false, p.textSecondary, dlg::dismissByUser);
            header.addView(closeBtn, new LinearLayout.LayoutParams(a.dp(32), a.dp(32)));

            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
            hlp.bottomMargin = a.dp(14);
            sheet.addView(header, hlp);
        }

        attachSheetContent(a, sheet, content, allowScroll, canExpandFull);
        if (!alert) sheet.bindInteractiveDismiss(a, scrim, false, dlg::dismissByUser);
        if (canExpandFull) {
            sheet.bindExpandableFullscreen(
                    a,
                    handleHitZone,
                    sheetBg,
                    collapsedH,
                    expandedH,
                    baseTopPad,
                    statusH + a.dp(8),
                    a.dp(28f));
        }
        dlg.attachSheetViews(scrim, sheet);

        FrameLayout.LayoutParams sheetLp =
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        canExpandFull ? collapsedH : ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        if (alert) {
            sheetLp.gravity = Gravity.CENTER;
        } else if (centeredCard) {
            sheetLp.bottomMargin = navInset + a.dp(16);
        }
        sheetHost.addView(sheet, sheetLp);
        bindImeInsets(
                a,
                sheetHost,
                sheet,
                !centeredCard,
                navInset,
                winH,
                statusH,
                canExpandFull,
                (!alert && !canExpandFull) ? handle : null,
                headerView);

        dlg.setContentView(
                backdrop,
                new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        dlg.show();
        finalizeSheetWindow(dlg, false);
        if (Build.VERSION.SDK_INT >= 20) {
            sheetHost.requestApplyInsets();
        }
        animateSheetIn(a, dlg, scrim, sheet, false);
        return new SheetHandle(dlg, subtitleView, actionBtn, dlg::dismissProgrammatically);
    }

    /** Clean borderless Inset Grouped picker sheet with accent selection + vector checkmark. */
    static Dialog showPicker(
            MainActivity a,
            String title,
            String subtitle,
            String[] options,
            int selectedIndex,
            PlayerBubble.IntAction onSelect) {
        return showPicker(a, title, subtitle, null, null, options, selectedIndex, onSelect);
    }

    static Dialog showPicker(
            MainActivity a,
            String title,
            String subtitle,
            String actionLabel,
            Runnable onAction,
            String[] options,
            int selectedIndex,
            PlayerBubble.IntAction onSelect) {
        if (isActivityGone(a)) return null;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final SheetHandle[] holder = new SheetHandle[1];

        if (options != null && options.length > 48) {
            final String[] items = options;
            ListView lv = new ListView(a);
            lv.setTag("virtualized-sheet-panel");
            lv.setDivider(null);
            lv.setDividerHeight(0);
            lv.setVerticalScrollBarEnabled(false);
            lv.setSelector(new ColorDrawable(Color.TRANSPARENT));
            lv.setCacheColorHint(Color.TRANSPARENT);
            lv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            lv.setPadding(0, a.dp(2), 0, a.dp(6));
            lv.setClipToPadding(false);
            final int hairlinePx = MobileTheme.hairlinePx(a);
            lv.setAdapter(
                    new BaseAdapter() {
                        @Override
                        public int getCount() {
                            return items.length;
                        }

                        @Override
                        public Object getItem(int position) {
                            return items[position];
                        }

                        @Override
                        public long getItemId(int position) {
                            return position;
                        }

                        @Override
                        public View getView(int position, View convertView, ViewGroup parent) {
                            LinearLayout cell;
                            LinearLayout optRow;
                            TextView label;
                            MobileIcons.IconView check;
                            View divider;
                            if (convertView instanceof LinearLayout
                                    && "picker-vcell".equals(convertView.getTag())) {
                                cell = (LinearLayout) convertView;
                                optRow = (LinearLayout) cell.getChildAt(0);
                                label = (TextView) optRow.getChildAt(0);
                                check = (MobileIcons.IconView) optRow.getChildAt(1);
                                divider = cell.getChildAt(1);
                            } else {
                                cell = a.vertical();
                                cell.setTag("picker-vcell");
                                optRow = a.row();
                                optRow.setGravity(Gravity.CENTER_VERTICAL);
                                optRow.setMinimumHeight(a.dp(50));
                                optRow.setPadding(a.dp(15), a.dp(12), a.dp(15), a.dp(12));
                                label = a.text("", 15f, p.textPrimary);
                                label.setSingleLine(false);
                                label.setMaxLines(2);
                                label.setEllipsize(TextUtils.TruncateAt.END);
                                optRow.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));
                                check = MobileIcons.create(a, MobileIcons.IC_CHECK, 18f, p.accent);
                                check.setStrokeWidthUnits(2.3f);
                                LinearLayout.LayoutParams clp =
                                        new LinearLayout.LayoutParams(a.dp(18), a.dp(18));
                                clp.leftMargin = a.dp(12);
                                optRow.addView(check, clp);
                                cell.addView(optRow, new LinearLayout.LayoutParams(-1, -2));

                                divider = new View(a);
                                divider.setBackgroundColor(p.hairline);
                                LinearLayout.LayoutParams dlp =
                                        new LinearLayout.LayoutParams(-1, hairlinePx);
                                dlp.leftMargin = a.dp(14);
                                dlp.rightMargin = a.dp(14);
                                cell.addView(divider, dlp);
                            }
                            boolean active = position == selectedIndex;
                            label.setText(items[position] == null ? "" : items[position]);
                            label.setTextColor(active ? p.accent : p.textPrimary);
                            label.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
                            check.setVisibility(active ? View.VISIBLE : View.GONE);
                            optRow.setBackground(
                                    active ? MobileTheme.tonalPillBg(a, true, 14f) : null);
                            boolean nextIsActive = (position + 1) == selectedIndex;
                            divider.setVisibility(
                                    (position + 1 < items.length && !active && !nextIsActive)
                                            ? View.VISIBLE
                                            : View.INVISIBLE);
                            return cell;
                        }
                    });
            lv.setOnItemClickListener(
                    (parent, view, position, id) -> {
                        if (holder[0] != null) holder[0].dismiss();
                        if (onSelect != null) onSelect.accept(position);
                    });
            if (selectedIndex > 0 && selectedIndex < items.length) {
                lv.post(() -> lv.setSelection(Math.max(0, selectedIndex - 2)));
            }
            int listH =
                    Math.max(
                            a.dp(220),
                            Math.min(a.dp(440), Math.round(a.windowHeight() * 0.56f)));
            lv.setLayoutParams(new LinearLayout.LayoutParams(-1, listH));
            holder[0] =
                    showHandle(
                            a,
                            title,
                            subtitle,
                            actionLabel,
                            onAction == null
                                    ? null
                                    : () -> {
                                        if (holder[0] != null) holder[0].dismiss();
                                        onAction.run();
                                    },
                            lv,
                            false);
            return holder[0].dialog;
        }

        LinearLayout list = a.vertical();
        list.setPadding(0, a.dp(2), 0, a.dp(4));

        if (options != null) {
            int hairlinePx = MobileTheme.hairlinePx(a);
            for (int i = 0; i < options.length; i++) {
                final int idx = i;
                final boolean active = idx == selectedIndex;

                LinearLayout optRow = a.row();
                optRow.setGravity(Gravity.CENTER_VERTICAL);
                optRow.setMinimumHeight(a.dp(50));
                optRow.setPadding(a.dp(15), a.dp(12), a.dp(15), a.dp(12));
                if (active) {
                    optRow.setBackground(MobileTheme.tonalPillBg(a, true, 14f));
                    MobileMotion.bindTactilePress(optRow, 0.982f);
                } else {
                    MobileSectionGroup.bindPressHighlight(optRow, p.bgPressed);
                }

                TextView label = a.text(options[i], 15f, p.textPrimary);
                label.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
                label.setSingleLine(false);
                label.setMaxLines(2);
                label.setEllipsize(TextUtils.TruncateAt.END);
                optRow.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));

                if (active) {
                    MobileIcons.IconView check =
                            MobileIcons.create(a, MobileIcons.IC_CHECK, 18f, p.accent);
                    check.setStrokeWidthUnits(2.3f);
                    LinearLayout.LayoutParams clp =
                            new LinearLayout.LayoutParams(a.dp(18), a.dp(18));
                    clp.leftMargin = a.dp(12);
                    optRow.addView(check, clp);
                }

                optRow.setOnClickListener(
                        v -> {
                            if (holder[0] != null) holder[0].dismiss();
                            if (onSelect != null) onSelect.accept(idx);
                        });
                list.addView(optRow, new LinearLayout.LayoutParams(-1, -2));

                boolean nextIsActive = (i + 1) == selectedIndex;
                if (i + 1 < options.length && !active && !nextIsActive) {
                    View divider = new View(a);
                    divider.setBackgroundColor(p.hairline);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, hairlinePx);
                    dlp.leftMargin = a.dp(14);
                    dlp.rightMargin = a.dp(14);
                    list.addView(divider, dlp);
                }
            }
        }

        holder[0] =
                showHandle(
                        a,
                        title,
                        subtitle,
                        actionLabel,
                        onAction == null
                                ? null
                                : () -> {
                                    if (holder[0] != null) holder[0].dismiss();
                                    onAction.run();
                                },
                        list,
                        true);
        return holder[0].dialog;
    }

    /**
     * Unified confirmation sheet for destructive or irreversible user actions. Spatially separates
     * the high-contrast primary confirmation button above a neutral full-width cancel button.
     */
    static Dialog showConfirm(
            MainActivity a,
            String title,
            String message,
            String confirmLabel,
            boolean destructive,
            Runnable onConfirm) {
        return showConfirm(a, title, message, confirmLabel, destructive, onConfirm, null);
    }

    static Dialog showConfirm(
            MainActivity a,
            String title,
            String message,
            String confirmLabel,
            boolean destructive,
            Runnable onConfirm,
            View option) {
        if (isActivityGone(a)) return null;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final SheetHandle[] holder = new SheetHandle[1];

        LinearLayout box = a.vertical();
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        int tint = destructive ? p.danger : p.accent;
        if (title != null && !title.trim().isEmpty()) {
            TextView titleView = a.text(title.trim(), 17.5f, p.textPrimary);
            titleView.setTypeface(null, Typeface.BOLD);
            titleView.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, -2);
            tlp.setMargins(a.dp(6), 0, a.dp(6), 0);
            box.addView(titleView, tlp);
        }

        if (message != null && !message.trim().isEmpty()) {
            TextView msgView = a.text(message.trim(), 13.5f, p.textSecondary);
            msgView.setGravity(Gravity.CENTER);
            msgView.setLineSpacing(a.dp(3f), 1f);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
            mlp.setMargins(a.dp(6), a.dp(8), a.dp(6), 0);
            box.addView(msgView, mlp);
        }

        if (option != null) {
            a.gap(box, 10);
            box.addView(option, new LinearLayout.LayoutParams(-1, -2));
        }
        a.gap(box, option == null ? 20 : 12);

        String primaryText =
                (confirmLabel != null && !confirmLabel.trim().isEmpty())
                        ? confirmLabel.trim()
                        : "确认";
        TextView confirmBtn = a.text(primaryText, 15f, destructive ? 0xFFFFFFFF : p.accentOnFill);
        confirmBtn.setTypeface(null, Typeface.BOLD);
        confirmBtn.setGravity(Gravity.CENTER);
        confirmBtn.setMinimumHeight(a.dp(48));
        confirmBtn.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        confirmBtn.setBackground(
                destructive ? MobileTheme.dangerActionBg(a, 16f) : MobileTheme.primaryActionBg(a));
        MobileMotion.bindTactilePress(confirmBtn, 0.96f);

        TextView cancelBtn = a.text("取消", 15f, p.textPrimary);
        cancelBtn.setTypeface(null, Typeface.BOLD);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setMinimumHeight(a.dp(48));
        cancelBtn.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        cancelBtn.setBackground(MobileTheme.tonalPillBg(a, false, 16f));
        MobileMotion.bindTactilePress(cancelBtn, 0.96f);

        final boolean[] actionConsumed = {false};
        confirmBtn.setOnClickListener(
                createSingleShotConfirmListener(
                        actionConsumed,
                        confirmBtn,
                        cancelBtn,
                        () -> {
                            if (holder[0] != null) holder[0].dismiss();
                        },
                        onConfirm));
        cancelBtn.setOnClickListener(
                createSingleShotConfirmListener(
                        actionConsumed,
                        cancelBtn,
                        confirmBtn,
                        () -> {
                            if (holder[0] != null) holder[0].dismiss();
                        },
                        null));

        // Keep the action order stable. Long labels and large text stack without truncation.
        LinearLayout actions =
                new LinearLayout(a) {
                    @Override
                    protected void onMeasure(int w, int h) {
                        int gap = a.dp(10);
                        int label =
                                (int)
                                        Math.ceil(
                                                Math.max(
                                                        confirmBtn
                                                                .getPaint()
                                                                .measureText(primaryText),
                                                        cancelBtn.getPaint().measureText("取消")));
                        boolean stack = MeasureSpec.getSize(w) < (label + a.dp(22)) * 2 + gap;
                        setOrientation(stack ? VERTICAL : HORIZONTAL);
                        for (int i = 0; i < getChildCount(); i++) {
                            LayoutParams lp = (LayoutParams) getChildAt(i).getLayoutParams();
                            lp.width = stack ? -1 : 0;
                            lp.weight = stack ? 0 : 1;
                            lp.leftMargin = !stack && i == 1 ? gap : 0;
                            lp.topMargin = stack && i == 1 ? gap : 0;
                        }
                        super.onMeasure(w, h);
                    }
                };
        actions.addView(cancelBtn, new LinearLayout.LayoutParams(0, -2, 1));
        actions.addView(confirmBtn, new LinearLayout.LayoutParams(0, -2, 1));
        box.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        holder[0] = showHandle(a, null, null, null, null, box, true, true);
        return holder[0].dialog;
    }

    /**
     * Single-shot click listener for confirmation sheets: disables both buttons immediately upon
     * first activation so rapid double-taps during dismiss animation never trigger duplicate
     * callbacks (e.g., duplicate empty-history diagnostic uploads).
     */
    static View.OnClickListener createSingleShotConfirmListener(
            final boolean[] consumed,
            final View primaryBtn,
            final View secondaryBtn,
            final Runnable dismissAction,
            final Runnable onAction) {
        return v -> {
            if (consumed != null) {
                if (consumed[0]) return;
                consumed[0] = true;
            }
            if (primaryBtn != null) {
                primaryBtn.setEnabled(false);
                primaryBtn.setClickable(false);
                primaryBtn.setAlpha(0.55f);
            }
            if (secondaryBtn != null) {
                secondaryBtn.setEnabled(false);
                secondaryBtn.setClickable(false);
            }
            if (dismissAction != null) dismissAction.run();
            if (onAction != null) onAction.run();
        };
    }

    /**
     * Dark cinema translucent frosted sheet for full-screen / inline player overlays. Slides from
     * the right ({@code 320dp} side drawer) in landscape when {@code preferSideInLandscape} is
     * true, or from the bottom in portrait.
     */
    static Dialog showPlayerSheet(
            MainActivity a, String title, View content, boolean preferSideInLandscape) {
        return showPlayerHandle(a, title, content, preferSideInLandscape, null).dialog;
    }

    static Dialog showPlayerSheet(
            MainActivity a,
            String title,
            View content,
            boolean preferSideInLandscape,
            Runnable onBack) {
        return showPlayerHandle(a, title, content, preferSideInLandscape, onBack).dialog;
    }

    static SheetHandle showPlayerHandle(
            MainActivity a, String title, View content, boolean preferSideInLandscape) {
        return showPlayerHandle(a, title, content, preferSideInLandscape, null);
    }

    static SheetHandle showPlayerHandle(
            MainActivity a,
            String title,
            View content,
            boolean preferSideInLandscape,
            final Runnable onBack) {
        if (isActivityGone(a)) {
            return new SheetHandle(null, null, null, null);
        }
        final boolean sideMode = !a.isPortrait() && preferSideInLandscape;
        final SheetDialog dlg = new SheetDialog(a, sideMode);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        configureSheetWindow(a, dlg, true);

        final FrameLayout backdrop = new FrameLayout(a);
        backdrop.setTag(DRAWER_TAG);
        backdrop.setBackgroundColor(Color.TRANSPARENT);

        final View scrim = new View(a);
        scrim.setTag(DRAWER_TAG);
        scrim.setBackgroundColor(0x66000000);
        scrim.setOnClickListener(v -> dlg.dismissAnimated());
        backdrop.addView(
                scrim,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final FrameLayout sheetHost = new FrameLayout(a);
        sheetHost.setTag(DRAWER_TAG);
        sheetHost.setBackgroundColor(Color.TRANSPARENT);
        sheetHost.setOnClickListener(v -> dlg.dismissAnimated());
        backdrop.addView(
                sheetHost,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int winW = a.windowWidth();
        int winH = a.windowHeight();
        int navInset = a.navigationBarHeight();
        boolean solid = a.isReducedTransparency();

        final MaxHeightLinearLayout sheet =
                new MaxHeightLinearLayout(
                        a,
                        sideMode
                                ? winH
                                : computeSafeSheetMaxHeightPx(winH, a.statusBarHeight(), navInset),
                        a.dp(100));
        sheet.setTag(DRAWER_TAG);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);

        GradientDrawable sheetBg;
        if (sideMode) {
            sheetBg = MobileTheme.sideSheetSurfaceBg(a, 24f);
            sheet.setPadding(a.dp(18), a.dp(18), a.dp(18), a.dp(18));
        } else {
            sheetBg = MobileTheme.sheetSurfaceBg(a, 26f, 0f, true);
            sheet.setPadding(a.dp(20), a.dp(11), a.dp(20), navInset + a.dp(18));
        }
        sheet.setBackground(sheetBg);
        UiCompat.setElevation(sheet, a.dp(20));

        if (!sideMode) {
            View handle = new View(a);
            GradientDrawable handleBg = a.bg(0x42FFFFFF, 999);
            handleBg.setStroke(MobileTheme.hairlinePx(a), 0x26FFFFFF);
            handle.setBackground(handleBg);
            LinearLayout.LayoutParams handleLp =
                    new LinearLayout.LayoutParams(a.dp(40), a.dp(4.5f));
            handleLp.gravity = Gravity.CENTER_HORIZONTAL;
            handleLp.bottomMargin = a.dp(13);
            sheet.addView(handle, handleLp);
        }

        if (title != null && !title.isEmpty()) {
            LinearLayout header = a.row();
            header.setGravity(Gravity.CENTER_VERTICAL);
            if (onBack != null) {
                FrameLayout backBtn = new FrameLayout(a);
                backBtn.setTag("mobile-sheet-back-btn");
                backBtn.setContentDescription("返回上一级");
                backBtn.setBackground(MobileTheme.circularChromeButtonBg(a, true));
                backBtn.addView(
                        MobileIcons.create(a, MobileIcons.IC_BACK, 16f, 0xFFF3F5F9),
                        new FrameLayout.LayoutParams(a.dp(16), a.dp(16), Gravity.CENTER));
                MobileMotion.bindTactilePress(backBtn, 0.90f);
                backBtn.setOnClickListener(
                        v -> {
                            dlg.dismiss();
                            onBack.run();
                        });
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(a.dp(32), a.dp(32));
                blp.rightMargin = a.dp(10);
                header.addView(backBtn, blp);
            }
            TextView titleView = a.text(title, 16.5f, 0xFFF3F5F9);
            titleView.setTypeface(null, Typeface.BOLD);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            header.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1f));

            FrameLayout closeBtn = buildCloseButton(a, true, 0xFFD1D5DB, dlg::dismissAnimated);
            header.addView(closeBtn, new LinearLayout.LayoutParams(a.dp(32), a.dp(32)));

            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
            hlp.bottomMargin = a.dp(12);
            sheet.addView(header, hlp);
        }

        boolean selfVirtualized = containsSelfVirtualizedScroll(content);
        attachSheetContent(a, sheet, content, !selfVirtualized, sideMode);
        sheet.bindInteractiveDismiss(a, scrim, sideMode, dlg::dismissAnimated);
        dlg.attachSheetViews(scrim, sheet);

        FrameLayout.LayoutParams sheetLp;
        if (sideMode) {
            int sideW = Math.min(a.dp(320), Math.max(a.dp(260), Math.round(winW * 0.48f)));
            sheetLp =
                    new FrameLayout.LayoutParams(
                            sideW,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            Gravity.RIGHT | Gravity.FILL_VERTICAL);
        } else {
            sheetLp =
                    new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        }
        sheetHost.addView(sheet, sheetLp);
        if (!sideMode) {
            bindImeInsets(
                    a, sheetHost, sheet, true, a.navigationBarHeight(), winH, a.statusBarHeight());
        }

        dlg.setContentView(
                backdrop,
                new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        dlg.show();
        finalizeSheetWindow(dlg, sideMode);
        if (!sideMode && Build.VERSION.SDK_INT >= 20) {
            sheetHost.requestApplyInsets();
        }
        animateSheetIn(a, dlg, scrim, sheet, sideMode);
        return new SheetHandle(dlg, null, null, dlg::dismissAnimated);
    }

    private static void configureSheetWindow(MainActivity a, Dialog dlg, boolean playerMode) {
        Window w = dlg.getWindow();
        if (w == null) return;
        w.setWindowAnimations(0);
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        boolean fullscreenPlayerHost =
                !playerMode && a != null && a.current != null && a.current.player;
        if (playerMode) {
            w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        } else {
            // Keep the sheet truly edge-to-edge without expensive cross-window blur-behind so the
            // system status bar stays responsive, tear-free, and zero-lag on Android 12-16.
            // Never set FLAG_FULLSCREEN here: on API 23-29 it breaks SOFT_INPUT_ADJUST_RESIZE
            // (Android Issue #5497); API 30+ hides status bars via WindowInsetsController below.
            if (Build.VERSION.SDK_INT >= 21) {
                w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                w.clearFlags(
                        WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
                w.setStatusBarColor(Color.TRANSPARENT);
                w.setNavigationBarColor(Color.TRANSPARENT);
            }
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                w.setAttributes(lp);
            }
            if (Build.VERSION.SDK_INT >= 29) {
                w.setNavigationBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
            }
        }
        View decor = w.getDecorView();
        if (decor != null) {
            decor.setTag(DRAWER_TAG);
            if (!playerMode && Build.VERSION.SDK_INT >= 21 && Build.VERSION.SDK_INT < 30) {
                int vis =
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
                if (fullscreenPlayerHost) {
                    vis |= View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
                } else if (!MobileTheme.of(a).isDark) {
                    if (Build.VERSION.SDK_INT >= 23) {
                        vis |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    }
                    if (Build.VERSION.SDK_INT >= 26) {
                        vis |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                }
                decor.setSystemUiVisibility(vis);
            }
            if (!playerMode && Build.VERSION.SDK_INT >= 30) {
                try {
                    android.view.WindowInsetsController ctrl = w.getInsetsController();
                    if (ctrl != null) {
                        if (fullscreenPlayerHost) {
                            ctrl.hide(android.view.WindowInsets.Type.statusBars());
                            ctrl.setSystemBarsBehavior(
                                    android.view.WindowInsetsController
                                            .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                        } else {
                            int mask =
                                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                            | android.view.WindowInsetsController
                                                    .APPEARANCE_LIGHT_NAVIGATION_BARS;
                            boolean lightBars = !MobileTheme.of(a).isDark;
                            ctrl.setSystemBarsAppearance(lightBars ? mask : 0, mask);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void finalizeSheetWindow(Dialog dlg, boolean sideMode) {
        Window w = dlg.getWindow();
        if (w == null) return;
        w.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        w.setGravity(
                sideMode
                        ? (Gravity.RIGHT | Gravity.FILL_VERTICAL)
                        : (Gravity.BOTTOM | Gravity.FILL_HORIZONTAL));
        View decor = w.getDecorView();
        if (decor != null) {
            decor.setTag(DRAWER_TAG);
            decor.setPadding(0, 0, 0, 0);
        }
    }

    private interface ImeInsetsApplier {
        void apply(int imeBottom, int navBottom);
    }

    /**
     * Lifts the bottom sheet above the soft keyboard when {@code setDecorFitsSystemWindows(false)}
     * (API 30+) or edge-to-edge layout flags (API 21–29) prevent automatic window resizing, and
     * tracks the IME slide animation smoothly frame-by-frame on API 30+.
     */
    private static void bindImeInsets(
            final MainActivity a,
            final FrameLayout backdrop,
            final MaxHeightLinearLayout sheet,
            final boolean portrait,
            final int baseNavInset,
            final int winH,
            final int statusBarH) {
        bindImeInsets(
                a, backdrop, sheet, portrait, baseNavInset, winH, statusBarH, false, null, null);
    }

    private static void bindImeInsets(
            final MainActivity a,
            final FrameLayout backdrop,
            final MaxHeightLinearLayout sheet,
            final boolean portrait,
            final int baseNavInset,
            final int winH,
            final int statusBarH,
            final boolean edgeToEdgeExpandable,
            final View compactHandleView,
            final View headerView) {
        if (Build.VERSION.SDK_INT < 21 || backdrop == null || sheet == null) return;
        final boolean fullscreenHost = a.current != null && a.current.player;
        final int padL = sheet.getPaddingLeft();
        final int padT = sheet.getPaddingTop();
        final int padR = sheet.getPaddingRight();
        final int baseBottomPad = a.dp(16);
        final int baseSheetBottomMargin =
                sheet.getLayoutParams() instanceof ViewGroup.MarginLayoutParams
                        ? ((ViewGroup.MarginLayoutParams) sheet.getLayoutParams()).bottomMargin
                        : 0;
        final int baseHeaderBottomMargin =
                headerView != null
                                && headerView.getLayoutParams()
                                        instanceof ViewGroup.MarginLayoutParams
                        ? ((ViewGroup.MarginLayoutParams) headerView.getLayoutParams()).bottomMargin
                        : 0;
        final int compactThresholdPx = a.dp(240);
        final int[] lastIme = {-1};
        final int[] lastNav = {-1};
        final int[] lastSafeTop = {fullscreenHost ? 0 : statusBarH};
        final int[] lastAppliedTop = {-1};

        final ImeInsetsApplier applyInsets =
                (imeBottom, navBottom) -> {
                    int ime = Math.max(0, imeBottom);
                    int nav = Math.max(baseNavInset, Math.max(0, navBottom));
                    int curSafeTop = Math.max(lastSafeTop[0], backdrop.getPaddingTop());
                    if (lastIme[0] == ime && lastNav[0] == nav && lastAppliedTop[0] == curSafeTop)
                        return;
                    lastIme[0] = ime;
                    lastNav[0] = nav;
                    lastAppliedTop[0] = curSafeTop;
                    backdrop.setPadding(
                            backdrop.getPaddingLeft(),
                            edgeToEdgeExpandable ? 0 : backdrop.getPaddingTop(),
                            backdrop.getPaddingRight(),
                            ime);
                    int liveHeight = backdrop.getHeight() > 0 ? backdrop.getHeight() : winH;
                    boolean compactIme =
                            !edgeToEdgeExpandable
                                    && shouldUseCompactImeLayout(
                                            liveHeight, ime, curSafeTop, compactThresholdPx);
                    // Drop decorative bottom margin above the keyboard so landscape centered cards
                    // reclaim the full nav+16dp gap instead of crushing their content to zero.
                    int nextSheetBottomMargin = ime > 0 ? 0 : baseSheetBottomMargin;
                    if (sheet.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams slp =
                                (ViewGroup.MarginLayoutParams) sheet.getLayoutParams();
                        if (slp.bottomMargin != nextSheetBottomMargin) {
                            slp.bottomMargin = nextSheetBottomMargin;
                            sheet.setLayoutParams(slp);
                        }
                    }
                    if (compactHandleView != null) {
                        int wantVis = compactIme ? View.GONE : View.VISIBLE;
                        if (compactHandleView.getVisibility() != wantVis) {
                            compactHandleView.setVisibility(wantVis);
                        }
                    }
                    if (headerView != null
                            && headerView.getLayoutParams()
                                    instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams hlp =
                                (ViewGroup.MarginLayoutParams) headerView.getLayoutParams();
                        int wantHeaderMargin = compactIme ? a.dp(6) : baseHeaderBottomMargin;
                        if (hlp.bottomMargin != wantHeaderMargin) {
                            hlp.bottomMargin = wantHeaderMargin;
                            headerView.setLayoutParams(hlp);
                        }
                    }
                    int sheetTop =
                            edgeToEdgeExpandable
                                    ? sheet.getPaddingTop()
                                    : (compactIme ? a.dp(6) : padT);
                    int sheetBottom =
                            compactIme
                                    ? a.dp(6)
                                    : (ime > 0
                                            ? a.dp(10)
                                            : (portrait ? nav + baseBottomPad : baseBottomPad));
                    if (sheet.getPaddingTop() != sheetTop
                            || sheet.getPaddingBottom() != sheetBottom) {
                        sheet.setPadding(padL, sheetTop, padR, sheetBottom);
                    }
                    sheet.setImeActive(ime > 0);
                    if (edgeToEdgeExpandable) {
                        sheet.updateFullscreenBounds(liveHeight, curSafeTop, ime);
                    } else {
                        int cap =
                                ime > 0
                                        ? computeImeSheetMaxHeightPx(
                                                liveHeight,
                                                ime,
                                                curSafeTop,
                                                nextSheetBottomMargin,
                                                compactIme ? a.dp(4) : a.dp(12))
                                        : computeSafeSheetMaxHeightPx(liveHeight, curSafeTop, nav);
                        sheet.setMaxHeightPx(cap);
                    }
                };

        backdrop.addOnLayoutChangeListener(
                (view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
                    if (lastIme[0] < 0 || b - t == oldB - oldT) return;
                    int ime = lastIme[0];
                    lastIme[0] = -1;
                    applyInsets.apply(ime, lastNav[0]);
                });
        backdrop.setOnApplyWindowInsetsListener(
                (v, insets) -> {
                    int left = insets.getSystemWindowInsetLeft();
                    int right = insets.getSystemWindowInsetRight();
                    int top = insets.getSystemWindowInsetTop();
                    if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                        left = Math.max(left, insets.getDisplayCutout().getSafeInsetLeft());
                        right = Math.max(right, insets.getDisplayCutout().getSafeInsetRight());
                        top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
                    }
                    if (Build.VERSION.SDK_INT >= 30 && fullscreenHost) {
                        // In fullscreen player mode, ignore hidden statusBarH so landscape IME
                        // keeps the full top budget.
                        int visTop =
                                insets.getInsets(android.view.WindowInsets.Type.statusBars()).top;
                        int cutTop =
                                insets.getInsets(android.view.WindowInsets.Type.displayCutout())
                                        .top;
                        top = Math.max(visTop, cutTop);
                        lastSafeTop[0] = Math.max(0, top);
                    } else {
                        lastSafeTop[0] =
                                fullscreenHost ? Math.max(0, top) : Math.max(statusBarH, top);
                    }
                    backdrop.setPadding(
                            left,
                            edgeToEdgeExpandable ? 0 : top,
                            right,
                            backdrop.getPaddingBottom());
                    if (Build.VERSION.SDK_INT >= 30) {
                        int imeB = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                        int navB =
                                insets.getInsets(android.view.WindowInsets.Type.navigationBars())
                                        .bottom;
                        applyInsets.apply(imeB, navB);
                    } else {
                        int sysB = insets.getSystemWindowInsetBottom();
                        int imeB = Math.max(0, sysB - baseNavInset);
                        applyInsets.apply(imeB, baseNavInset);
                    }
                    return insets;
                });

        if (Build.VERSION.SDK_INT >= 30) {
            backdrop.setWindowInsetsAnimationCallback(
                    new android.view.WindowInsetsAnimation.Callback(
                            android.view.WindowInsetsAnimation.Callback
                                    .DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                        @Override
                        public android.view.WindowInsets onProgress(
                                android.view.WindowInsets insets,
                                java.util.List<android.view.WindowInsetsAnimation> running) {
                            int imeB =
                                    insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                            int navB =
                                    insets.getInsets(
                                                    android.view.WindowInsets.Type.navigationBars())
                                            .bottom;
                            applyInsets.apply(imeB, navB);
                            return insets;
                        }
                    });
        }
    }

    private static void attachSheetContent(
            MainActivity a, MaxHeightLinearLayout sheet, View content, boolean allowScroll) {
        attachSheetContent(a, sheet, content, allowScroll, false);
    }

    private static boolean containsSelfVirtualizedScroll(View v) {
        return containsSelfVirtualizedScroll(v, 0);
    }

    private static boolean containsSelfVirtualizedScroll(View v, int depth) {
        if (v == null || depth > 3) return false;
        if (v instanceof AbsListView || "virtualized-sheet-panel".equals(v.getTag())) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsSelfVirtualizedScroll(vg.getChildAt(i), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void attachSheetContent(
            MainActivity a,
            MaxHeightLinearLayout sheet,
            View content,
            boolean allowScroll,
            boolean fillHeight) {
        if (content == null) return;
        if (content.getParent() instanceof ViewGroup) {
            ((ViewGroup) content.getParent()).removeView(content);
        }
        if (allowScroll && !containsSelfVirtualizedScroll(content)) {
            MaxHeightScrollView scroll = new MaxHeightScrollView(a);
            scroll.setFillExactHeight(fillHeight);
            scroll.setFillViewport(true);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            scroll.addView(
                    content,
                    new ScrollView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
            sheet.setScrollBody(scroll);
            sheet.addView(
                    scroll,
                    fillHeight
                            ? new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                            : new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            ViewGroup.LayoutParams existing = content.getLayoutParams();
            int directHeight =
                    (existing != null && existing.height > 0)
                            ? existing.height
                            : (containsSelfVirtualizedScroll(content) && !fillHeight
                                    ? Math.max(
                                            a.dp(240),
                                            Math.min(
                                                    a.dp(440),
                                                    Math.round(a.windowHeight() * 0.56f)))
                                    : ViewGroup.LayoutParams.WRAP_CONTENT);
            sheet.addView(
                    content,
                    fillHeight
                            ? new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                            : new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, directHeight));
        }
    }

    private static FrameLayout buildCloseButton(
            MainActivity a, boolean forceDarkCinema, int iconColor, Runnable onClick) {
        FrameLayout btn = new FrameLayout(a);
        btn.setContentDescription("关闭");
        btn.setBackground(MobileTheme.circularChromeButtonBg(a, forceDarkCinema));
        MobileIcons.IconView closeIcon =
                MobileIcons.create(a, MobileIcons.IC_CLOSE, 14f, iconColor);
        closeIcon.setStrokeWidthUnits(2.2f);
        btn.addView(closeIcon, new FrameLayout.LayoutParams(a.dp(14), a.dp(14), Gravity.CENTER));
        MobileMotion.bindTactilePress(btn, 0.90f);
        btn.setOnClickListener(
                v -> {
                    if (onClick != null) onClick.run();
                });
        return btn;
    }

    private static void animateSheetIn(
            MainActivity a, SheetDialog dlg, View backdrop, View sheet, boolean fromRight) {
        if (MobileMotion.isReduced(a)) {
            backdrop.setAlpha(0f);
            sheet.setAlpha(0f);
            backdrop.animate()
                    .alpha(1f)
                    .setDuration(MotionTokens.REDUCE_MOTION_TRANSITION_DURATION_MS)
                    .setInterpolator(MotionTokens.createLinearInterpolator())
                    .start();
            sheet.animate()
                    .alpha(1f)
                    .setDuration(MotionTokens.REDUCE_MOTION_TRANSITION_DURATION_MS)
                    .setInterpolator(MotionTokens.createLinearInterpolator())
                    .start();
            return;
        }
        if (dlg.alert) {
            backdrop.setAlpha(0f);
            backdrop.animate()
                    .alpha(1f)
                    .setDuration(MotionTokens.DURATION_FAST_MS)
                    .setInterpolator(MotionTokens.createDecelerateInterpolator())
                    .start();
            MobileMotion.animateModalSpringIn(sheet);
            return;
        }
        backdrop.setAlpha(0f);
        backdrop.animate()
                .alpha(1f)
                .setDuration(MotionTokens.DURATION_STANDARD_MS)
                .setInterpolator(MotionTokens.createDecelerateInterpolator())
                .start();
        final float fallbackOffset = fromRight ? a.dp(240) : a.dp(260);
        sheet.setAlpha(0.82f);
        if (fromRight) {
            sheet.setTranslationX(fallbackOffset);
        } else {
            sheet.setTranslationY(fallbackOffset);
        }
        final android.view.ViewTreeObserver.OnPreDrawListener preDraw =
                new android.view.ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        if (sheet.getViewTreeObserver().isAlive()) {
                            sheet.getViewTreeObserver().removeOnPreDrawListener(this);
                        }
                        if (dlg != null) {
                            dlg.clearEnterPreDrawListener(this);
                            if (dlg.dismissing || !dlg.isShowing()) return true;
                        }
                        if (isActivityGone(a) || !UiCompat.isAttached(sheet)) return true;
                        if (fromRight) {
                            float dx = Math.max(a.dp(140), sheet.getWidth());
                            sheet.setTranslationX(dx);
                            sheet.animate()
                                    .alpha(1f)
                                    .translationX(0f)
                                    .setDuration(MotionTokens.DURATION_MOBILE_SHARED_BOUNDS_MS)
                                    .setInterpolator(MotionTokens.createDecelerateInterpolator())
                                    .start();
                        } else {
                            int bottomMargin =
                                    sheet.getLayoutParams() instanceof ViewGroup.MarginLayoutParams
                                            ? ((ViewGroup.MarginLayoutParams)
                                                            sheet.getLayoutParams())
                                                    .bottomMargin
                                            : 0;
                            float dy =
                                    sheet.getHeight() > 0
                                            ? Math.max(a.dp(140), sheet.getHeight() + bottomMargin)
                                            : fallbackOffset;
                            sheet.setTranslationY(dy);
                            sheet.animate()
                                    .alpha(1f)
                                    .translationY(0f)
                                    .setDuration(MotionTokens.DURATION_MOBILE_SHARED_BOUNDS_MS)
                                    .setInterpolator(MotionTokens.createDecelerateInterpolator())
                                    .start();
                        }
                        return true;
                    }
                };
        if (dlg != null) {
            dlg.setEnterPreDrawListener(preDraw);
        }
        sheet.getViewTreeObserver().addOnPreDrawListener(preDraw);
    }

    /** Custom Dialog with idempotent animated exit across backdrop tap, close, Back, and programmatic dismiss. */
    private static final class SheetDialog extends Dialog {
        private final MainActivity a;
        private final boolean sideMode;
        private boolean alert;
        private View backdrop;
        private MaxHeightLinearLayout sheet;
        private android.view.ViewTreeObserver.OnPreDrawListener enterPreDrawListener;
        private boolean dismissing;
        private Runnable onUserDismissInitiated;
        private boolean userDismissFired;

        SheetDialog(MainActivity a, boolean sideMode) {
            super(a, android.R.style.Theme_Translucent_NoTitleBar);
            this.a = a;
            this.sideMode = sideMode;
        }

        void setEnterPreDrawListener(android.view.ViewTreeObserver.OnPreDrawListener listener) {
            this.enterPreDrawListener = listener;
        }

        void clearEnterPreDrawListener(android.view.ViewTreeObserver.OnPreDrawListener listener) {
            if (this.enterPreDrawListener == listener) {
                this.enterPreDrawListener = null;
            }
        }

        private void detachEnterPreDrawListener() {
            android.view.ViewTreeObserver.OnPreDrawListener listener = this.enterPreDrawListener;
            this.enterPreDrawListener = null;
            if (listener != null && sheet != null) {
                try {
                    if (sheet.getViewTreeObserver().isAlive()) {
                        sheet.getViewTreeObserver().removeOnPreDrawListener(listener);
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public void show() {
            synchronized (ACTIVE_SHEETS) {
                ACTIVE_SHEETS.add(this);
            }
            super.show();
            a.syncAutoPip();
        }

        @Override
        protected void onStop() {
            detachEnterPreDrawListener();
            synchronized (ACTIVE_SHEETS) {
                ACTIVE_SHEETS.remove(this);
            }
            super.onStop();
            a.syncAutoPip();
        }

        void setOnUserDismissInitiated(Runnable hook) {
            this.onUserDismissInitiated = hook;
        }

        void attachSheetViews(View backdrop, MaxHeightLinearLayout sheet) {
            this.backdrop = backdrop;
            this.sheet = sheet;
        }

        private void fireUserDismissOnce() {
            if (userDismissFired) return;
            userDismissFired = true;
            Runnable hook = onUserDismissInitiated;
            if (hook != null) {
                try {
                    hook.run();
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public void onBackPressed() {
            dismissByUser();
        }

        @Override
        public void cancel() {
            dismissByUser();
        }

        @Override
        public void dismiss() {
            if (dismissing) {
                return;
            }
            dismissAnimated();
        }

        void dismissByUser() {
            fireUserDismissOnce();
            dismissAnimated();
        }

        void dismissProgrammatically() {
            dismissAnimated();
        }

        void dismissAnimated() {
            if (dismissing) return;
            dismissing = true;
            detachEnterPreDrawListener();
            hideDialogSoftInput(this);
            if (sheet != null) {
                MobileMotion.cancelModalSpring(sheet);
                sheet.stopSpringBack();
            }
            if (!isShowing()
                    || isActivityGone(a)
                    || backdrop == null
                    || sheet == null
                    || !UiCompat.isAttached(sheet)) {
                superDismissQuietly();
                return;
            }
            backdrop.animate().cancel();
            sheet.animate().cancel();
            final android.animation.AnimatorListenerAdapter finishListener =
                    new android.animation.AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(android.animation.Animator animation) {
                            if (backdrop != null) {
                                backdrop.setAlpha(0f);
                            }
                            if (sheet != null) {
                                sheet.animate().setListener(null);
                                sheet.setVisibility(View.INVISIBLE);
                            }
                            superDismissQuietly();
                        }

                        @Override
                        public void onAnimationCancel(android.animation.Animator animation) {
                            if (backdrop != null) {
                                backdrop.setAlpha(0f);
                            }
                            if (sheet != null) {
                                sheet.animate().setListener(null);
                                sheet.setVisibility(View.INVISIBLE);
                            }
                            superDismissQuietly();
                        }
                    };
            if (MobileMotion.isReduced(a)) {
                backdrop.animate()
                        .alpha(0f)
                        .setDuration(MotionTokens.REDUCE_MOTION_TRANSITION_DURATION_MS)
                        .setInterpolator(MotionTokens.createLinearInterpolator())
                        .start();
                sheet.animate()
                        .alpha(0f)
                        .setDuration(MotionTokens.REDUCE_MOTION_TRANSITION_DURATION_MS)
                        .setInterpolator(MotionTokens.createLinearInterpolator())
                        .setListener(finishListener)
                        .start();
                return;
            }
            if (alert) {
                backdrop.animate()
                        .alpha(0f)
                        .setDuration(MotionTokens.DURATION_FAST_MS)
                        .setInterpolator(MotionTokens.createAccelerateInterpolator())
                        .start();
                sheet.animate()
                        .alpha(0f)
                        .scaleX(0.96f)
                        .scaleY(0.96f)
                        .setDuration(135)
                        .setInterpolator(MotionTokens.createAccelerateInterpolator())
                        .setListener(finishListener)
                        .start();
                return;
            }
            int dur = MotionTokens.DURATION_FAST_MS;
            backdrop.animate()
                    .alpha(0f)
                    .setDuration(dur)
                    .setInterpolator(MotionTokens.createAccelerateInterpolator())
                    .start();
            if (sideMode) {
                float targetX = Math.max(a.dp(140), sheet.getWidth());
                sheet.animate()
                        .translationX(targetX)
                        .setDuration(dur)
                        .setInterpolator(MotionTokens.createAccelerateInterpolator())
                        .setListener(finishListener)
                        .start();
            } else {
                int bottomMargin =
                        sheet.getLayoutParams() instanceof ViewGroup.MarginLayoutParams
                                ? ((ViewGroup.MarginLayoutParams) sheet.getLayoutParams())
                                        .bottomMargin
                                : 0;
                float targetY = Math.max(a.dp(160), sheet.getHeight() + bottomMargin);
                sheet.animate()
                        .translationY(targetY)
                        .setDuration(dur)
                        .setInterpolator(MotionTokens.createAccelerateInterpolator())
                        .setListener(finishListener)
                        .start();
            }
        }

        private void superDismissQuietly() {
            dismissing = true;
            detachEnterPreDrawListener();
            hideDialogSoftInput(this);
            synchronized (ACTIVE_SHEETS) {
                ACTIVE_SHEETS.remove(this);
            }
            try {
                if (sheet != null) {
                    sheet.animate().setListener(null);
                    sheet.stopSpringBack();
                }
                super.dismiss();
            } catch (Throwable ignored) {
            }
            a.syncAutoPip();
        }
    }

    /**
     * Vertical sheet container that caps total height to {@code maxHeightPx}, dynamically bounds
     * any child {@link MaxHeightScrollView}, and provides interruptible finger-tracking drag to
     * dismiss with {@link MobileMotion#rubberBand} overpull and {@link MotionSpring} settle.
     */
    static final class MaxHeightLinearLayout extends LinearLayout {
        private int maxHeightPx;
        private final int minScrollBodyPx;
        private MaxHeightScrollView scrollBody;
        private boolean imeActive;

        private MainActivity host;
        private View backdrop;
        private boolean sideMode;
        private Runnable onDismissRequest;
        private int touchSlop;
        private boolean tracking;
        private View touchedScrollBody;
        private float downRawX;
        private float downRawY;
        private float startTranslation;
        private VelocityTracker velocityTracker;
        private MotionLoop.Step springBackStep;

        // Pull-up-to-fullscreen interactive extension state (enabled via showExpandableHandle)
        private boolean expandableFullscreen;
        private boolean expandedFullscreen;
        private View expandHandleView;
        private GradientDrawable expandableBg;
        private int collapsedHeightPx;
        private int expandedHeightPx;
        private int currentSheetHeightPx;
        private int baseTopPadPx;
        private int expandedTopPadPx;
        private float collapsedCornerRadiusPx;
        private int startDragHeightPx;
        private boolean draggingExpand;
        private android.animation.ValueAnimator expandAnimator;

        MaxHeightLinearLayout(Context context, int maxHeightPx, int minScrollBodyPx) {
            super(context);
            this.maxHeightPx = maxHeightPx;
            this.minScrollBodyPx = minScrollBodyPx;
            this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        void setMaxHeightPx(int maxHeightPx) {
            if (this.maxHeightPx != maxHeightPx) {
                this.maxHeightPx = maxHeightPx;
                requestLayout();
            }
        }

        void setImeActive(boolean imeActive) {
            if (this.imeActive != imeActive) {
                this.imeActive = imeActive;
                requestLayout();
            }
        }

        void setScrollBody(MaxHeightScrollView body) {
            this.scrollBody = body;
        }

        void bindInteractiveDismiss(
                MainActivity host, View backdrop, boolean sideMode, Runnable onDismissRequest) {
            this.host = host;
            this.backdrop = backdrop;
            this.sideMode = sideMode;
            this.onDismissRequest = onDismissRequest;
        }

        void bindExpandableFullscreen(
                MainActivity host,
                View handleView,
                GradientDrawable bg,
                int collapsedHeightPx,
                int expandedHeightPx,
                int baseTopPadPx,
                int expandedTopPadPx,
                float collapsedCornerRadiusPx) {
            this.host = host;
            this.expandableFullscreen = true;
            this.expandedFullscreen = false;
            this.expandHandleView = handleView;
            this.expandableBg = bg;
            this.collapsedHeightPx = collapsedHeightPx;
            this.expandedHeightPx = Math.max(collapsedHeightPx + 1, expandedHeightPx);
            this.currentSheetHeightPx = collapsedHeightPx;
            this.baseTopPadPx = baseTopPadPx;
            this.expandedTopPadPx = Math.max(baseTopPadPx, expandedTopPadPx);
            this.collapsedCornerRadiusPx = Math.max(0f, collapsedCornerRadiusPx);
        }

        void updateFullscreenBounds(int liveWinHeightPx, int safeTopPx, int imeBottomPx) {
            if (!expandableFullscreen || liveWinHeightPx <= 0) return;
            int nextExpanded =
                    Math.max(collapsedHeightPx + 1, liveWinHeightPx - Math.max(0, imeBottomPx));
            int nextCollapsed =
                    Math.min(
                            nextExpanded - 1,
                            Math.max(
                                    host != null ? host.dp(300) : 300,
                                    Math.round(liveWinHeightPx * 0.62f)));
            this.collapsedHeightPx = Math.max(1, nextCollapsed);
            this.expandedHeightPx = Math.max(this.collapsedHeightPx + 1, nextExpanded);
            this.expandedTopPadPx =
                    Math.max(baseTopPadPx, safeTopPx + (host != null ? host.dp(8) : 8));
            if (!draggingExpand && expandAnimator == null) {
                applyExpandHeightPx(
                        expandedFullscreen ? this.expandedHeightPx : this.collapsedHeightPx);
            }
        }

        void toggleExpandedFullscreen() {
            if (!expandableFullscreen) return;
            animateExpandTo(!expandedFullscreen);
        }

        private void cancelExpandAnimator() {
            if (expandAnimator != null) {
                try {
                    expandAnimator.cancel();
                } catch (Throwable ignored) {
                }
                expandAnimator = null;
            }
        }

        private void applyExpandHeightPx(int nextHeightPx) {
            int clamped = Math.max(collapsedHeightPx, Math.min(expandedHeightPx, nextHeightPx));
            this.currentSheetHeightPx = clamped;
            this.maxHeightPx = clamped;
            ViewGroup.LayoutParams lp = getLayoutParams();
            if (lp != null && lp.height != clamped) {
                lp.height = clamped;
                setLayoutParams(lp);
            } else {
                requestLayout();
            }
            float progress = computeExpandProgress(clamped, collapsedHeightPx, expandedHeightPx);
            if (expandableBg != null) {
                float r = collapsedCornerRadiusPx * (1f - progress);
                expandableBg.setCornerRadii(new float[] {r, r, r, r, 0f, 0f, 0f, 0f});
            }
            int nextTopPad =
                    Math.round(baseTopPadPx + (expandedTopPadPx - baseTopPadPx) * progress);
            if (getPaddingTop() != nextTopPad) {
                setPadding(getPaddingLeft(), nextTopPad, getPaddingRight(), getPaddingBottom());
            }
            if (backdrop != null && getTranslationY() <= 0.5f) {
                backdrop.setAlpha(1f);
            }
        }

        private void animateExpandTo(final boolean fullPage) {
            cancelExpandAnimator();
            stopSpringBack();
            final int fromH =
                    currentSheetHeightPx > 0
                            ? currentSheetHeightPx
                            : Math.max(collapsedHeightPx, getHeight());
            final int toH = fullPage ? expandedHeightPx : collapsedHeightPx;
            expandedFullscreen = fullPage;
            setTranslationY(0f);
            if (host == null || MobileMotion.isReduced(host) || Math.abs(toH - fromH) <= 1) {
                applyExpandHeightPx(toH);
                return;
            }
            android.animation.ValueAnimator va = android.animation.ValueAnimator.ofInt(fromH, toH);
            va.setDuration(260L);
            va.setInterpolator(
                    Build.VERSION.SDK_INT >= 21
                            ? new android.view.animation.PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
                            : MotionTokens.createDecelerateInterpolator());
            va.addUpdateListener(anim -> applyExpandHeightPx((Integer) anim.getAnimatedValue()));
            va.addListener(
                    new android.animation.AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(android.animation.Animator animation) {
                            if (expandAnimator == va) {
                                expandAnimator = null;
                            }
                            applyExpandHeightPx(toH);
                        }
                    });
            expandAnimator = va;
            va.start();
        }

        void stopSpringBack() {
            cancelExpandAnimator();
            if (springBackStep != null) {
                MotionLoop.remove(springBackStep);
                springBackStep = null;
            }
        }

        private void recycleVelocity() {
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            stopSpringBack();
            recycleVelocity();
            super.onDetachedFromWindow();
        }

        // Some panels supply their own scroll view or virtualized ListView below a fixed header.
        private View scrollBodyAt(View view, float x, float y) {
            if (!(view instanceof ViewGroup)) return null;
            ViewGroup group = (ViewGroup) view;
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                View child = group.getChildAt(i);
                if (child.getVisibility() != View.VISIBLE) continue;
                float cx = x + group.getScrollX() - child.getX();
                float cy = y + group.getScrollY() - child.getY();
                if (cx >= 0 && cy >= 0 && cx < child.getWidth() && cy < child.getHeight()) {
                    View nested = scrollBodyAt(child, cx, cy);
                    if (nested != null) return nested;
                }
            }
            return (view instanceof ScrollView
                            || view instanceof AbsListView
                            || view instanceof android.webkit.WebView)
                    ? view
                    : null;
        }

        private boolean hasScrollableHorizontalChild(View v, float localX, float localY) {
            if (v == null || v.getVisibility() != View.VISIBLE) return false;
            if (v instanceof MobileSectionGroup.SegmentedTrackView || v instanceof AbsSeekBar) {
                return true;
            }
            if (v instanceof HorizontalScrollView) {
                return v.canScrollHorizontally(-1) || v.canScrollHorizontally(1);
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View c = vg.getChildAt(i);
                    float cx = localX - c.getLeft() + vg.getScrollX();
                    float cy = localY - c.getTop() + vg.getScrollY();
                    if (cx >= 0f
                            && cx <= c.getWidth()
                            && cy >= 0f
                            && cy <= c.getHeight()
                            && hasScrollableHorizontalChild(c, cx, cy)) {
                        return true;
                    }
                }
            }
            return false;
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (host == null || onDismissRequest == null) {
                return super.onInterceptTouchEvent(ev);
            }
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                tracking = false;
                draggingExpand = false;
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                touchedScrollBody = scrollBodyAt(this, ev.getX(), ev.getY());
                startTranslation = sideMode ? getTranslationX() : getTranslationY();
                startDragHeightPx = currentSheetHeightPx > 0 ? currentSheetHeightPx : getHeight();
                recycleVelocity();
                velocityTracker = VelocityTracker.obtain();
                velocityTracker.addMovement(ev);
                // Catching sheet mid-spring immediately interrupts the spring!
                if (springBackStep != null && Math.abs(startTranslation) > 1f) {
                    stopSpringBack();
                    tracking = true;
                    return true;
                }
                if (expandAnimator != null) {
                    cancelExpandAnimator();
                    tracking = true;
                    draggingExpand = true;
                    return true;
                }
                return false;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                if (velocityTracker != null) velocityTracker.addMovement(ev);
                float dx = ev.getRawX() - downRawX;
                float dy = ev.getRawY() - downRawY;
                if (sideMode) {
                    if (dx > touchSlop
                            && Math.abs(dx) > Math.abs(dy) * 1.25f
                            && !hasScrollableHorizontalChild(this, ev.getX(), ev.getY())) {
                        tracking = true;
                        downRawX = ev.getRawX();
                        startTranslation = getTranslationX();
                        return true;
                    }
                } else {
                    if (Math.abs(dy) > touchSlop && Math.abs(dy) > Math.abs(dx) * 1.25f) {
                        boolean inChromeHeader = (touchedScrollBody == null);
                        if (expandableFullscreen
                                && (inChromeHeader
                                        || (dy < 0f && !expandedFullscreen)
                                        || (dy > 0f
                                                && !touchedScrollBody.canScrollVertically(-1)))) {
                            tracking = true;
                            draggingExpand = true;
                            downRawY = ev.getRawY();
                            startTranslation = getTranslationY();
                            startDragHeightPx =
                                    currentSheetHeightPx > 0 ? currentSheetHeightPx : getHeight();
                            return true;
                        }
                        if (inChromeHeader
                                || (dy > 0f && !touchedScrollBody.canScrollVertically(-1))) {
                            tracking = true;
                            downRawY = ev.getRawY();
                            startTranslation = getTranslationY();
                            return true;
                        }
                    }
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                tracking = false;
                draggingExpand = false;
                recycleVelocity();
            }
            return super.onInterceptTouchEvent(ev);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (host == null || onDismissRequest == null) {
                return super.onTouchEvent(ev);
            }
            int action = ev.getActionMasked();
            if (velocityTracker != null) {
                velocityTracker.addMovement(ev);
            }
            if (action == MotionEvent.ACTION_DOWN) {
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                startTranslation = sideMode ? getTranslationX() : getTranslationY();
                startDragHeightPx = currentSheetHeightPx > 0 ? currentSheetHeightPx : getHeight();
                if (springBackStep != null) {
                    stopSpringBack();
                    tracking = true;
                }
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                float delta = sideMode ? (ev.getRawX() - downRawX) : (ev.getRawY() - downRawY);
                if (!tracking) {
                    float other = sideMode ? (ev.getRawY() - downRawY) : (ev.getRawX() - downRawX);
                    if (Math.abs(delta) > touchSlop && Math.abs(delta) > Math.abs(other) * 1.2f) {
                        tracking = true;
                        draggingExpand = !sideMode && expandableFullscreen;
                        downRawX = ev.getRawX();
                        downRawY = ev.getRawY();
                        startTranslation = sideMode ? getTranslationX() : getTranslationY();
                        startDragHeightPx =
                                currentSheetHeightPx > 0 ? currentSheetHeightPx : getHeight();
                        delta = 0f;
                    } else {
                        return true;
                    }
                }
                if (!sideMode && expandableFullscreen && draggingExpand) {
                    // Upward drag grows sheet height from collapsedHeightPx -> expandedHeightPx;
                    // downward drag shrinks back to collapsedHeightPx and seamlessly transitions
                    // into dismiss translationY once below collapsedHeightPx.
                    float rawH = startDragHeightPx - delta - startTranslation;
                    if (rawH >= collapsedHeightPx) {
                        if (getTranslationY() != 0f) setTranslationY(0f);
                        int clampedH = Math.min(expandedHeightPx, Math.round(rawH));
                        applyExpandHeightPx(clampedH);
                        if (rawH > expandedHeightPx) {
                            float over = rawH - expandedHeightPx;
                            setTranslationY(-MobileMotion.rubberBand(over, host.dp(24)));
                        }
                    } else {
                        if (currentSheetHeightPx != collapsedHeightPx) {
                            applyExpandHeightPx(collapsedHeightPx);
                        }
                        float dismissOffset = collapsedHeightPx - rawH;
                        setTranslationY(dismissOffset);
                        updateBackdropAlphaForOffset(dismissOffset);
                    }
                    return true;
                }
                float raw = startTranslation + delta;
                float extent = sideMode ? host.dp(36) : host.dp(48);
                float applied = raw >= 0f ? raw : -MobileMotion.rubberBand(-raw, extent);
                if (sideMode) {
                    setTranslationX(applied);
                } else {
                    setTranslationY(applied);
                }
                updateBackdropAlphaForOffset(applied);
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                float vel = 0f;
                if (velocityTracker != null) {
                    velocityTracker.computeCurrentVelocity(1000);
                    vel =
                            sideMode
                                    ? velocityTracker.getXVelocity()
                                    : velocityTracker.getYVelocity();
                }
                recycleVelocity();
                boolean wasTracking = tracking;
                boolean wasExpandDrag = draggingExpand;
                tracking = false;
                draggingExpand = false;
                if (!wasTracking) {
                    return true;
                }
                float currentOffset = sideMode ? getTranslationX() : getTranslationY();
                if (!sideMode && expandableFullscreen && wasExpandDrag) {
                    if (currentOffset > 1f) {
                        float size = Math.max(host.dp(140), collapsedHeightPx);
                        if (action == MotionEvent.ACTION_UP
                                && MobileMotion.shouldDismissSheetOnRelease(
                                        currentOffset, vel, size, 0.30f, host.dp(900))) {
                            onDismissRequest.run();
                        } else {
                            expandedFullscreen = false;
                            springBackToRest(currentOffset, vel);
                        }
                        return true;
                    }
                    float progress =
                            computeExpandProgress(
                                    currentSheetHeightPx, collapsedHeightPx, expandedHeightPx);
                    boolean snapFull =
                            action == MotionEvent.ACTION_UP
                                    && shouldSnapToFullPage(
                                            progress, vel, host.dp(480), expandedFullscreen);
                    animateExpandTo(snapFull);
                    return true;
                }
                float size =
                        sideMode
                                ? Math.max(host.dp(180), getWidth())
                                : Math.max(host.dp(140), getHeight());
                float flingThreshold = host.dp(900);
                if (action == MotionEvent.ACTION_UP
                        && MobileMotion.shouldDismissSheetOnRelease(
                                currentOffset, vel, size, 0.30f, flingThreshold)) {
                    onDismissRequest.run();
                } else {
                    springBackToRest(currentOffset, vel);
                }
                return true;
            }
            return super.onTouchEvent(ev);
        }

        private void updateBackdropAlphaForOffset(float offsetPx) {
            if (backdrop == null) return;
            float denom = sideMode ? Math.max(1f, getWidth()) : Math.max(1f, getHeight());
            float progress = Math.max(0f, Math.min(1f, offsetPx / denom));
            backdrop.setAlpha(1f - progress * 0.72f);
        }

        private void springBackToRest(float startOffset, float initialVelocity) {
            stopSpringBack();
            if (MobileMotion.isReduced(host) || Math.abs(startOffset) < 0.5f) {
                if (sideMode) setTranslationX(0f);
                else setTranslationY(0f);
                if (backdrop != null) backdrop.setAlpha(1f);
                return;
            }
            final MotionSpring spring =
                    new MotionSpring(
                            startOffset,
                            MotionTokens.SPRING_PLAYER_TRANSITION.motionSpringFrequency,
                            0.5f);
            spring.velocity = Math.max(-4000f, Math.min(4000f, initialVelocity));
            spring.target(0f);
            springBackStep =
                    dt -> {
                        if (!UiCompat.isAttached(this)) {
                            springBackStep = null;
                            return false;
                        }
                        boolean moving = spring.step(dt);
                        if (sideMode) setTranslationX(spring.value);
                        else setTranslationY(spring.value);
                        updateBackdropAlphaForOffset(spring.value);
                        if (!moving) {
                            if (sideMode) setTranslationX(0f);
                            else setTranslationY(0f);
                            if (backdrop != null) backdrop.setAlpha(1f);
                            springBackStep = null;
                        }
                        return moving;
                    };
            MotionLoop.add(springBackStep);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int effectiveMax = maxHeightPx;
            int hMode = MeasureSpec.getMode(heightMeasureSpec);
            int hSize = MeasureSpec.getSize(heightMeasureSpec);
            if (effectiveMax > 0) {
                int bound =
                        hMode == MeasureSpec.UNSPECIFIED
                                ? effectiveMax
                                : Math.min(hSize, effectiveMax);
                heightMeasureSpec =
                        MeasureSpec.makeMeasureSpec(
                                bound,
                                (expandableFullscreen || sideMode)
                                        ? MeasureSpec.EXACTLY
                                        : MeasureSpec.AT_MOST);
                effectiveMax = bound;
            } else if (hMode != MeasureSpec.UNSPECIFIED) {
                effectiveMax = hSize;
            }

            if (scrollBody != null && effectiveMax > 0) {
                int chromeH = getPaddingTop() + getPaddingBottom();
                int childHSpec = MeasureSpec.makeMeasureSpec(effectiveMax, MeasureSpec.AT_MOST);
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (child == scrollBody || child.getVisibility() == View.GONE) continue;
                    // Respect child LayoutParams (e.g. 4dp drag handle) instead of passing
                    // AT_MOST(effectiveMax) raw to View.onMeasure which returns effectiveMax!
                    measureChildWithMargins(child, widthMeasureSpec, 0, childHSpec, 0);
                    chromeH += child.getMeasuredHeight();
                    if (child.getLayoutParams() instanceof MarginLayoutParams) {
                        MarginLayoutParams mlp = (MarginLayoutParams) child.getLayoutParams();
                        chromeH += mlp.topMargin + mlp.bottomMargin;
                    }
                }
                int remaining =
                        imeActive
                                ? Math.max(1, effectiveMax - chromeH)
                                : computeRemainingScrollHeightPx(
                                        effectiveMax, chromeH, minScrollBodyPx);
                scrollBody.setMaxHeightPx(remaining);
            }

            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    static final class MaxHeightScrollView extends ScrollView {
        private int maxHeightPx;
        private boolean fillExactHeight;

        MaxHeightScrollView(Context context) {
            super(context);
        }

        void setMaxHeightPx(int px) {
            this.maxHeightPx = px;
        }

        void setFillExactHeight(boolean fillExactHeight) {
            this.fillExactHeight = fillExactHeight;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (maxHeightPx > 0) {
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int size = MeasureSpec.getSize(heightMeasureSpec);
                int bound =
                        mode == MeasureSpec.UNSPECIFIED ? maxHeightPx : Math.min(size, maxHeightPx);
                heightMeasureSpec =
                        MeasureSpec.makeMeasureSpec(
                                bound, fillExactHeight ? MeasureSpec.EXACTLY : MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }
}
