package com.pilipala.marcomovie;

import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Persistent, non-focusable Natural Liquid Glass (Scheme C · G1) HUD layers for TV live playback.
 */
final class TvLiveOsd extends FrameLayout {
    private static final long BANNER_TIMEOUT_MS = 4000L;
    private static final long STATUS_TIMEOUT_MS = 3000L;
    private static final long GLASS_REFRESH_MS = 500L;
    private static final int MAX_GLASS_SAMPLES_PER_SHOW = 8;

    private static final ThreadPoolExecutor GLASS_WORK =
            new ThreadPoolExecutor(
                    0,
                    1,
                    15L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(2),
                    new ThreadPoolExecutor.DiscardOldestPolicy());

    private final MainActivity a;
    private final LiveSession session;
    private final boolean reducedTransparency;
    private final FrameLayout banner;
    private final LinearLayout topGlassPill;
    private final TvLiveLiquidGlass topGlass;
    private final FrameLayout contents;
    private final TvLiveLiquidGlass mainGlass;
    private final TextView number;
    private final TextView name;
    private final TextView spec;
    private final LinearLayout specChipRow;
    private final TextView source;
    private final View topDiv1;
    private final TextView lineSep;
    private final TextView monogram;
    private final ImageView logo;
    private final TextView programme;
    private final LinearLayout timeline;
    private final TextView programmeTime;
    private final TextView upcoming;
    private final TextView remaining;
    private final TvLiveLiquidGlass.OpticalProgressView opticalProgress;
    private final TextView shortcuts;
    private final TextView state;
    private final View stateDot;
    private final TextView line;
    private final View topDiv2;
    private final TextView bannerClock;
    private final TextView persistentClock;
    private final TvLiveNumberInput numberInput;
    private final TextView statusChip;
    private final Runnable hideBanner = this::hideBannerIfReady;
    private final Runnable hideStatus;
    private final Runnable refreshGlass = this::captureLiveGlass;
    private final Runnable clockTick = this::tickWallClock;
    private String lastClockText = "";
    private boolean numberInputVisible;

    private ChannelVm shown;
    private LiveCatalog.Channel diypRequestedChannel;
    private String shownLogo;
    private int logoGeneration;
    private List<String> runtimeBadges = Collections.emptyList();
    private int runtimeVideoW;
    private int runtimeVideoH;
    private String lastSpecSignature = "";
    private boolean previewing;
    private boolean awaitingAttach;
    private long previewBack = -1;
    private boolean bufferNotice;
    private boolean connecting;
    private final TvLiveInputPolicy.Buffering buffering = new TvLiveInputPolicy.Buffering();
    private boolean errored;
    private boolean infoArmed;
    private LinearLayout terminalCard;

    private int glassGeneration;
    private boolean glassCaptureInFlight;
    private int glassSampleCount;

    TvLiveOsd(MainActivity a, LiveSession session) {
        super(a);
        this.a = a;
        this.session = session;
        this.reducedTransparency = TvLiveStyle.reducedTransparency(a);
        setTag("live-osd");
        setClipChildren(false);
        setFocusable(false);

        banner = new FrameLayout(a);
        banner.setTag("live-banner");
        banner.setClipChildren(false);
        addView(banner, new FrameLayout.LayoutParams(-1, -1));

        int inset = a.dp(32);
        int safeTop = a.dp(22);

        // Gentle borderless ambient floor vignette strictly behind the bottom capsule so crisp
        // white Liquid Glass typography stays readable even over pure-white broadcast tickers.
        if (!reducedTransparency) {
            View bottomVignette = new View(a);
            bottomVignette.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            bottomVignette.setBackground(
                    new GradientDrawable(
                            GradientDrawable.Orientation.BOTTOM_TOP,
                            new int[] {0x66000000, 0x24000000, 0x00000000}));
            banner.addView(
                    bottomVignette, new FrameLayout.LayoutParams(-1, a.dp(132), Gravity.BOTTOM));
        }

        // 1. Top-Right Unified G1 Liquid Glass Dual-Pill (Status · Group/Line | Clock)
        // Top-left remains completely unobstructed for sports scoreboards and channel watermarks.
        topGlassPill = a.row();
        topGlassPill.setTag("live-top-glass-pill");
        topGlassPill.setGravity(Gravity.CENTER_VERTICAL);
        topGlassPill.setPadding(a.dp(14), 0, a.dp(14), 0);
        topGlass = new TvLiveLiquidGlass(a, a.dp(17), reducedTransparency, true);
        topGlassPill.setBackground(topGlass);
        UiCompat.setElevation(topGlassPill, a.dp(8));

        stateDot = new View(a);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(a.dp(7), a.dp(7));
        dotLp.rightMargin = a.dp(6);
        topGlassPill.addView(stateDot, dotLp);

        state = label(11.5f, TvLiveStyle.TEXT);
        state.setTag("live-banner-state");
        state.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        topGlassPill.addView(state, new LinearLayout.LayoutParams(-2, -2));

        topDiv1 = buildVerticalDivider(a.dp(12));
        LinearLayout.LayoutParams div1Lp =
                new LinearLayout.LayoutParams(Math.max(1, a.dp(1)), a.dp(12));
        div1Lp.leftMargin = a.dp(10);
        div1Lp.rightMargin = a.dp(10);
        topGlassPill.addView(topDiv1, div1Lp);

        source = label(11.5f, 0xf2ffffff);
        source.setMaxWidth(a.dp(156));
        topGlassPill.addView(source, new LinearLayout.LayoutParams(-2, -2));

        lineSep = label(11.5f, 0x99ffffff, " · ");
        lineSep.setVisibility(GONE);
        topGlassPill.addView(lineSep, new LinearLayout.LayoutParams(-2, -2));

        line = label(11.5f, 0xf6ffffff);
        line.setTag("live-banner-line");
        line.setMaxWidth(a.dp(104));
        topGlassPill.addView(line, new LinearLayout.LayoutParams(-2, -2));

        topDiv2 = buildVerticalDivider(a.dp(12));
        LinearLayout.LayoutParams div2Lp =
                new LinearLayout.LayoutParams(Math.max(1, a.dp(1)), a.dp(12));
        div2Lp.leftMargin = a.dp(10);
        div2Lp.rightMargin = a.dp(10);
        topGlassPill.addView(topDiv2, div2Lp);

        float u = PlayerChrome.modernUnit(a);
        bannerClock = a.text("", 14.5f, 0xfaffffff);
        bannerClock.setTag("live-banner-clock");
        bannerClock.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, u * 14.8f);
        bannerClock.setTypeface(Typeface.create(PlayerChrome.HUD_CLOCK_FONT_FAMILY, Typeface.BOLD));
        bannerClock.setFontFeatureSettings("tnum");
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            bannerClock.setLetterSpacing(0.04f);
        }
        bannerClock.setIncludeFontPadding(false);
        bannerClock.setSingleLine();
        applyGlassTextShadow(bannerClock);
        topGlassPill.addView(bannerClock, new LinearLayout.LayoutParams(-2, -2));

        FrameLayout.LayoutParams topPillLp =
                new FrameLayout.LayoutParams(-2, a.dp(34), Gravity.TOP | Gravity.RIGHT);
        topPillLp.topMargin = safeTop;
        topPillLp.rightMargin = inset;
        banner.addView(topGlassPill, topPillLp);

        // 2. Bottom Centered Natural Liquid Glass Floating Capsule + Whisper Key Hints
        LinearLayout bottomDeck = a.vertical();
        bottomDeck.setGravity(Gravity.CENTER_HORIZONTAL);
        bottomDeck.setClipChildren(false);
        bottomDeck.setClipToPadding(false);

        contents = new FrameLayout(a);
        contents.setTag("live-banner-programme-card");
        contents.setFocusable(false);
        contents.setClipChildren(true);
        contents.setClipToPadding(true);
        int capsuleH = a.dp(74);
        mainGlass = new TvLiveLiquidGlass(a, capsuleH * 0.5f, reducedTransparency, false);
        contents.setBackground(mainGlass);
        UiCompat.setElevation(contents, a.dp(10));

        LinearLayout innerRow = a.row();
        innerRow.setGravity(Gravity.CENTER_VERTICAL);
        innerRow.setPadding(a.dp(22), a.dp(9), a.dp(24), a.dp(11));

        // Left Identity Cluster: Frameless Real Station Logo (NO circular colored avatar!)
        FrameLayout logoBox = new FrameLayout(a);
        logoBox.setTag("live-banner-logo-slot");
        logoBox.setBackground(null);

        monogram = label(11f, TvLiveStyle.TEXT);
        monogram.setGravity(Gravity.CENTER);
        monogram.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        monogram.setBackground(buildGlassChipDrawable(0x22ffffff, 0x46ffffff, a.dp(10)));
        FrameLayout.LayoutParams monoLp =
                new FrameLayout.LayoutParams(a.dp(50), a.dp(30), Gravity.CENTER);
        logoBox.addView(monogram, monoLp);

        logo = new ImageView(a);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setPadding(a.dp(1), a.dp(1), a.dp(1), a.dp(1));
        logo.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        logoBox.addView(logo, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout.LayoutParams logoBoxLp = new LinearLayout.LayoutParams(a.dp(58), a.dp(38));
        innerRow.addView(logoBox, logoBoxLp);

        // Channel Number + Title + Glass Spec Chips
        LinearLayout titleCol = a.vertical();
        titleCol.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(-2, -2);
        titleColLp.leftMargin = a.dp(11);
        innerRow.addView(titleCol, titleColLp);

        LinearLayout titleLine = a.row();
        titleLine.setGravity(Gravity.CENTER_VERTICAL);
        titleCol.addView(titleLine, new LinearLayout.LayoutParams(-2, -2));

        number = label(10.5f, TvLiveStyle.TEXT);
        number.setTag("live-banner-number");
        number.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        number.setPadding(a.dp(7), a.dp(1.5f), a.dp(7), a.dp(1.5f));
        number.setBackground(buildGlassChipDrawable(0x28ffffff, 0x4cffffff, a.dp(99)));
        titleLine.addView(number, new LinearLayout.LayoutParams(-2, -2));

        name = label(16.5f, TvLiveStyle.TEXT);
        name.setTag("live-banner-name");
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        name.setMaxWidth(a.dp(206));
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(-2, -2);
        nameLp.leftMargin = a.dp(7);
        titleLine.addView(name, nameLp);

        specChipRow = a.row();
        specChipRow.setTag("live-banner-spec-chips");
        specChipRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams chipRowLp = new LinearLayout.LayoutParams(-2, -2);
        chipRowLp.topMargin = a.dp(4);
        specChipRow.setVisibility(GONE);
        titleCol.addView(specChipRow, chipRowLp);

        // Keep semantic spec label wired for accessibility and existing test contracts
        spec = label(10f, 0xdcffffff);
        spec.setTag("live-banner-spec");
        spec.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        spec.setVisibility(GONE);
        titleCol.addView(spec, new LinearLayout.LayoutParams(0, 0));

        // Tapered Luminous Vertical Divider between Channel Identity and EPG Programme
        View midDiv = buildVerticalDivider(a.dp(38));
        LinearLayout.LayoutParams midDivLp =
                new LinearLayout.LayoutParams(Math.max(1, a.dp(1)), a.dp(38));
        midDivLp.leftMargin = a.dp(16);
        midDivLp.rightMargin = a.dp(16);
        innerRow.addView(midDiv, midDivLp);

        // Right EPG Programme Cluster
        LinearLayout epgCol = a.vertical();
        epgCol.setGravity(Gravity.CENTER_VERTICAL);
        innerRow.addView(epgCol, new LinearLayout.LayoutParams(0, -2, 1f));

        LinearLayout nowRow = a.row();
        nowRow.setGravity(Gravity.CENTER_VERTICAL);
        epgCol.addView(nowRow, new LinearLayout.LayoutParams(-1, -2));

        programme = label(14f, TvLiveStyle.TEXT);
        programme.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        programme.setTag("live-banner-programme");
        nowRow.addView(programme, new LinearLayout.LayoutParams(0, -2, 1f));

        timeline = a.row();
        timeline.setTag("live-programme-time");
        timeline.setGravity(Gravity.CENTER_VERTICAL);
        programmeTime = label(11f, 0xeeffffff);
        programmeTime.setTypeface(Typeface.MONOSPACE);
        timeline.addView(programmeTime, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams timeLp = new LinearLayout.LayoutParams(-2, -2);
        timeLp.leftMargin = a.dp(10);
        nowRow.addView(timeline, timeLp);

        LinearLayout nextRow = a.row();
        nextRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams nextRowLp = new LinearLayout.LayoutParams(-1, -2);
        nextRowLp.topMargin = a.dp(4);
        epgCol.addView(nextRow, nextRowLp);

        upcoming = label(11.5f, 0xe8ffffff);
        upcoming.setTag("live-banner-upcoming");
        nextRow.addView(upcoming, new LinearLayout.LayoutParams(0, -2, 1f));

        remaining = label(11f, 0xf4ffffff);
        remaining.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        remaining.setFontFeatureSettings("tnum");
        remaining.setVisibility(GONE);
        LinearLayout.LayoutParams remLp = new LinearLayout.LayoutParams(-2, -2);
        remLp.leftMargin = a.dp(10);
        nextRow.addView(remaining, remLp);

        contents.addView(innerRow, new FrameLayout.LayoutParams(-1, -1));

        // Integrated Optical-Fiber Progress & Connecting Shimmer along lower arc of the pill
        opticalProgress = new TvLiveLiquidGlass.OpticalProgressView(a);
        FrameLayout.LayoutParams progLp = new FrameLayout.LayoutParams(-1, a.dp(7), Gravity.BOTTOM);
        progLp.leftMargin = a.dp(36);
        progLp.rightMargin = a.dp(36);
        progLp.bottomMargin = a.dp(1);
        contents.addView(opticalProgress, progLp);

        int capsuleWidth = computeCapsuleWidth(a.windowWidth(), inset, a.dp(760));
        bottomDeck.addView(contents, new LinearLayout.LayoutParams(capsuleWidth, capsuleH));

        // Ultra-Clean External Whisper Shortcuts below the Liquid Glass Capsule
        shortcuts = label(10.5f, 0xe6ffffff);
        shortcuts.setTag("live-banner-shortcuts");
        shortcuts.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(-2, -2);
        scLp.topMargin = a.dp(6);
        bottomDeck.addView(shortcuts, scLp);

        FrameLayout.LayoutParams deckLp =
                new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        deckLp.bottomMargin = a.dp(16);
        banner.addView(bottomDeck, deckLp);
        banner.setVisibility(GONE);

        // 3. Persistent Frameless Top-Right Wall Clock matching VOD PlayerChrome styling
        persistentClock = a.text("", PlayerChrome.HUD_CLOCK_SIZE_U, 0xfaffffff);
        persistentClock.setTag("live-persistent-clock");
        persistentClock.setFocusable(false);
        persistentClock.setClickable(false);
        persistentClock.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        persistentClock.setTextSize(
                android.util.TypedValue.COMPLEX_UNIT_PX, u * PlayerChrome.HUD_CLOCK_SIZE_U);
        persistentClock.setTypeface(
                Typeface.create(PlayerChrome.HUD_CLOCK_FONT_FAMILY, Typeface.BOLD));
        persistentClock.setFontFeatureSettings("tnum");
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            persistentClock.setLetterSpacing(0.04f);
        }
        persistentClock.setIncludeFontPadding(false);
        persistentClock.setSingleLine();
        UiCompat.setShadowLayer(persistentClock, u * 3.8f, 0f, u * 1.2f, 0xd4000000);
        FrameLayout.LayoutParams pClockLp =
                new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.RIGHT);
        pClockLp.topMargin = PlayerChrome.vp(a, 20);
        pClockLp.rightMargin = PlayerChrome.vp(a, 28);
        addView(persistentClock, pClockLp);

        // 4. Matching Liquid Glass Number Input & Transient Status Pill
        numberInput =
                new TvLiveNumberInput(
                        a,
                        (owner, index) -> {
                            if (TvLiveInputPolicy.acceptsNumber(
                                    owner == a.liveSession,
                                    LiveController.isTvLivePlayback(a),
                                    a.playbackControls != null && a.playbackControls.dialogOpen,
                                    TvLiveChannelDrawer.isShowing())) {
                                LiveController.cancelLiveStep(a);
                                if (index != owner.index) {
                                    LiveController.tuneLive(
                                            a, index, LiveController.AUTO_QUALITY, "");
                                } else {
                                    owner.setActiveGroup("");
                                    if (index >= 0 && index < owner.channels.size()) {
                                        TvV17LiveScreen.rememberLiveChannel(
                                                owner.source, owner, owner.channels.get(index));
                                    }
                                    showBanner(index, !a.prepared);
                                }
                            }
                        });
        numberInput.setOnInputVisibility(
                visible -> {
                    numberInputVisible = visible;
                    syncPersistentClock();
                });
        addView(numberInput, numberInput.overlayParams());

        statusChip = label(12.5f, TvLiveStyle.TEXT);
        hideStatus = () -> fadeOut(statusChip);
        statusChip.setTag("live-status-chip");
        statusChip.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        statusChip.setPadding(a.dp(16), a.dp(8), a.dp(16), a.dp(8));
        statusChip.setBackground(new TvLiveLiquidGlass(a, a.dp(18), reducedTransparency, true));
        UiCompat.setElevation(statusChip, a.dp(8));
        FrameLayout.LayoutParams statusParams =
                new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        statusParams.setMargins(inset, safeTop, inset, 0);
        addView(statusChip, statusParams);
        statusChip.setVisibility(GONE);
        syncPersistentClock();
    }

    static boolean shouldShowPersistentClock(
            boolean clockEnabled,
            boolean bannerVisible,
            boolean numberInputVisible,
            boolean terminalShowing,
            boolean miniMode) {
        return clockEnabled
                && !bannerVisible
                && !numberInputVisible
                && !terminalShowing
                && !miniMode;
    }

    private boolean isTopRightClockEnabled() {
        return a == null
                || a.prefs == null
                || a.prefs.getBoolean(Prefs.TV_LIVE_TOP_RIGHT_CLOCK, true);
    }

    void syncPersistentClock() {
        if (a == null || persistentClock == null) return;
        boolean enabled = isTopRightClockEnabled();
        String now = PlayerChrome.formatCurrentWallTime();
        if (!now.equals(lastClockText)
                || persistentClock.length() == 0
                || (bannerClock != null && bannerClock.length() == 0)) {
            lastClockText = now;
            CharSequence styled = PlayerChrome.styledWallTime(now);
            persistentClock.setText(styled);
            if (bannerClock != null) bannerClock.setText(styled);
        }
        if (bannerClock != null) {
            bannerClock.setVisibility(enabled ? VISIBLE : GONE);
        }
        if (topDiv2 != null) {
            topDiv2.setVisibility(enabled ? VISIBLE : GONE);
        }
        boolean showPersistent =
                shouldShowPersistentClock(
                        enabled,
                        bannerVisible(),
                        numberInputVisible,
                        terminalShowing(),
                        a.miniMode);
        persistentClock.setVisibility(showPersistent ? VISIBLE : GONE);
        if (a.ui != null) {
            a.ui.removeCallbacks(clockTick);
            if (enabled && isAttachedToWindow()) {
                long delay =
                        Math.max(
                                1000L, ChannelVm.nextMinuteDelay(System.currentTimeMillis()) + 50L);
                a.ui.postDelayed(clockTick, delay);
            }
        }
    }

    private void tickWallClock() {
        if (a == null || a.isFinishing() || !isAttachedToWindow()) return;
        syncPersistentClock();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        syncPersistentClock();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (a != null && a.ui != null) a.ui.removeCallbacks(clockTick);
        super.onDetachedFromWindow();
    }

    static int computeCapsuleWidth(int viewportWidth, int insetPx, int maxWidthPx) {
        int available = Math.max(1, viewportWidth - 2 * Math.max(0, insetPx));
        return Math.max(1, Math.min(maxWidthPx, available));
    }

    /**
     * Collects concise, deduplicated display spec tags combining parsed channel-title specs and
     * runtime decoded resolution/HDR/FPS/audio metadata.
     */
    static List<String> collectDisplaySpecs(
            List<String> titleTags, List<String> runtimeBadges, int videoW, int videoH) {
        Set<String> ordered = new LinkedHashSet<>();
        boolean hasRes = false;
        String decodedRes = resolutionTag(videoW, videoH);
        if (!decodedRes.isEmpty()) {
            ordered.add(decodedRes);
            hasRes = true;
        }
        if (titleTags != null) {
            for (String raw : titleTags) {
                String tag = normalizeSpecTag(raw);
                if (tag.isEmpty()) continue;
                if (isResolutionTag(tag)) {
                    if (hasRes) continue;
                    hasRes = true;
                }
                ordered.add(tag);
            }
        }
        if (runtimeBadges != null) {
            for (String raw : runtimeBadges) {
                String tag = normalizeRuntimeBadge(raw);
                if (tag.isEmpty()) continue;
                if (isResolutionTag(tag)) {
                    if (hasRes) continue;
                    hasRes = true;
                }
                ordered.add(tag);
            }
        }
        List<String> out = new ArrayList<>(Math.min(3, ordered.size()));
        for (String tag : ordered) {
            out.add(tag);
            if (out.size() >= 3) break;
        }
        return out;
    }

    private static String resolutionTag(int width, int height) {
        if (width <= 0 || height <= 0) return "";
        int maxDim = Math.max(width, height);
        if (maxDim >= 7000) return "8K";
        if (maxDim >= 3600) return "4K";
        if (maxDim >= 2400) return "2K";
        if (maxDim >= 1800) return "1080P";
        if (maxDim >= 1200) return "720P";
        return "";
    }

    private static boolean isResolutionTag(String tag) {
        String u = tag.toUpperCase(Locale.ROOT);
        return "8K".equals(u)
                || "4K".equals(u)
                || "2K".equals(u)
                || "2160P".equals(u)
                || "1440P".equals(u)
                || "1080P".equals(u)
                || "1080I".equals(u)
                || "720P".equals(u)
                || "576I".equals(u)
                || "576P".equals(u)
                || u.contains("×");
    }

    private static String normalizeSpecTag(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty()) return "";
        String u = t.toUpperCase(Locale.ROOT);
        if ("2160P".equals(u) || "3840×2160".equals(u)) return "4K";
        if ("1920×1080".equals(u)) return "1080P";
        if ("1280×720".equals(u)) return "720P";
        return t;
    }

    private static String normalizeRuntimeBadge(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty()) return "";
        String u = t.toUpperCase(Locale.ROOT);
        if ("直播频道".equals(t) || "准备播放".equals(t)) return "";
        if (u.startsWith("MPV")
                || "原生播放".equals(t)
                || "IJK 播放".equals(t)
                || "软解播放".equals(t)
                || "系统播放".equals(t)) {
            return "";
        }
        if (u.contains("DOLBY VISION")) return "DV";
        if (u.contains("HDR10+")) return "HDR10+";
        if (u.contains("HDR10")) return "HDR10";
        if (u.contains("HLG")) return "HDR HLG";
        if ("HDR".equals(u)) return "HDR";
        if (u.contains("ATMOS")) return "ATMOS";
        if (u.startsWith("DD+")
                || u.startsWith("DD ")
                || u.startsWith("DD5")
                || u.contains("AC3")) {
            return t;
        }
        if (u.endsWith("FPS")) return t;
        if ("4K".equals(u)
                || "8K".equals(u)
                || "2K".equals(u)
                || "1080P".equals(u)
                || "720P".equals(u)) {
            return u;
        }
        return "";
    }

    private View buildVerticalDivider(int heightPx) {
        View divider = new View(a);
        divider.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        divider.setBackground(
                new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[] {0x00ffffff, 0x62ffffff, 0x00ffffff}));
        return divider;
    }

    private GradientDrawable buildGlassChipDrawable(int fillColor, int strokeColor, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        d.setStroke(Math.max(1, a.dp(0.8f)), strokeColor);
        return d;
    }

    private void applyGlassTextShadow(TextView view) {
        UiCompat.setShadowLayer(view, a.dp(3.2f), 0f, a.dp(1.1f), 0xb8000000);
    }

    private TextView label(float size, int color) {
        return label(size, color, "");
    }

    private TextView label(float size, int color, String text) {
        TextView view = a.text(text, size, color);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setIncludeFontPadding(false);
        applyGlassTextShadow(view);
        return view;
    }

    boolean owns(LiveSession owner) {
        return session == owner;
    }

    void attach(FrameLayout root) {
        if (getParent() == root) return;
        if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).removeView(this);
        root.addView(this, new FrameLayout.LayoutParams(-1, -1));
    }

    void onPlayerAttached(int index) {
        if (index < 0 || index >= session.channels.size()) return;
        if (shown == null || shown.channel != session.channels.get(index)) {
            starting(index);
        } else if (connecting) {
            bindLogo();
            updateLine();
        }
        awaitingAttach = false;
    }

    void guideUpdated() {
        if (shown == null || !bannerVisible()) return;
        shown =
                ChannelVm.of(
                        shown.channel,
                        "",
                        shown.number,
                        Collections.emptySet(),
                        session.epgGuide,
                        System.currentTimeMillis());
        bindProgramme();
    }

    void dispose() {
        clearNumber();
        stopGlassRefraction(true);
        a.ui.removeCallbacks(clockTick);
        a.ui.removeCallbacks(hideBanner);
        a.ui.removeCallbacks(hideStatus);
        banner.animate().cancel();
        statusChip.animate().cancel();
        ImageLoader.unbindBitmapTarget(a, logo);
        if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).removeView(this);
    }

    boolean handleNumber(KeyEvent event) {
        return numberInput.handle(session, event);
    }

    void clearNumber() {
        numberInput.clear();
    }

    boolean bannerVisible() {
        return banner.getVisibility() == VISIBLE;
    }

    boolean hidesBannerOnBack() {
        return TvLiveInputPolicy.hidesBannerOnBack(bannerVisible(), connecting, buffering.active());
    }

    boolean openInfo() {
        boolean open = infoArmed && bannerVisible();
        infoArmed = !open;
        return open;
    }

    void dismissBanner() {
        infoArmed = false;
        a.ui.removeCallbacks(hideBanner);
        stopGlassRefraction(false);
        fadeOut(banner);
    }

    void preview(int index) {
        if (index < 0 || index >= session.channels.size()) return;
        clearBufferNotice();
        previewing = true;
        showBanner(index, connecting);
    }

    void cancelPreview() {
        if (!previewing) return;
        previewing = false;
        if (bannerVisible()) showBanner(session.index, connecting);
    }

    void refreshActiveGroup() {
        if (bannerVisible() && !previewing) {
            showBanner(session.index, connecting);
        }
    }

    boolean handlePreviewBack(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && previewing) {
            previewBack = event.getDownTime();
            LiveController.cancelLiveStep(a);
        }
        if (previewBack != event.getDownTime()) return false;
        if (event.getAction() == KeyEvent.ACTION_UP) previewBack = -1;
        return true;
    }

    void starting(int index) {
        // Web/Emby resolution can leave the previous decoder alive until playerPage.
        // Its callbacks still own their ticket but cannot announce the new channel.
        awaitingAttach = true;
        previewing = false;
        runtimeBadges = Collections.emptyList();
        runtimeVideoW = 0;
        runtimeVideoH = 0;
        stopGlassRefraction(true);
        clearTerminal();
        clearBufferNotice();
        buffering.reset();
        errored = false;
        infoArmed = false;
        if (connecting
                && bannerVisible()
                && shown != null
                && index >= 0
                && index < session.channels.size()
                && shown.channel == session.channels.get(index)) {
            bindLogo();
            bindSpecs();
            updateLine();
        } else {
            showBanner(index, true);
        }
    }

    /** Same channel, new attempt. Closing engines can clear the activity's session meanwhile. */
    void restarting() {
        starting(session.index);
    }

    void showBanner(int index, boolean pending) {
        if (index < 0 || index >= session.channels.size()) return;
        LiveCatalog.Channel channel = session.channels.get(index);
        boolean updateContent = shown == null || shown.channel != channel;
        if (updateContent) {
            runtimeBadges = Collections.emptyList();
            runtimeVideoW = 0;
            runtimeVideoH = 0;
        }
        if ((pending || previewing) && updateContent) infoArmed = false;
        shown =
                ChannelVm.of(
                        channel,
                        "",
                        index + 1,
                        Collections.emptySet(),
                        session.epgGuide,
                        System.currentTimeMillis());
        connecting = pending || awaitingAttach;
        number.setText(shown.numberLabel);
        number.setVisibility(shown.numberLabel.isEmpty() ? GONE : VISIBLE);
        name.setText(TvLiveHudPolicy.display(shown.name, "频道 " + shown.numberLabel));
        String sourceName = session.source == null ? "" : session.source.name;
        if (session.source != null
                && LiveQualityPolicy.MERGED_SOURCE_URL.equals(session.source.url)) {
            sourceName = "智能聚合";
        }
        String groupName = "";
        if (!previewing) {
            LiveCatalog.Group preferred = session.preferredGroupFor(session.groups, channel);
            if (preferred != null && preferred.channels.contains(channel)) {
                groupName = preferred.name;
            }
        } else if (LiveSession.FAVORITES_GROUP_NAME.equals(session.activeGroupName())) {
            LiveCatalog.Group favGroup = session.favoritesGroup();
            if (favGroup != null
                    && favGroup.channels.size() >= 2
                    && favGroup.channels.contains(channel)) {
                groupName = favGroup.name;
            }
        }
        sourceName = TvLiveHudPolicy.display(sourceName, "");
        groupName = TvLiveHudPolicy.display(groupName, "");
        String groupOrSource = !groupName.isEmpty() ? groupName : sourceName;
        source.setText(groupOrSource);
        source.setVisibility(groupOrSource.isEmpty() ? GONE : VISIBLE);
        bindLogo();
        bindSpecs();
        bindProgramme();
        updateLine();
        if (!previewing && shown.nowTitle.isEmpty() && diypRequestedChannel != channel) {
            diypRequestedChannel = channel;
            LiveController.ensureChannelEpgAsync(a, session, channel, 0L, this::guideUpdated);
        }
        boolean entering = !bannerVisible();
        banner.animate().cancel();
        banner.setVisibility(VISIBLE);
        syncPersistentClock();
        if (FocusMotion.isReducedMotion(a) || !entering && (!updateContent || previewing)) {
            banner.setAlpha(1f);
            banner.setTranslationY(0f);
        } else {
            banner.setAlpha(entering ? 0f : .96f);
            banner.setTranslationY(entering ? a.dp(8) : 0f);
            banner.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(
                            entering
                                    ? TvLiveStyle.BANNER_ENTER_MS
                                    : TvLiveStyle.BANNER_CROSSFADE_MS)
                    .setInterpolator(MotionTokens.createStandardInterpolator())
                    .start();
        }
        glassSampleCount = 0;
        scheduleGlassRefresh(entering ? 80L : 40L);
        scheduleBannerHide();
    }

    private void bindSpecs() {
        if (shown == null) return;
        spec.setText(shown.specBadge);
        List<String> tags =
                collectDisplaySpecs(
                        shown.specTags,
                        previewing ? Collections.emptyList() : runtimeBadges,
                        previewing ? 0 : runtimeVideoW,
                        previewing ? 0 : runtimeVideoH);
        StringBuilder sig = new StringBuilder();
        for (int i = 0; i < tags.size(); i++) {
            if (i > 0) sig.append('|');
            sig.append(tags.get(i));
        }
        String nextSig = sig.toString();
        if (nextSig.equals(lastSpecSignature)) {
            specChipRow.setVisibility(tags.isEmpty() ? GONE : VISIBLE);
            return;
        }
        lastSpecSignature = nextSig;
        specChipRow.removeAllViews();
        if (tags.isEmpty()) {
            specChipRow.setVisibility(GONE);
            return;
        }
        for (int i = 0; i < tags.size(); i++) {
            String tag = tags.get(i);
            String u = tag.toUpperCase(Locale.ROOT);
            boolean is4k = "4K".equals(u) || "8K".equals(u);
            boolean isHdr = u.contains("HDR") || u.contains("HLG") || "DV".equals(u);
            int fill = is4k ? 0x38fde047 : isHdr ? 0x307dd3fc : 0x24ffffff;
            int stroke = is4k ? 0x7cfef08a : isHdr ? 0x68bae6fd : 0x48ffffff;
            int fg = is4k ? 0xfffef9c3 : isHdr ? 0xffe0f2fe : TvLiveStyle.TEXT;
            TextView chip = label(9.5f, fg, tag);
            chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            chip.setPadding(a.dp(6.5f), a.dp(1.5f), a.dp(6.5f), a.dp(1.5f));
            chip.setBackground(buildGlassChipDrawable(fill, stroke, a.dp(99)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            if (i > 0) lp.leftMargin = a.dp(4.5f);
            specChipRow.addView(chip, lp);
        }
        specChipRow.setVisibility(VISIBLE);
    }

    private void bindProgramme() {
        if (shown == null) return;
        // Wall-clock EPG progress only — never a seek bar or buffer estimate.
        String current = TvLiveHudPolicy.display(shown.nowTitle, "");
        programme.setText(current.isEmpty() ? session.epgLoading ? "正在获取节目单…" : "暂无节目单" : current);
        programme.setTextColor(current.isEmpty() ? 0xd2ffffff : TvLiveStyle.TEXT);
        int split = shown.nowRange.indexOf('-');
        boolean timed =
                !current.isEmpty()
                        && shown.hasProgress
                        && split > 0
                        && split < shown.nowRange.length() - 1;
        timeline.setVisibility(timed ? VISIBLE : GONE);
        if (timed) {
            programmeTime.setText(shown.nowRange);
        }
        TvLiveHudPolicy.State phase =
                TvLiveHudPolicy.state(previewing, errored, connecting, buffering.active());
        opticalProgress.bind(shown.progress, timed, phase.waiting());

        String next =
                shown.upcoming.isEmpty() ? "" : TvLiveHudPolicy.display(shown.upcoming.get(0), "");
        if (!next.isEmpty()) {
            upcoming.setText("接下来 · " + next);
            upcoming.setVisibility(VISIBLE);
        } else if (current.isEmpty()) {
            upcoming.setText("按 OK 浏览频道 · 按 → 切换线路");
            upcoming.setVisibility(VISIBLE);
        } else {
            upcoming.setText("");
            upcoming.setVisibility(GONE);
        }
        if (timed && shown.remainingMinutes > 0) {
            remaining.setText("剩 " + shown.remainingMinutes + " 分钟");
            remaining.setVisibility(VISIBLE);
        } else {
            remaining.setVisibility(GONE);
        }
    }

    private void bindLogo() {
        if (shown == null) return;
        monogram.setText(LivePreferences.channelMonogram(TvLiveHudPolicy.display(shown.name, "台")));
        // A held arrow browses the schedule without firing a burst of network logo fetches.
        String target = previewing ? "" : shown.logo;
        if (target.equals(shownLogo) && logoGeneration == a.generation) return;
        shownLogo = target;
        logoGeneration = a.generation;
        TvLiveChannelDrawer.bindChannelLogo(a, logo, monogram, target);
    }

    void prepared(List<String> badges, int width, int height) {
        if (awaitingAttach
                || terminalShowing()
                || shown == null
                || session.index < 0
                || session.index >= session.channels.size()
                || (!previewing && shown.channel != session.channels.get(session.index))) return;
        boolean wasWaiting = connecting || errored;
        connecting = false;
        errored = false;
        runtimeBadges = badges == null ? Collections.emptyList() : new ArrayList<>(badges);
        runtimeVideoW = width;
        runtimeVideoH = height;
        bindSpecs();
        updateLine();
        if (bannerVisible()) {
            scheduleGlassRefresh(90L);
        }
        if (wasWaiting) scheduleBannerHide();
    }

    void onBuffering(boolean active) {
        if (awaitingAttach || terminalShowing()) return;
        boolean recovered = buffering.active() && !active;
        TvLiveInputPolicy.Buffering.Notice notice =
                buffering.update(active, connecting, SystemClock.elapsedRealtime());
        if (notice != TvLiveInputPolicy.Buffering.Notice.NONE) {
            if (notice == TvLiveInputPolicy.Buffering.Notice.BANNER && !previewing) {
                showBanner(session.index, false);
            } else if (!previewing && !bannerVisible()) {
                status("正在缓冲…");
                bufferNotice = true;
            }
        }
        if (recovered) {
            clearBufferNotice();
            scheduleBannerHide();
        }
        if (bannerVisible()) updateLine();
    }

    private void clearBufferNotice() {
        if (!bufferNotice) return;
        bufferNotice = false;
        a.ui.removeCallbacks(hideStatus);
        fadeOut(statusChip);
    }

    void onError() {
        if (awaitingAttach || terminalShowing()) return;
        clearBufferNotice();
        buffering.reset();
        errored = true;
        connecting = false;
        stopGlassRefraction(true);
        if (!bannerVisible()) showBanner(session.index, false);
        updateLine();
        scheduleBannerHide();
    }

    boolean terminalShowing() {
        return terminalCard != null && terminalCard.getVisibility() == VISIBLE;
    }

    void showTerminal(String reason) {
        awaitingAttach = false;
        clearTerminal();
        clearBufferNotice();
        dismissBanner();
        clearNumber();
        errored = true;
        connecting = false;
        buffering.reset();
        terminalCard = a.vertical();
        terminalCard.setTag("live-terminal-card");
        terminalCard.setClipChildren(false);
        terminalCard.setClipToPadding(false);
        terminalCard.setPadding(a.dp(24), a.dp(24), a.dp(24), a.dp(24));
        terminalCard.setBackground(TvLiveStyle.panel(a, TvLiveStyle.BANNER_RADIUS));
        TextView title = label(TvLiveStyle.T_H1, TvLiveStyle.TEXT, "直播暂时无法播放");
        title.setTypeface(null, Typeface.BOLD);
        terminalCard.addView(title, new LinearLayout.LayoutParams(-1, a.dp(40)));
        TextView detail =
                label(
                        TvLiveStyle.T_BODY,
                        TvLiveStyle.MUTED,
                        TvLiveHudPolicy.display(reason, "当前线路连接失败，请重试或选择其他频道。"));
        detail.setSingleLine(false);
        detail.setMaxLines(2);
        terminalCard.addView(detail, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout buttons = a.row();
        buttons.setClipChildren(false);
        buttons.setClipToPadding(false);
        buttons.setPadding(a.dp(4), a.dp(4), a.dp(4), a.dp(4));
        TvLivePill retry =
                new TvLivePill(
                        a,
                        "重试",
                        TvLiveGlyphs.Icon.REFRESH,
                        "live-terminal-retry",
                        () -> LiveController.retryLiveChannel(a));
        TvLivePill next =
                new TvLivePill(
                        a,
                        "下一台",
                        TvLiveGlyphs.Icon.CHEVRON_RIGHT,
                        "live-terminal-next",
                        () ->
                                LiveController.tuneLive(
                                        a, session.step(1), LiveController.AUTO_QUALITY));
        TvLivePill drawer =
                new TvLivePill(
                        a,
                        "频道列表",
                        TvLiveGlyphs.Icon.MORE,
                        "live-terminal-drawer",
                        () -> LiveController.chooseLiveChannel(a));
        TvLivePill[] actions =
                session.channels.size() > 1
                        ? new TvLivePill[] {retry, next, drawer}
                        : new TvLivePill[] {retry, drawer};
        for (int i = 0; i < actions.length; i++) {
            TvLivePill button = actions[i];
            LinearLayout.LayoutParams params =
                    new LinearLayout.LayoutParams(0, a.dp(TvLiveStyle.PILL_HEIGHT), 1f);
            if (i > 0) params.leftMargin = a.dp(12);
            buttons.addView(button, params);
            button.setNextFocusUpId(button.getId());
            button.setNextFocusDownId(button.getId());
            button.setNextFocusLeftId(actions[Math.max(0, i - 1)].getId());
            button.setNextFocusRightId(actions[Math.min(actions.length - 1, i + 1)].getId());
        }
        LinearLayout.LayoutParams actionsParams = new LinearLayout.LayoutParams(-1, -2);
        actionsParams.topMargin = a.dp(20);
        terminalCard.addView(buttons, actionsParams);
        addView(
                terminalCard,
                new FrameLayout.LayoutParams(
                        Math.min(a.dp(464), a.windowWidth() - a.dp(TvLiveStyle.PAGE_X * 2)),
                        -2,
                        Gravity.CENTER));
        retry.requestFocus();
        syncPersistentClock();
    }

    private void clearTerminal() {
        if (terminalCard == null) return;
        removeView(terminalCard);
        terminalCard = null;
        syncPersistentClock();
    }

    void status(String message) {
        bufferNotice = false;
        statusChip.animate().cancel();
        statusChip.setAlpha(1f);
        statusChip.setText(message);
        statusChip.setVisibility(VISIBLE);
        a.ui.removeCallbacks(hideStatus);
        a.ui.postDelayed(hideStatus, STATUS_TIMEOUT_MS);
    }

    private void updateLine() {
        if (shown == null) return;
        Cms.Episode episode = a.playbackControls == null ? null : a.playbackControls.resolved;
        int selected = -1;
        int count = shown.lineCount;
        if (!connecting && episode != null && episode.media != null) {
            org.json.JSONArray choices = episode.media.optJSONArray("qualities");
            if (choices != null && choices.length() > 0) count = choices.length();
            selected = LiveQualityPolicy.checkedQualityIndex(episode.media, count);
        }
        TvLiveHudPolicy.State phase =
                TvLiveHudPolicy.state(previewing, errored, connecting, buffering.active());
        int dotColor;
        int stateColor;
        switch (phase) {
            case LIVE:
                dotColor = 0xff4ade80;
                stateColor = 0xffdcfce7;
                break;
            case PREVIEW:
                dotColor = 0xfffde047;
                stateColor = 0xfffef9c3;
                break;
            case ERROR:
                dotColor = 0xfffb7185;
                stateColor = 0xffffe4e6;
                break;
            default:
                dotColor = 0xff7dd3fc;
                stateColor = 0xffe0f2fe;
                break;
        }
        state.setText(phase.label);
        state.setTextColor(stateColor);
        stateDot.setBackground(TvLiveStyle.rounded(a, dotColor, 4));

        shortcuts.setText(
                previewing
                        ? "↑ ↓ 继续选台   ·   松开确认换台   ·   返回 取消"
                        : "↑ ↓ 换台   ·   OK 频道列表   ·   → 线路与设置   ·   数字键直达");
        shortcuts.setVisibility(a.windowWidth() >= a.dp(640) ? VISIBLE : GONE);

        String lineLabel =
                previewing
                        ? "松开换台"
                        : connecting || errored || count <= 1
                                ? ""
                                : selected < 0
                                        ? count + " 条线路"
                                        : "线路 " + (selected + 1) + "/" + count;
        line.setText(lineLabel);
        line.setVisibility(lineLabel.isEmpty() ? GONE : VISIBLE);
        boolean hasSource = source.getVisibility() == VISIBLE && source.getText().length() > 0;
        boolean hasLine = !lineLabel.isEmpty();
        lineSep.setVisibility(hasSource && hasLine ? VISIBLE : GONE);
        topDiv1.setVisibility(hasSource || hasLine ? VISIBLE : GONE);

        int split = shown.nowRange.indexOf('-');
        boolean timed =
                !TvLiveHudPolicy.display(shown.nowTitle, "").isEmpty()
                        && shown.hasProgress
                        && split > 0
                        && split < shown.nowRange.length() - 1;
        opticalProgress.bind(shown.progress, timed, phase.waiting());
    }

    // ---------------- Live Video Backdrop Refraction Sampler ----------------

    private VideoOutput findVideoOutput() {
        if (a == null || a.playbackLayer == null) return null;
        for (int i = 0; i < a.playbackLayer.getChildCount(); i++) {
            View child = a.playbackLayer.getChildAt(i);
            if (child instanceof VideoOutput) return (VideoOutput) child;
        }
        return null;
    }

    private void scheduleGlassRefresh(long delayMs) {
        if (reducedTransparency || a == null || a.ui == null) return;
        a.ui.removeCallbacks(refreshGlass);
        if (!bannerVisible()
                || previewing
                || connecting
                || errored
                || !a.prepared
                || glassSampleCount >= MAX_GLASS_SAMPLES_PER_SHOW) {
            return;
        }
        a.ui.postDelayed(refreshGlass, Math.max(0L, delayMs));
    }

    private void stopGlassRefraction(boolean clearBitmaps) {
        glassGeneration++;
        glassCaptureInFlight = false;
        if (a != null && a.ui != null) a.ui.removeCallbacks(refreshGlass);
        if (clearBitmaps) {
            mainGlass.clearRefractedBitmap();
            topGlass.clearRefractedBitmap();
        }
    }

    private void captureLiveGlass() {
        if (reducedTransparency
                || glassCaptureInFlight
                || !bannerVisible()
                || previewing
                || connecting
                || errored
                || !a.prepared
                || a.isFinishing()) {
            return;
        }
        final VideoOutput vo = findVideoOutput();
        if (vo == null || vo.getWidth() <= 0 || vo.getHeight() <= 0) return;
        if (contents.getWidth() <= 0 || contents.getHeight() <= 0) {
            scheduleGlassRefresh(80L);
            return;
        }
        final int[] voLoc = new int[2];
        final int[] mainLoc = new int[2];
        final int[] topLoc = new int[2];
        vo.getLocationInWindow(voLoc);
        contents.getLocationInWindow(mainLoc);
        topGlassPill.getLocationInWindow(topLoc);

        final float voW = vo.getWidth();
        final float voH = vo.getHeight();
        final float animDy = banner.getTranslationY();
        final float mLeft = (mainLoc[0] - voLoc[0]) / voW;
        final float mTop = (mainLoc[1] - animDy - voLoc[1]) / voH;
        final float mRight = (mainLoc[0] + contents.getWidth() - voLoc[0]) / voW;
        final float mBottom = (mainLoc[1] - animDy + contents.getHeight() - voLoc[1]) / voH;

        final boolean sampleTop = topGlassPill.getWidth() > 0 && topGlassPill.getHeight() > 0;
        final float tLeft = sampleTop ? (topLoc[0] - voLoc[0]) / voW : 0f;
        final float tTop = sampleTop ? (topLoc[1] - animDy - voLoc[1]) / voH : 0f;
        final float tRight =
                sampleTop ? (topLoc[0] + topGlassPill.getWidth() - voLoc[0]) / voW : 0f;
        final float tBottom =
                sampleTop ? (topLoc[1] - animDy + topGlassPill.getHeight() - voLoc[1]) / voH : 0f;

        final int token = glassGeneration;
        glassCaptureInFlight = true;
        vo.captureLiveGlassFrame(
                160,
                90,
                frame -> {
                    if (frame == null) {
                        glassCaptureInFlight = false;
                        return;
                    }
                    if (token != glassGeneration || !bannerVisible() || a.isFinishing()) {
                        if (!frame.isRecycled()) frame.recycle();
                        glassCaptureInFlight = false;
                        return;
                    }
                    GLASS_WORK.execute(
                            () -> {
                                Bitmap mainBmp = null;
                                Bitmap topBmp = null;
                                try {
                                    mainBmp =
                                            renderCroppedGlass(frame, mLeft, mTop, mRight, mBottom);
                                    if (sampleTop) {
                                        topBmp =
                                                renderCroppedGlass(
                                                        frame, tLeft, tTop, tRight, tBottom);
                                    }
                                } catch (Throwable ignored) {
                                } finally {
                                    if (!frame.isRecycled()) frame.recycle();
                                }
                                final Bitmap finalMain = mainBmp;
                                final Bitmap finalTop = topBmp;
                                a.ui.post(
                                        () -> {
                                            glassCaptureInFlight = false;
                                            if (token != glassGeneration
                                                    || !bannerVisible()
                                                    || a.isFinishing()) {
                                                if (finalMain != null && !finalMain.isRecycled()) {
                                                    finalMain.recycle();
                                                }
                                                if (finalTop != null && !finalTop.isRecycled()) {
                                                    finalTop.recycle();
                                                }
                                                return;
                                            }
                                            if (finalMain != null) {
                                                mainGlass.setRefractedBitmap(finalMain);
                                            }
                                            if (finalTop != null) {
                                                topGlass.setRefractedBitmap(finalTop);
                                            }
                                            glassSampleCount++;
                                            scheduleGlassRefresh(GLASS_REFRESH_MS);
                                        });
                            });
                });
    }

    private static Bitmap renderCroppedGlass(
            Bitmap fullFrame, float leftNorm, float topNorm, float rightNorm, float bottomNorm) {
        int fw = fullFrame.getWidth();
        int fh = fullFrame.getHeight();
        if (fw <= 4 || fh <= 4) return null;
        int x0 = Math.max(0, Math.min(fw - 2, Math.round(leftNorm * fw)));
        int y0 = Math.max(0, Math.min(fh - 2, Math.round(topNorm * fh)));
        int x1 = Math.max(x0 + 2, Math.min(fw, Math.round(rightNorm * fw)));
        int y1 = Math.max(y0 + 2, Math.min(fh, Math.round(bottomNorm * fh)));
        int cw = x1 - x0;
        int ch = y1 - y0;
        if (cw <= 1 || ch <= 1) return null;
        int[] pixels = new int[cw * ch];
        fullFrame.getPixels(pixels, 0, cw, x0, y0, cw, ch);
        if (TvLiveLiquidGlass.isCorruptYuvZeroGreen(pixels)) return null;
        int[] rendered = TvLiveLiquidGlass.renderRefractedStrip(pixels, cw, ch, ch * 0.5f);
        return Bitmap.createBitmap(rendered, cw, ch, Bitmap.Config.ARGB_8888);
    }

    private void scheduleBannerHide() {
        a.ui.removeCallbacks(hideBanner);
        if (!previewing && !connecting && !buffering.active() && !errored)
            a.ui.postDelayed(hideBanner, BANNER_TIMEOUT_MS);
    }

    private void hideBannerIfReady() {
        if (!previewing && !connecting && !buffering.active() && !errored) dismissBanner();
    }

    private void fadeOut(View view) {
        if (view.getVisibility() != VISIBLE) return;
        view.animate().cancel();
        if (FocusMotion.isReducedMotion(a)) {
            view.setVisibility(GONE);
            if (view == banner) syncPersistentClock();
        } else {
            view.animate()
                    .alpha(0f)
                    .setDuration(TvLiveStyle.BANNER_EXIT_MS)
                    .setInterpolator(MotionTokens.createAccelerateInterpolator())
                    .withEndAction(
                            () -> {
                                view.setVisibility(GONE);
                                if (view == banner) syncPersistentClock();
                            })
                    .start();
        }
    }
}
