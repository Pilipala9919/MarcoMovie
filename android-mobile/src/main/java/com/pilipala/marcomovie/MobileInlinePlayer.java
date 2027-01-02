package com.pilipala.marcomovie;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TouchDelegate;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.pilipala.marcomovie.hud.PlayerHudPrefs;
import com.pilipala.marcomovie.hud.SpeedLockCapsule;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Portrait inline {@code 16:9} mini-player mounted at the top of {@link MobileDetailScreen} when
 * {@link Prefs#DETAIL_TAP_MODE} is {@code 0} ("详情页内嵌小窗起播"). Shares the unified engine selection,
 * fallback ladder, proxy/cache, IntroDB v4 skip evaluator, and 15s history checkpointing with
 * {@link PlaybackController}, enforces single active playback lifecycle across backgrounding /
 * lock-screen / Home return, and seamlessly hands off to landscape fullscreen with matching vector
 * cinema chrome.
 */
final class MobileInlinePlayer {
    static final long CHECKPOINT_INTERVAL_MS = 15_000L;
    static final java.util.concurrent.atomic.AtomicInteger INSTANCE_CREATION_COUNT =
            new java.util.concurrent.atomic.AtomicInteger(0);
    static final java.util.concurrent.atomic.AtomicInteger ENGINE_CREATION_COUNT =
            new java.util.concurrent.atomic.AtomicInteger(0);

    static int getInstanceCreationCount() {
        return INSTANCE_CREATION_COUNT.get();
    }

    static int getEngineCreationCount() {
        return ENGINE_CREATION_COUNT.get();
    }

    static void resetDiagnosticsForQa() {
        INSTANCE_CREATION_COUNT.set(0);
        ENGINE_CREATION_COUNT.set(0);
    }

    static final class ProgressCheckpointPolicy {
        private long lastWriteAtMs;
        private int lastSavedPosMs = -1;
        private String lastEpisodeKey = "";

        boolean shouldWrite(long nowMs, int posMs, int durMs, String episodeKey, boolean force) {
            if (durMs <= 0) return false;
            String ep = episodeKey == null ? "" : episodeKey;
            boolean episodeChanged = !ep.equals(lastEpisodeKey);
            if (force) {
                if (!episodeChanged
                        && lastSavedPosMs >= 0
                        && Math.abs(posMs - lastSavedPosMs) < 500) {
                    return false;
                }
                lastWriteAtMs = nowMs;
                lastSavedPosMs = posMs;
                lastEpisodeKey = ep;
                return true;
            }
            if (posMs < 1000 && lastSavedPosMs < 0) return false;
            if (episodeChanged
                    || lastWriteAtMs == 0L
                    || nowMs - lastWriteAtMs >= CHECKPOINT_INTERVAL_MS) {
                lastWriteAtMs = nowMs;
                lastSavedPosMs = posMs;
                lastEpisodeKey = ep;
                return true;
            }
            return false;
        }

        void reset() {
            lastWriteAtMs = 0L;
            lastSavedPosMs = -1;
            lastEpisodeKey = "";
        }
    }

    private final MainActivity a;
    private FrameLayout hostSlot;
    private final View sizeHost;
    private final View.OnLayoutChangeListener sizeListener;
    private final Runnable onClosed;
    private final FrameLayout container;
    private final FrameLayout videoArea;
    private final FrameLayout.LayoutParams slotLp;
    private final FrameLayout.LayoutParams vLp;
    private boolean hasExplicitPostureBounds;
    private VideoOutput surfaceView;
    private final SubtitleOverlayView subtitleView;
    private final TextView titleLabel;
    private final LinearLayout loadingCard;
    private final TextView statusLabel;
    private final LinearLayout retryBtn;
    private final TextView retryLbl;
    private boolean renewedDriveStream;
    private long lastDriveRenewAtMs;
    private int driveRenewCount;
    private static final int MAX_DRIVE_RENEWS_PER_EPISODE = 4;
    private static final long DRIVE_RENEW_COOLDOWN_MS = 25_000L;
    private boolean startPaused;
    private boolean userPaused;
    private boolean completed;
    private boolean playbackErrored;
    private boolean isoProbeInFlight;
    private boolean inSystemPip;
    private final java.util.List<View> pipHiddenViews = new java.util.ArrayList<>();
    private final java.util.List<Integer> pipHiddenVisibilities = new java.util.ArrayList<>();
    private boolean pendingExpandFullscreen;
    private boolean pendingExpandShortDrama;
    private final FrameLayout centerPlayBtn;
    private final MobileIcons.IconView centerPlayIcon;
    private final LinearLayout centerOrbRow;
    private final TextView specBadgePill;
    private final FrameLayout playPauseBtn;
    private final MobileIcons.IconView playPauseIcon;
    private final FrameLayout nextEpBtn;
    private final MobileIcons.IconView volumeIcon;
    private final TextView elapsedLabel;
    private final TextView totalLabel;
    private final SeekBar seekBar;
    private View inlineTopScrim;
    private View inlineBottomScrim;
    private LinearLayout inlineTopBar;
    private LinearLayout inlineBottomBar;
    private FrameLayout inlineLockBtn;
    private boolean inlineChromeVisible = true;
    private boolean inlineScreenLocked;
    private InlineGestureController inlineGesture;
    static final long INLINE_CHROME_AUTO_HIDE_MS = 3500L;
    private static final int MAX_AUTO_HIDE_SETTLE_RETRIES = 5;
    private int autoHideSettleRetries;
    private final Runnable autoHideChromeTask = this::onAutoHideInlineChromeFired;

    private boolean centerPlayShown;
    private boolean loadingCardShown;
    private boolean nextEpShown;
    static final long INLINE_SEAMLESS_LOADING_DELAY_MS = 450L;
    private Runnable delayedInlineLoadingTask;

    private Cms.Site site;
    private Cms.Video video;
    private Cms.Line activeLine;
    private Cms.Episode rawEpisode;
    private Cms.Episode resolvedEpisode;
    private WatchHistory.Entry matchedSavedBookmark;
    private String activeTmdbKey = "";
    private String activeDoubanId = "";
    private String activeMediaYear = "";
    private int tmdbId;
    private boolean isTv = true;
    private int seasonNum = 1;
    private int epNum = 1;
    private MoviePlayer player;
    private PlaybackController.EnginePlan activeEnginePlan;
    private Surface renderSurface;
    private int surfaceWidth;
    private int surfaceHeight;
    private int inlineVideoWidth;
    private int inlineVideoHeight;
    private boolean prepared;
    private boolean userSeeking;
    private boolean closed;
    private boolean closingWithTransition;
    private boolean pausedForBackground;
    private boolean inlineMuted;
    private int lastKnownPosMs;
    private int lastKnownDurMs;
    private int loadSerial;
    private long episodeToken;
    private final IntroSkipEvaluator skipEvaluator = new IntroSkipEvaluator();
    private final ProgressCheckpointPolicy checkpointPolicy = new ProgressCheckpointPolicy();

    private final Runnable ticker =
            new Runnable() {
                @Override
                public void run() {
                    if (closed || player == null || !prepared) return;
                    try {
                        a.syncAutoPip();
                        player.checkVideoStallOnTick(a.foreground);
                        int pos = player.getCurrentPosition();
                        int dur = player.getDuration();
                        if (pos > 0) lastKnownPosMs = pos;
                        if (dur > 0) lastKnownDurMs = dur;
                        int effEnd = dur > 0 ? (int) skipEvaluator.resolveEffectiveEndMs(dur) : 0;
                        NextEpisodePreloader.maybeScheduleInlineOnTick(
                                a,
                                site,
                                video,
                                activeLine,
                                rawEpisode,
                                player,
                                tmdbId,
                                isTv,
                                seasonNum,
                                pos,
                                dur,
                                effEnd);
                        if (renewedDriveStream
                                && driveRenewCount < MAX_DRIVE_RENEWS_PER_EPISODE
                                && lastDriveRenewAtMs > 0L
                                && (android.os.SystemClock.elapsedRealtime() - lastDriveRenewAtMs)
                                        >= DRIVE_RENEW_COOLDOWN_MS) {
                            renewedDriveStream = false;
                        }
                        if (!userSeeking && dur > 0) {
                            seekBar.setMax(dur);
                            seekBar.setProgress(pos);
                            updateInlineTimeLabels(pos, dur);
                        }
                        int pw = player.getVideoWidth();
                        int ph = player.getVideoHeight();
                        ViewGroup.LayoutParams svLp =
                                surfaceView != null ? surfaceView.getLayoutParams() : null;
                        boolean sizeChanged =
                                pw > 0
                                        && ph > 0
                                        && (pw != inlineVideoWidth || ph != inlineVideoHeight);
                        boolean boundsDrifted =
                                surfaceView != null
                                        && svLp != null
                                        && svLp.width > 0
                                        && svLp.height > 0
                                        && surfaceView.getWidth() > 0
                                        && surfaceView.getHeight() > 0
                                        && (Math.abs(surfaceView.getWidth() - svLp.width) > 2
                                                || Math.abs(surfaceView.getHeight() - svLp.height)
                                                        > 2);
                        if (sizeChanged || boundsDrifted) {
                            if (pw > 0 && ph > 0) {
                                inlineVideoWidth = pw;
                                inlineVideoHeight = ph;
                            }
                            applyInlineAspect();
                        }
                        if (!userSeeking && !userPaused && player.isPlaying()) {
                            boolean autoNext = a.prefs.getBoolean(Prefs.AUTO_NEXT, true);
                            int repeatMode = a.prefs.getInt(Prefs.REPEAT_MODE, 0);
                            boolean canAdvance = repeatMode != 1 && hasNextEpisode();
                            IntroSkipEvaluator.Decision decision =
                                    skipEvaluator.evaluate(
                                            pos, dur, canAdvance, autoNext || repeatMode == 2);
                            if (decision.action == IntroSkipEvaluator.ACTION_SEEK
                                    && decision.targetMs >= 0L) {
                                player.seekTo((int) decision.targetMs);
                                if (!decision.toastMessage.isEmpty()) {
                                    a.toast(decision.toastMessage);
                                }
                            } else if (decision.action == IntroSkipEvaluator.ACTION_NEXT_EPISODE) {
                                if (!decision.toastMessage.isEmpty()) {
                                    a.toast(decision.toastMessage);
                                }
                                if (stepNextEpisode()) {
                                    return;
                                }
                            }
                        }
                        saveHistoryProgress(pos, dur, false);
                    } catch (Exception ignored) {
                    }
                    a.ui.postDelayed(this, 1000);
                }
            };

    MobileInlinePlayer(MainActivity activity, FrameLayout hostSlot, Runnable onClosed) {
        INSTANCE_CREATION_COUNT.incrementAndGet();
        this.a = activity;
        this.hostSlot = hostSlot;
        this.onClosed = onClosed;

        final MobileTheme.Palette palette = MobileTheme.of(activity);
        int topInset = activity.statusBarHeight();
        int stageH = videoHeight(activity.windowWidth(), activity.windowHeight(), topInset);
        container = new FrameLayout(activity);
        container.setBackgroundColor(Color.BLACK);
        slotLp = new FrameLayout.LayoutParams(-1, stageH + topInset);
        hostSlot.removeAllViews();
        hostSlot.addView(container, slotLp);
        hostSlot.setVisibility(View.VISIBLE);

        videoArea = new FrameLayout(activity);
        vLp = new FrameLayout.LayoutParams(-1, stageH, Gravity.BOTTOM);
        container.addView(videoArea, vLp);
        videoArea.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    if (closed) return;
                    if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                        v.post(this::applyInlineAspect);
                    }
                });
        sizeHost = activity.root;
        sizeListener =
                (view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
                    if (closed || (r - l == oldR - oldL && b - t == oldB - oldT)) {
                        return;
                    }
                    if (inSystemPip) {
                        videoArea.post(this::applyInlineAspect);
                        return;
                    }
                    if (hasExplicitPostureBounds) return;
                    int inset = activity.statusBarHeight();
                    int height = videoHeight(r - l, b - t, inset);
                    if (slotLp.height == height + inset && vLp.height == height) return;
                    slotLp.width = -1;
                    slotLp.height = height + inset;
                    vLp.height = height;
                    container.setLayoutParams(slotLp);
                    videoArea.setLayoutParams(vLp);
                };
        if (sizeHost != null) sizeHost.addOnLayoutChangeListener(sizeListener);

        int initialInlineEng = activity.prefs.getInt(Prefs.PLAYER_ENGINE, 0);
        boolean initialInterpNeedsMpv =
                initialInlineEng == PlaybackController.ENGINE_MEDIA3
                        && Prefs.clampMotionInterpolationMode(
                                        activity.mobilePrefs()
                                                .getInt(Prefs.MOTION_INTERPOLATION_MODE, 0))
                                > 0;
        boolean initialCompatible =
                PlaybackController.shouldUseCompatibleVideoOutput(
                        activity.prefs.getInt(Prefs.VIDEO_OUTPUT, 0),
                        activity.prefs.getInt(Prefs.DECODER_MODE, 0) == 2,
                        MpvPlayer.isAvailable()
                                && (initialInlineEng == PlaybackController.ENGINE_MPV
                                        || initialInterpNeedsMpv));
        surfaceView = new VideoOutput(activity, initialCompatible);
        videoArea.addView(surfaceView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        subtitleView = new SubtitleOverlayView(activity);
        subtitleView.setUserDefaultStyle();
        subtitleView.setPadding(activity.dp(14), 0, activity.dp(14), activity.dp(4));
        applyInlineSubtitleStyle();
        FrameLayout.LayoutParams subLp = new FrameLayout.LayoutParams(-1, -1, Gravity.BOTTOM);
        subLp.bottomMargin = activity.dp(44);
        videoArea.addView(subtitleView, subLp);

        // Soft top & bottom gradient scrims aligned with fullscreen PlayerChrome
        View topScrim = new View(activity);
        topScrim.setBackground(
                new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[] {0xB8000000, 0x3C000000, 0x00000000}));
        videoArea.addView(topScrim, new FrameLayout.LayoutParams(-1, activity.dp(64), Gravity.TOP));
        this.inlineTopScrim = topScrim;

        View bottomScrim = new View(activity);
        bottomScrim.setBackground(
                new GradientDrawable(
                        GradientDrawable.Orientation.BOTTOM_TOP,
                        new int[] {0xCC000000, 0x4A000000, 0x00000000}));
        videoArea.addView(
                bottomScrim, new FrameLayout.LayoutParams(-1, activity.dp(68), Gravity.BOTTOM));
        this.inlineBottomScrim = bottomScrim;

        // Minimalist Inline Stage Top Bar (zero overlap with lower companion panel):
        // [Back Orb] <spacer> [Spec Badge] [Mute Orb]
        LinearLayout topBar = activity.row();
        topBar.setTag("inline-ohos-top-bar");
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(6));

        FrameLayout collapseBtn =
                buildSpatialGlassOrb(
                        activity, MobileIcons.IC_BACK, 16.5f, "收起小窗", this::closeWithTransition);
        topBar.addView(
                collapseBtn, new LinearLayout.LayoutParams(activity.dp(34), activity.dp(34)));

        titleLabel = activity.text("", 13.2f, Color.WHITE);
        titleLabel.setSingleLine(true);
        titleLabel.setEllipsize(TextUtils.TruncateAt.END);
        titleLabel.setVisibility(View.GONE);
        topBar.addView(titleLabel, new LinearLayout.LayoutParams(0, 0));
        topBar.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1f));

        specBadgePill = activity.text("HD", 10f, 0xFFF8FAFC);
        specBadgePill.setTag("inline-spec-pill");
        specBadgePill.setTypeface(null, Typeface.BOLD);
        specBadgePill.setSingleLine(true);
        specBadgePill.setPadding(
                activity.dp(7), activity.dp(2.5f), activity.dp(7), activity.dp(2.5f));
        GradientDrawable spBg = activity.bg(0x4A0E121B, 999);
        spBg.setStroke(MobileTheme.hairlinePx(activity), 0x3AFFFFFF);
        specBadgePill.setBackground(spBg);
        specBadgePill.setVisibility(View.GONE);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(-2, -2);
        spLp.rightMargin = activity.dp(6);
        topBar.addView(specBadgePill, spLp);

        FrameLayout volBtn = new FrameLayout(activity);
        volBtn.setContentDescription("切换静音");
        volBtn.setBackground(buildSpatialGlassOrbBg(activity));
        volumeIcon = MobileIcons.create(activity, MobileIcons.IC_VOLUME, 15.5f, Color.WHITE);
        volumeIcon.setStrokeWidthUnits(2.0f);
        volBtn.addView(
                volumeIcon,
                new FrameLayout.LayoutParams(
                        activity.dp(15.5f), activity.dp(15.5f), Gravity.CENTER));
        MobileMotion.bindPress(volBtn, 0.92f);
        volBtn.setOnClickListener(v -> toggleInlineMute());
        topBar.addView(volBtn, new LinearLayout.LayoutParams(activity.dp(34), activity.dp(34)));

        videoArea.addView(topBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        this.inlineTopBar = topBar;

        // Show a card only when the user can act on a playback failure.
        loadingCard = activity.vertical();
        loadingCard.setGravity(Gravity.CENTER_HORIZONTAL);
        loadingCard.setPadding(activity.dp(14), activity.dp(9), activity.dp(16), activity.dp(9));
        GradientDrawable loadBg =
                activity.bg(activity.isReducedTransparency() ? 0xEE141720 : 0xCC141720, 18);
        loadBg.setStroke(MobileTheme.hairlinePx(activity), 0x2EFFFFFF);
        loadingCard.setBackground(loadBg);

        LinearLayout statusRow = activity.row();
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusLabel = activity.text("", 12f, 0xFFF3F5F9);
        statusLabel.setSingleLine(false);
        statusLabel.setMaxLines(2);
        statusLabel.setEllipsize(TextUtils.TruncateAt.END);
        statusLabel.setMaxWidth(activity.dp(240));
        statusRow.addView(statusLabel, new LinearLayout.LayoutParams(-2, -2));
        loadingCard.addView(statusRow, new LinearLayout.LayoutParams(-2, -2));

        retryBtn = activity.row();
        retryBtn.setTag("inline-retry-pill");
        retryBtn.setGravity(Gravity.CENTER_VERTICAL);
        retryBtn.setPadding(activity.dp(12), activity.dp(5), activity.dp(12), activity.dp(5));
        retryBtn.setBackground(activity.bg(palette.accent, 999));
        MobileIcons.IconView retryIc =
                MobileIcons.create(activity, MobileIcons.IC_REFRESH, 13f, palette.accentOnFill);
        retryIc.setStrokeWidthUnits(2.1f);
        LinearLayout.LayoutParams ricLp =
                new LinearLayout.LayoutParams(activity.dp(13), activity.dp(13));
        ricLp.rightMargin = activity.dp(5);
        retryBtn.addView(retryIc, ricLp);
        retryLbl = activity.text("点击重试", 11.5f, palette.accentOnFill);
        retryLbl.setTypeface(null, Typeface.BOLD);
        retryLbl.setIncludeFontPadding(false);
        retryBtn.addView(retryLbl, new LinearLayout.LayoutParams(-2, -2));
        MobileMotion.bindPress(retryBtn, 0.92f);
        retryBtn.setOnClickListener(v -> retryInlineLoad());
        retryBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-2, -2);
        rLp.topMargin = activity.dp(8);
        loadingCard.addView(retryBtn, rLp);

        loadingCard.setVisibility(View.GONE);
        videoArea.addView(loadingCard, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        // Center HarmonyOS Spatial Glass Transport Orbs: [-10s] [▶/⏸] [+10s]
        centerOrbRow = activity.row();
        centerOrbRow.setTag("inline-center-orbs");
        centerOrbRow.setGravity(Gravity.CENTER);

        FrameLayout back10Btn = buildSpatialSeekOrb(activity, "-10s", () -> seekByDeltaMs(-10_000));
        back10Btn.setTag("inline-seek-back-10");
        LinearLayout.LayoutParams b10Lp =
                new LinearLayout.LayoutParams(activity.dp(40), activity.dp(40));
        b10Lp.rightMargin = activity.dp(22);
        centerOrbRow.addView(back10Btn, b10Lp);

        centerPlayBtn = new FrameLayout(activity);
        centerPlayBtn.setTag("inline-center-play-orb");
        centerPlayBtn.setContentDescription("播放或暂停");
        GradientDrawable cpBg =
                activity.bg(activity.isReducedTransparency() ? 0xE2121622 : 0xA6101522, 999);
        cpBg.setStroke(Math.max(1, activity.dp(1f)), 0x48FFFFFF);
        centerPlayBtn.setBackground(cpBg);
        centerPlayIcon = MobileIcons.create(activity, MobileIcons.IC_PLAY, 23f, Color.WHITE);
        centerPlayIcon.setStrokeWidthUnits(2.1f);
        FrameLayout.LayoutParams cpiLp =
                new FrameLayout.LayoutParams(activity.dp(23), activity.dp(23), Gravity.CENTER);
        centerPlayBtn.addView(centerPlayIcon, cpiLp);
        MobileMotion.bindPress(centerPlayBtn, 0.90f);
        centerPlayBtn.setOnClickListener(v -> togglePlayPause());
        centerOrbRow.addView(
                centerPlayBtn, new LinearLayout.LayoutParams(activity.dp(54), activity.dp(54)));

        FrameLayout fwd10Btn = buildSpatialSeekOrb(activity, "+10s", () -> seekByDeltaMs(10_000));
        fwd10Btn.setTag("inline-seek-fwd-10");
        LinearLayout.LayoutParams f10Lp =
                new LinearLayout.LayoutParams(activity.dp(40), activity.dp(40));
        f10Lp.leftMargin = activity.dp(22);
        centerOrbRow.addView(fwd10Btn, f10Lp);

        centerOrbRow.setVisibility(View.GONE);
        videoArea.addView(centerOrbRow, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        // Bottom minimal scrub bar: [NextEp (optional)] [elapsed] [SeekBar] [total] [Fullscreen]
        // Play/Pause lives exclusively on centerPlayBtn; Short Drama / Cast / PiP / Settings live
        // exclusively on the lower companion icon bar so zero functions duplicate across
        // upper/lower.
        LinearLayout bottomBar = activity.row();
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setPadding(activity.dp(10), activity.dp(4), activity.dp(8), activity.dp(6));

        playPauseBtn = new FrameLayout(activity);
        playPauseIcon = MobileIcons.create(activity, MobileIcons.IC_PAUSE, 17f, Color.WHITE);
        playPauseBtn.setVisibility(View.GONE);

        nextEpBtn =
                buildInlineIconButton(
                        activity,
                        MobileIcons.IC_NEXT_EP,
                        16f,
                        "下一集",
                        0x00000000,
                        () -> stepNextEpisode(true));
        nextEpBtn.setVisibility(View.GONE);
        bottomBar.addView(
                nextEpBtn, new LinearLayout.LayoutParams(activity.dp(30), activity.dp(30)));

        elapsedLabel = activity.text("00:00", 10.5f, 0xFFF3F5F9);
        elapsedLabel.setFontFeatureSettings("tnum");
        elapsedLabel.setIncludeFontPadding(false);
        elapsedLabel.setSingleLine(true);
        elapsedLabel.setPadding(activity.dp(4), 0, activity.dp(6), 0);
        bottomBar.addView(elapsedLabel, new LinearLayout.LayoutParams(-2, -2));

        seekBar = new SeekBar(activity);
        seekBar.setTag("inline-seek-bar");
        if (Build.VERSION.SDK_INT >= 29) {
            seekBar.setMinHeight(0);
        }
        seekBar.setMinimumHeight(0);
        styleInlineSeekBar(activity, seekBar, palette.accent, false);
        seekBar.setOnTouchListener(
                (v, ev) -> {
                    int act = ev.getActionMasked();
                    if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_MOVE) {
                        if (v.getParent() != null) {
                            v.getParent().requestDisallowInterceptTouchEvent(true);
                        }
                    }
                    return false;
                });
        seekBar.setOnSeekBarChangeListener(
                new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar b, int progress, boolean fromUser) {
                        if (!fromUser) return;
                        int dur = effectiveDurationMs();
                        if (dur > 0) {
                            updateInlineTimeLabels(progress, dur);
                            if (inlineGesture != null) {
                                inlineGesture.showScrubHud(
                                        "拖动至 "
                                                + PlaybackController.formatTime(progress)
                                                + " / "
                                                + PlaybackController.formatTime(dur),
                                        progress / (float) dur);
                            }
                        }
                    }

                    @Override
                    public void onStartTrackingTouch(SeekBar b) {
                        userSeeking = true;
                        cancelInlineChromeAutoHide();
                        if (inlineGesture != null) {
                            inlineGesture.cancelForControlInteraction();
                        }
                        int dur = effectiveDurationMs();
                        if (dur > 0 && b.getMax() != dur) {
                            b.setMax(dur);
                        }
                        styleInlineSeekBar(activity, b, palette.accent, true);
                    }

                    @Override
                    public void onStopTrackingTouch(SeekBar b) {
                        userSeeking = false;
                        styleInlineSeekBar(activity, b, palette.accent, false);
                        if (inlineGesture != null) {
                            inlineGesture.hideHud();
                        }
                        int dur = effectiveDurationMs();
                        if (player != null && prepared && dur > 0) {
                            int target = Math.max(0, Math.min(dur, b.getProgress()));
                            lastKnownPosMs = target;
                            updateInlineTimeLabels(target, dur);
                            player.seekToFast(target);
                        }
                        scheduleInlineChromeAutoHide();
                    }
                });
        bottomBar.addView(seekBar, new LinearLayout.LayoutParams(0, activity.dp(36), 1f));
        bottomBar.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    Rect hit = new Rect();
                    seekBar.getHitRect(hit);
                    if (!hit.isEmpty()) {
                        hit.top -= activity.dp(10);
                        hit.bottom += activity.dp(10);
                        bottomBar.setTouchDelegate(new TouchDelegate(hit, seekBar));
                    }
                });

        totalLabel = activity.text("--:--", 10.5f, 0xB8F3F5F9);
        totalLabel.setFontFeatureSettings("tnum");
        totalLabel.setIncludeFontPadding(false);
        totalLabel.setSingleLine(true);
        totalLabel.setPadding(activity.dp(6), 0, activity.dp(4), 0);
        bottomBar.addView(totalLabel, new LinearLayout.LayoutParams(-2, -2));

        FrameLayout expandBtn =
                buildInlineIconButton(
                        activity,
                        MobileIcons.IC_FULLSCREEN,
                        17f,
                        "横屏全屏",
                        0x00000000,
                        this::expandToFullscreen);
        expandBtn.setTag("inline-fullscreen");
        bottomBar.addView(
                expandBtn, new LinearLayout.LayoutParams(activity.dp(32), activity.dp(32)));

        videoArea.addView(bottomBar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        this.inlineBottomBar = bottomBar;
        this.inlineLockBtn = null;

        this.inlineGesture = new InlineGestureController(activity);
        videoArea.setOnTouchListener(this.inlineGesture);

        bindSurfaceListener(surfaceView);
    }

    static final String COMPANION_TAG_CAST = "inline-cast";
    static final String COMPANION_TAG_SHORT_DRAMA = "inline-short-drama";
    static final int COMPANION_ICON_CAST = MobileIcons.IC_CAST;

    private void bindSurfaceListener(VideoOutput output) {
        if (output == null) return;
        output.listen(
                new VideoOutput.Listener() {
                    @Override
                    public void available(Surface value) {
                        if (surfaceView != output) return;
                        renderSurface = value;
                        if (output.getWidth() > 0 && output.getHeight() > 0) {
                            surfaceWidth = output.getWidth();
                            surfaceHeight = output.getHeight();
                        }
                        if (player != null) {
                            if (surfaceWidth > 0 && surfaceHeight > 0) {
                                player.setSurfaceSize(surfaceWidth, surfaceHeight);
                            }
                            player.setSurface(value);
                            applyInlineAspect();
                            updateInlineHdr(player, player.isHdrVideo());
                        } else if (!closed
                                && !playbackErrored
                                && !completed
                                && resolvedEpisode != null) {
                            startResolvedStream();
                        }
                    }

                    @Override
                    public void resized(int width, int height) {
                        if (surfaceView != output) return;
                        surfaceWidth = width;
                        surfaceHeight = height;
                        if (player != null) player.setSurfaceSize(width, height);
                    }

                    @Override
                    public void framePresented() {
                        if (surfaceView == output && player != null) {
                            player.onSurfaceFramePresented();
                        }
                    }

                    @Override
                    public void visibilityChanged(boolean visible) {
                        if (surfaceView == output && player != null) {
                            player.onSurfaceVisibilityChanged(visible);
                        }
                    }

                    @Override
                    public void destroyed() {
                        if (surfaceView != output) return;
                        renderSurface = null;
                        if (player != null) {
                            player.setSurface(null);
                            if (!allowBackgroundAudio()) {
                                pausedForBackground = true;
                                pause();
                            }
                        }
                    }
                });
    }

    VideoOutput.RetainedSurface preserveTextureForReparent() {
        if (closed || !(player instanceof MpvPlayer) || surfaceView == null) return null;
        return surfaceView.detachTextureForHandoff();
    }

    void restoreTextureAfterReparent(VideoOutput.RetainedSurface retained) {
        if (retained == null) return;
        if (closed || player == null) {
            retained.releaseIfUnconsumed();
            return;
        }
        if (retained.isReadyForAdoption()) {
            VideoOutput adopted = new VideoOutput(a, true, retained);
            if (retained.isConsumed()) {
                replaceSurfaceOutput(adopted, true);
                if (surfaceView != null) {
                    surfaceView.setHdrContent(player.isHdrVideo());
                }
            } else {
                try {
                    player.setSurface(null);
                } catch (Throwable ignored) {
                }
                retained.releaseIfUnconsumed();
                replaceSurfaceOutput(adopted, false);
            }
        } else {
            try {
                player.setSurface(null);
            } catch (Throwable ignored) {
            }
            retained.releaseIfUnconsumed();
        }
    }

    static boolean shouldSwitchInlineToSurfaceView(
            int sdkInt,
            boolean isMpv,
            boolean isSystemPlayer,
            boolean miniMode,
            boolean inSystemPip,
            boolean currentlyUsesSurfaceView,
            int videoOutputPref,
            boolean softwareDecodeActive) {
        if (sdkInt < 24) return false;
        if (sdkInt < 26 && isSystemPlayer) return false;
        if (isMpv || miniMode || inSystemPip || currentlyUsesSurfaceView) return false;
        return !PlaybackController.shouldUseCompatibleVideoOutput(
                videoOutputPref, softwareDecodeActive, false);
    }

    private void replaceSurfaceOutput(VideoOutput replacement, boolean preserveAttachedSurface) {
        if (replacement == null || videoArea == null) return;
        VideoOutput old = surfaceView;
        if (old != null) {
            if (!preserveAttachedSurface && player != null) {
                try {
                    player.setSurface(null);
                } catch (Throwable ignored) {
                }
            }
            old.listen(null);
            if (old.getParent() == videoArea) {
                videoArea.removeView(old);
            }
            if (!preserveAttachedSurface) {
                old.release();
            }
        }
        renderSurface = null;
        surfaceView = replacement;
        videoArea.addView(replacement, 0, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        bindSurfaceListener(replacement);
        applyInlineAspect();
    }

    /**
     * Pure-JVM aspect plan for the inline mini-player that preserves the previous bounded aspect
     * box across episode switches until the new episode's decoder reports real dimensions,
     * preventing portrait short dramas from flashing or getting stuck stretched to full 16:9 width
     * when {@code onPrepared} runs ahead of {@code onVideoSizeChanged}.
     */
    static VideoAspectPolicy.LayoutPlan resolveInlineAspectPlan(
            int stageW,
            int stageH,
            int videoW,
            int videoH,
            int rawMode,
            boolean isMpv,
            boolean usesSurfaceView,
            int currentViewW,
            int currentViewH) {
        int mode = VideoAspectPolicy.clampMode(rawMode);
        if (!isMpv
                && mode == VideoAspectPolicy.MODE_FIT
                && (videoW <= 0 || videoH <= 0)
                && stageW > 0
                && stageH > 0
                && currentViewW > 0
                && currentViewH > 0
                && currentViewW <= stageW
                && currentViewH <= stageH) {
            return new VideoAspectPolicy.LayoutPlan(
                    currentViewW, currentViewH, false, 1f, 1f, VideoAspectPolicy.MODE_FIT);
        }
        return VideoAspectPolicy.compute(
                stageW, stageH, videoW, videoH, mode, isMpv, usesSurfaceView);
    }

    private void applyInlineAspect() {
        if (closed || surfaceView == null || videoArea == null) return;
        int stageW = videoArea.getWidth();
        int stageH = videoArea.getHeight();
        if (inSystemPip && a.root != null && a.root.getWidth() > 0 && a.root.getHeight() > 0) {
            stageW = stageW > 0 ? Math.min(stageW, a.root.getWidth()) : a.root.getWidth();
            stageH = stageH > 0 ? Math.min(stageH, a.root.getHeight()) : a.root.getHeight();
        }
        int vw =
                inlineVideoWidth > 0
                        ? inlineVideoWidth
                        : (player != null ? player.getVideoWidth() : 0);
        int vh =
                inlineVideoHeight > 0
                        ? inlineVideoHeight
                        : (player != null ? player.getVideoHeight() : 0);
        if (vw > 0 && vh > 0) {
            inlineVideoWidth = vw;
            inlineVideoHeight = vh;
        }
        int mode = VideoAspectPolicy.clampMode(a.prefs.getInt(Prefs.ASPECT, 0));
        boolean isMpv = player instanceof MpvPlayer;
        if (stageW <= 0 || stageH <= 0) {
            if (isMpv && player != null) {
                player.setAspectMode(mode);
            }
            return;
        }
        ViewGroup.LayoutParams curLp = surfaceView.getLayoutParams();
        int curW =
                curLp != null && curLp.width > 0
                        ? curLp.width
                        : (surfaceView.getWidth() > 0 ? surfaceView.getWidth() : 0);
        int curH =
                curLp != null && curLp.height > 0
                        ? curLp.height
                        : (surfaceView.getHeight() > 0 ? surfaceView.getHeight() : 0);
        VideoAspectPolicy.LayoutPlan plan =
                resolveInlineAspectPlan(
                        stageW,
                        stageH,
                        vw,
                        vh,
                        mode,
                        isMpv,
                        surfaceView.usesSurfaceView(),
                        curW,
                        curH);
        if (plan == null) return;
        if (player != null) {
            player.setAspectMode(plan.playerAspectMode);
            if (isMpv) {
                surfaceWidth = plan.viewWidth;
                surfaceHeight = plan.viewHeight;
                player.setSurfaceSize(plan.viewWidth, plan.viewHeight);
            }
        }
        surfaceView.setCropScale(plan.textureScaleX, plan.textureScaleY);
        boolean lpMismatch =
                !(curLp instanceof FrameLayout.LayoutParams)
                        || curLp.width != plan.viewWidth
                        || curLp.height != plan.viewHeight
                        || ((FrameLayout.LayoutParams) curLp).gravity != Gravity.CENTER;
        boolean measuredMismatch =
                surfaceView.getWidth() > 0
                        && surfaceView.getHeight() > 0
                        && (surfaceView.getWidth() != plan.viewWidth
                                || surfaceView.getHeight() != plan.viewHeight);
        if (lpMismatch || measuredMismatch) {
            surfaceView.setLayoutParams(
                    new FrameLayout.LayoutParams(plan.viewWidth, plan.viewHeight, Gravity.CENTER));
            if (videoArea.isInLayout() || surfaceView.isInLayout()) {
                videoArea.post(
                        () -> {
                            if (closed || surfaceView == null || videoArea == null) return;
                            surfaceView.requestLayout();
                            videoArea.requestLayout();
                        });
            }
        }
        if (subtitleView != null) {
            int vpLeft = (stageW - plan.viewWidth) / 2;
            int vpTop = (stageH - plan.viewHeight) / 2;
            subtitleView.setVideoViewport(vpLeft, vpTop, plan.viewWidth, plan.viewHeight);
        }
    }

    private static GradientDrawable buildSpatialGlassOrbBg(MainActivity activity) {
        GradientDrawable gd = activity.bg(0x520D111C, 999);
        gd.setStroke(MobileTheme.hairlinePx(activity), 0x3AFFFFFF);
        return gd;
    }

    private static FrameLayout buildSpatialGlassOrb(
            MainActivity activity, int icon, float sizeDp, String desc, Runnable onClick) {
        FrameLayout btn = new FrameLayout(activity);
        btn.setContentDescription(desc);
        btn.setBackground(buildSpatialGlassOrbBg(activity));
        MobileIcons.IconView iv = MobileIcons.create(activity, icon, sizeDp, Color.WHITE);
        iv.setStrokeWidthUnits(2.0f);
        int px = activity.dp(sizeDp);
        btn.addView(iv, new FrameLayout.LayoutParams(px, px, Gravity.CENTER));
        MobileMotion.bindPress(btn, 0.91f);
        btn.setOnClickListener(
                v -> {
                    if (onClick != null) onClick.run();
                });
        return btn;
    }

    private static FrameLayout buildSpatialSeekOrb(
            MainActivity activity, String label, Runnable onClick) {
        FrameLayout btn = new FrameLayout(activity);
        btn.setContentDescription(label);
        btn.setBackground(buildSpatialGlassOrbBg(activity));
        TextView tv = activity.text(label, 11f, Color.WHITE);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        btn.addView(tv, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        MobileMotion.bindPress(btn, 0.90f);
        btn.setOnClickListener(
                v -> {
                    try {
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                    } catch (Throwable ignored) {
                    }
                    if (onClick != null) onClick.run();
                });
        return btn;
    }

    void seekByDeltaMs(int deltaMs) {
        if (closed || player == null || !prepared) return;
        int dur = effectiveDurationMs();
        if (dur <= 0) return;
        int cur = lastKnownPosMs;
        try {
            cur = player.getCurrentPosition();
        } catch (Throwable ignored) {
        }
        int target = Math.max(0, Math.min(dur, cur + deltaMs));
        lastKnownPosMs = target;
        if (seekBar != null) {
            seekBar.setMax(dur);
            seekBar.setProgress(target);
        }
        updateInlineTimeLabels(target, dur);
        player.seekToFast(target);
        scheduleInlineChromeAutoHide();
        if (inlineGesture != null) {
            inlineGesture.showScrubHud(
                    (deltaMs >= 0 ? "快进 10 秒 · " : "快退 10 秒 · ")
                            + PlaybackController.formatTime(target),
                    target / (float) dur);
            a.ui.postDelayed(
                    () -> {
                        if (!closed && inlineGesture != null) inlineGesture.hideHud();
                    },
                    650L);
        }
    }

    float currentSpeedValue() {
        return PlayerSpeedSliderMath.clampAndQuantize(
                a.prefs.getFloat(Prefs.PLAY_SPEED, PlayerSpeedSliderMath.DEFAULT_SPEED));
    }

    String currentSpecText() {
        int vw = inlineVideoWidth;
        int vh = inlineVideoHeight;
        if (vw >= 3200 || vh >= 1800) return "4K";
        if (vw >= 2200 || vh >= 1200) return "2K";
        if (vw >= 1600 || vh >= 900) return "1080P";
        if (vw >= 1100 || vh >= 650) return "720P";
        return "";
    }

    void showSpeedQuickPicker() {
        showSpeedQuickPicker(null);
    }

    void showSpeedQuickPicker(final Runnable onSpeedUpdated) {
        if (closed) return;
        final float[] speeds = {0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f};
        final String[] labels = {"0.75×", "1.0× 正常", "1.25×", "1.5×", "2.0×", "3.0×"};
        float cur = currentSpeedValue();
        int sel = 1;
        for (int i = 0; i < speeds.length; i++) {
            if (Math.abs(speeds[i] - cur) < 0.06f) sel = i;
        }
        MobileBottomSheet.showPicker(
                a,
                "播放倍速",
                null,
                labels,
                sel,
                idx -> {
                    float chosen = speeds[idx];
                    a.prefs.edit().putFloat(Prefs.PLAY_SPEED, chosen).apply();
                    if (player != null) {
                        try {
                            player.setSpeed(chosen);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (onSpeedUpdated != null) {
                        onSpeedUpdated.run();
                    }
                    a.toast("播放倍速 " + PlayerSpeedSliderMath.formatSpeed(chosen));
                });
    }

    void showSubtitleQuickSheet() {
        if (closed) return;
        java.util.List<String> rawTracks =
                (player != null && prepared)
                        ? player.trackLabels(3)
                        : Collections.<String>emptyList();
        if (rawTracks == null || rawTracks.isEmpty()) {
            SubtitleOverlayView liveOverlay = (player instanceof MpvPlayer) ? null : subtitleView;
            PlaybackControls.showSubtitleAdjuster(a, liveOverlay, this::applyInlineSubtitleStyle);
            return;
        }
        final java.util.List<String> items = new java.util.ArrayList<>(rawTracks.size() + 2);
        items.add("关闭字幕");
        int selectedIdx = 0;
        for (int i = 0; i < rawTracks.size(); i++) {
            String lbl = rawTracks.get(i);
            if (lbl != null && lbl.startsWith("✓")) {
                selectedIdx = i + 1;
                lbl = lbl.replaceFirst("^✓\\s*", "");
            }
            items.add(lbl == null ? ("轨道 " + (i + 1)) : lbl);
        }
        final int trackEnd = items.size();
        items.add("字幕字号 · 粗细 · 颜色 · 位置调校");
        MobileBottomSheet.showPicker(
                a,
                "字幕与样式",
                (player != null && player.isCurrentSubtitleImageBased())
                        ? "当前为蓝光 PGS 图形字幕：支持缩放与上下位置（Media3 内核额外支持配色滤镜）"
                        : "切换内封/外挂字幕轨道，或自定义字号、粗细、颜色与位置",
                items.toArray(new String[0]),
                selectedIdx,
                idx -> {
                    if (closed) return;
                    if (idx == 0) {
                        rememberInlineSubtitleChoice(-2, null);
                        a.toast("已关闭字幕");
                    } else if (idx < trackEnd) {
                        String chosenLabel = items.get(idx);
                        rememberInlineSubtitleChoice(idx - 1, chosenLabel);
                        a.toast("字幕：" + chosenLabel);
                    } else {
                        SubtitleOverlayView liveOverlay =
                                (player instanceof MpvPlayer) ? null : subtitleView;
                        PlaybackControls.showSubtitleAdjuster(
                                a, liveOverlay, this::applyInlineSubtitleStyle);
                    }
                });
    }

    private void rememberInlineSubtitleChoice(int trackIndex, String label) {
        inlineSubtitlePrefApplied = true;
        if (player != null && prepared) {
            player.selectTrack(3, trackIndex);
        }
        if (site != null && !"live".equals(site.key)) {
            String videoKey = VideoSkipStore.videoKeyFrom(video, rawEpisode);
            if (!videoKey.isEmpty()) {
                SubtitlePreferenceStore.Selection sel =
                        new SubtitlePreferenceStore.Selection(trackIndex == -2, trackIndex, label);
                if (a.privateMode) {
                    SubtitlePreferenceStore.setPrivate(site.key, videoKey, sel);
                } else if (a.prefs != null) {
                    String raw = a.prefs.getString(Prefs.VIDEO_SUBTITLE_RECORDS, "[]");
                    String next = SubtitlePreferenceStore.write(raw, site.key, videoKey, sel);
                    a.prefs.edit().putString(Prefs.VIDEO_SUBTITLE_RECORDS, next).apply();
                }
            }
        }
    }

    void showInlineMoreSheet() {
        if (closed) return;
        int curMiniScale =
                MobileDetailScreen.clampMiniTitleScale(
                        a.mobilePrefs()
                                .getInt(
                                        Prefs.MINI_PLAYER_ARTISTIC_TITLE_SCALE,
                                        MobileDetailScreen.MINI_TITLE_SCALE_DEFAULT));
        String[] actions = {
            "弹幕样式与屏蔽设置",
            "播放倍速 (" + PlayerSpeedSliderMath.formatSpeed(currentSpeedValue()) + ")",
            "字幕样式与调校",
            "小窗艺术字大小 (" + MobileDetailScreen.describeMiniTitleScale(curMiniScale) + ")",
            "画面比例切换",
            "使用外部播放器打开",
            "收起小窗播放器"
        };
        MobileBottomSheet.showPicker(
                a,
                "小窗播放设置",
                null,
                actions,
                -1,
                idx -> {
                    if (idx == 0) {
                        DanmuSettingsPanel.showDialog(a, false, null);
                    } else if (idx == 1) {
                        showSpeedQuickPicker();
                    } else if (idx == 2) {
                        showSubtitleQuickSheet();
                    } else if (idx == 3) {
                        MobileDetailScreen.showMiniTitleSizeSheet(a, null);
                    } else if (idx == 4) {
                        int curAsp = VideoAspectPolicy.clampMode(a.prefs.getInt(Prefs.ASPECT, 0));
                        int nextAsp = (curAsp + 1) % 5;
                        a.prefs.edit().putInt(Prefs.ASPECT, nextAsp).apply();
                        applyInlineAspect();
                        String[] aspNames = {"自适应", "拉伸铺满", "16:9", "4:3", "裁切填充"};
                        a.toast("画面比例：" + aspNames[nextAsp]);
                    } else if (idx == 5) {
                        Cms.Episode target = resolvedEpisode != null ? resolvedEpisode : rawEpisode;
                        PlaybackController.launchExternalPlayer(a, video, target);
                    } else if (idx == 6) {
                        closeWithTransition();
                    }
                });
    }

    private static FrameLayout buildInlineIconButton(
            MainActivity activity,
            int icon,
            float sizeDp,
            String desc,
            int circleBg,
            Runnable onClick) {
        FrameLayout btn = new FrameLayout(activity);
        btn.setContentDescription(desc);
        if (circleBg != 0) {
            btn.setBackground(activity.bg(circleBg, 999));
        }
        MobileIcons.IconView iv = MobileIcons.create(activity, icon, sizeDp, Color.WHITE);
        iv.setStrokeWidthUnits(2.0f);
        int px = activity.dp(sizeDp);
        btn.addView(iv, new FrameLayout.LayoutParams(px, px, Gravity.CENTER));
        MobileMotion.bindPress(btn, 0.92f);
        btn.setOnClickListener(
                v -> {
                    if (onClick != null) onClick.run();
                });
        return btn;
    }

    private static void styleInlineSeekBar(
            MainActivity activity, SeekBar bar, int accent, boolean activeDrag) {
        final int barH = Math.max(2, activity.dp(activeDrag ? 4.4f : 3.2f));
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setColor(0x45FFFFFF);
        trackBg.setCornerRadius(barH * 0.5f);
        GradientDrawable secBg = new GradientDrawable();
        secBg.setColor(0x6EFFFFFF);
        secBg.setCornerRadius(barH * 0.5f);
        GradientDrawable progBg = new GradientDrawable();
        progBg.setColor(accent);
        progBg.setCornerRadius(barH * 0.5f);
        Drawable[] layers =
                new Drawable[] {
                    trackBg,
                    new ClipDrawable(secBg, Gravity.LEFT, ClipDrawable.HORIZONTAL),
                    new ClipDrawable(progBg, Gravity.LEFT, ClipDrawable.HORIZONTAL)
                };
        LayerDrawable ld =
                new LayerDrawable(layers) {
                    @Override
                    protected void onBoundsChange(Rect bounds) {
                        int cy = bounds.centerY();
                        int top = cy - barH / 2;
                        int bottom = top + barH;
                        for (int i = 0; i < getNumberOfLayers(); i++) {
                            getDrawable(i).setBounds(bounds.left, top, bounds.right, bottom);
                        }
                    }
                };
        ld.setId(0, android.R.id.background);
        ld.setId(1, android.R.id.secondaryProgress);
        ld.setId(2, android.R.id.progress);
        bar.setProgressDrawable(ld);

        int thumbSize = activity.dp(activeDrag ? 16 : 12);
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setSize(thumbSize, thumbSize);
        thumb.setColor(Color.WHITE);
        thumb.setStroke(activity.dp(activeDrag ? 2.2f : 1.5f), MobileTheme.withAlpha(accent, 0x88));
        bar.setThumb(thumb);
        bar.setThumbOffset(0);
        if (Build.VERSION.SDK_INT >= 21) {
            bar.setSplitTrack(false);
        }
        int padH = activity.dp(7);
        bar.setPadding(padH, 0, padH, 0);
    }

    private int effectiveDurationMs() {
        if (player != null && prepared) {
            try {
                int dur = player.getDuration();
                if (dur > 0) {
                    lastKnownDurMs = dur;
                    return dur;
                }
            } catch (Throwable ignored) {
            }
        }
        return Math.max(0, lastKnownDurMs);
    }

    static boolean shouldAutoHideInlineChrome(
            boolean closed,
            boolean inSystemPip,
            boolean screenLocked,
            boolean chromeVisible,
            boolean prepared,
            boolean activelyPlaying,
            boolean userSeeking,
            boolean loadingOrErrorShown) {
        return !closed
                && !inSystemPip
                && !screenLocked
                && chromeVisible
                && prepared
                && activelyPlaying
                && !userSeeking
                && !loadingOrErrorShown;
    }

    private boolean isPlaybackArmedForAutoHide() {
        return player != null
                && prepared
                && !userPaused
                && !pausedForBackground
                && !completed
                && !playbackErrored;
    }

    private void cancelInlineChromeAutoHide() {
        if (a != null && a.ui != null) {
            a.ui.removeCallbacks(autoHideChromeTask);
        }
    }

    private void scheduleInlineChromeAutoHide() {
        cancelInlineChromeAutoHide();
        autoHideSettleRetries = 0;
        if (a == null
                || a.ui == null
                || closed
                || inSystemPip
                || inlineScreenLocked
                || !inlineChromeVisible
                || userSeeking
                || loadingCardShown
                || !isPlaybackArmedForAutoHide()) {
            return;
        }
        a.ui.postDelayed(autoHideChromeTask, INLINE_CHROME_AUTO_HIDE_MS);
    }

    private void onAutoHideInlineChromeFired() {
        if (closed
                || inSystemPip
                || inlineScreenLocked
                || !inlineChromeVisible
                || userSeeking
                || loadingCardShown
                || !isPlaybackArmedForAutoHide()) {
            autoHideSettleRetries = 0;
            return;
        }
        boolean enginePlaying = false;
        try {
            enginePlaying = player != null && player.isPlaying();
        } catch (Throwable ignored) {
        }
        if (shouldAutoHideInlineChrome(
                closed,
                inSystemPip,
                inlineScreenLocked,
                inlineChromeVisible,
                prepared,
                enginePlaying,
                userSeeking,
                loadingCardShown)) {
            autoHideSettleRetries = 0;
            setInlineChromeVisible(false);
        } else if (a != null
                && a.ui != null
                && a.foreground
                && ++autoHideSettleRetries <= MAX_AUTO_HIDE_SETTLE_RETRIES) {
            // Engine start/seek buffer is still settling; re-arm boundedly so HUD hides once
            // frames flow without looping indefinitely on audio-focus loss or permanent stall.
            a.ui.postDelayed(autoHideChromeTask, 800L);
        }
    }

    private void setInlineChromeVisible(boolean show) {
        if (inSystemPip || inlineScreenLocked) return;
        inlineChromeVisible = show;
        int vis = show ? View.VISIBLE : View.INVISIBLE;
        if (inlineTopScrim != null) inlineTopScrim.setVisibility(vis);
        if (inlineBottomScrim != null) inlineBottomScrim.setVisibility(vis);
        if (inlineTopBar != null) inlineTopBar.setVisibility(vis);
        if (inlineBottomBar != null) inlineBottomBar.setVisibility(vis);
        if (inlineLockBtn != null) inlineLockBtn.setVisibility(vis);
        boolean playingNow = false;
        try {
            playingNow =
                    player != null
                            && prepared
                            && (player.isPlaying() || isPlaybackArmedForAutoHide());
        } catch (Throwable ignored) {
        }
        setCenterPlayVisible(prepared && !loadingCardShown && (show || !playingNow));
        if (show) {
            scheduleInlineChromeAutoHide();
        } else {
            cancelInlineChromeAutoHide();
        }
    }

    private void applyConfiguredBaseSpeedIfNeeded(MoviePlayer mp) {
        if (mp == null || a == null || a.prefs == null) return;
        if (site != null && "live".equals(site.key)) return;
        float baseSpeed = a.prefs.getFloat(Prefs.PLAY_SPEED, 1.0f);
        if (baseSpeed > 0f && Math.abs(baseSpeed - 1.0f) > 0.01f) {
            try {
                mp.setSpeed(baseSpeed);
            } catch (Throwable ignored) {
            }
        }
    }

    private void updateInlineTimeLabels(int posMs, int durMs) {
        if (elapsedLabel != null) {
            elapsedLabel.setText(PlaybackController.formatTime(Math.max(0, posMs)));
        }
        if (totalLabel != null) {
            totalLabel.setText(durMs > 0 ? PlaybackController.formatTime(durMs) : "--:--");
        }
    }

    private static void snapInlineVisibility(View view, boolean show) {
        view.animate().withEndAction(null).cancel();
        view.setAlpha(1f);
        view.setTranslationY(0f);
        view.setScaleX(1f);
        view.setScaleY(1f);
        view.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void setCenterPlayVisible(boolean show) {
        if (centerOrbRow == null) return;
        if (inSystemPip) {
            centerPlayShown = show;
            snapInlineVisibility(centerOrbRow, false);
            return;
        }
        if (centerPlayShown == show
                && centerOrbRow.getVisibility() == (show ? View.VISIBLE : View.GONE)) {
            return;
        }
        centerPlayShown = show;
        if (UiCompat.isAttached(centerOrbRow)) {
            MobileMotion.crossfadeVisibility(
                    centerOrbRow, show, 0f, 0.92f, MotionTokens.DURATION_FAST_MS, true);
        } else {
            snapInlineVisibility(centerOrbRow, show);
        }
    }

    private void cancelDelayedInlineLoading() {
        if (delayedInlineLoadingTask != null && a != null && a.ui != null) {
            a.ui.removeCallbacks(delayedInlineLoadingTask);
        }
        delayedInlineLoadingTask = null;
    }

    private void scheduleDelayedInlineSeamlessLoading(final String text) {
        hideInlineStatus();
        Runnable delayed =
                new Runnable() {
                    @Override
                    public void run() {
                        if (delayedInlineLoadingTask != this) return;
                        delayedInlineLoadingTask = null;
                        if (closed || prepared || playbackErrored) return;
                        showInlineLoading(text);
                    }
                };
        delayedInlineLoadingTask = delayed;
        a.ui.postDelayed(delayed, INLINE_SEAMLESS_LOADING_DELAY_MS);
    }

    private void setLoadingCardVisible(boolean show) {
        cancelDelayedInlineLoading();
        if (loadingCard == null) return;
        if (inSystemPip) {
            loadingCardShown = show;
            snapInlineVisibility(loadingCard, false);
            return;
        }
        if (loadingCardShown == show
                && loadingCard.getVisibility() == (show ? View.VISIBLE : View.GONE)) {
            return;
        }
        loadingCardShown = show;
        if (UiCompat.isAttached(loadingCard)) {
            MobileMotion.crossfadeVisibility(
                    loadingCard, show, 0f, 0.96f, MotionTokens.DURATION_FAST_MS, true);
        } else {
            snapInlineVisibility(loadingCard, show);
        }
    }

    private void setNextEpVisible(boolean show) {
        if (nextEpBtn == null) return;
        if (inSystemPip) {
            nextEpShown = show;
            snapInlineVisibility(nextEpBtn, false);
            return;
        }
        if (nextEpShown == show && nextEpBtn.getVisibility() == (show ? View.VISIBLE : View.GONE)) {
            return;
        }
        nextEpShown = show;
        if (UiCompat.isAttached(nextEpBtn)) {
            MobileMotion.crossfadeVisibility(
                    nextEpBtn, show, 0f, 0.92f, MotionTokens.DURATION_FAST_MS, true);
        } else {
            snapInlineVisibility(nextEpBtn, show);
        }
    }

    private void retryInlineLoad() {
        if (closed) return;
        if (resolvedEpisode != null && !streamDrive().isEmpty()) {
            if (site != null && video != null && activeLine != null && rawEpisode != null) {
                startEpisode(site, video, activeLine, rawEpisode, tmdbId, isTv, seasonNum, epNum);
                return;
            }
        }
        if (resolvedEpisode != null) {
            startResolvedStream();
        } else if (site != null && video != null && activeLine != null && rawEpisode != null) {
            a.clearPlaybackLoading();
            showInlineLoading("正在重新解析…");
            a.resolvePlayer(site, video, activeLine, rawEpisode);
        }
    }

    private boolean isBaiduDriveStream(Cms.Episode ep) {
        return ep != null
                && ep.url != null
                && activeLine != null
                && site != null
                && "csp_WoGGGuard".equalsIgnoreCase(site.api)
                && (FtyBaiduStream.matches(activeLine.name, ep.url)
                        || ep.url.startsWith("http://127.0.0.1:")
                                && ep.url.contains("do=" + FtyBaiduStream.ACTION + "&"));
    }

    String activeBlurayLeaseId() {
        return resolvedEpisode != null && resolvedEpisode.media != null
                ? resolvedEpisode.media.optString("_blurayLeaseId", "").trim()
                : "";
    }

    String activeCloudLeaseId() {
        return resolvedEpisode != null && resolvedEpisode.media != null
                ? resolvedEpisode.media.optString("_cloudLeaseId", "").trim()
                : "";
    }

    private String streamDrive() {
        String dk = activeLine == null ? "" : NetdiskStore.detectLineDriveKey(activeLine);
        if (!dk.isEmpty()) return dk;
        String rawUrl =
                resolvedEpisode != null && resolvedEpisode.url != null
                        ? resolvedEpisode.url
                        : (rawEpisode != null && rawEpisode.url != null ? rawEpisode.url : "");
        return NetdiskStore.detectDriveKeyFromLineName(rawUrl);
    }

    boolean isActiveForPip() {
        return !closed
                && !userPaused
                && !pausedForBackground
                && !completed
                && !playbackErrored
                && resolvedEpisode != null
                && PlaybackController.canHandoffLivePlayer(player, prepared);
    }

    android.util.Rational resolvePipAspectRatio() {
        int vw = inlineVideoWidth;
        int vh = inlineVideoHeight;
        if ((vw <= 0 || vh <= 0) && player != null && prepared) {
            try {
                vw = player.getVideoWidth();
                vh = player.getVideoHeight();
            } catch (Throwable ignored) {
            }
        }
        if (vw > 0 && vh > 0) {
            float r = vw / (float) vh;
            if (r >= 0.43f && r <= 2.38f) {
                return new android.util.Rational(vw, vh);
            }
            int clampedW = Math.round(Math.max(0.43f, Math.min(2.38f, r)) * 1000f);
            return new android.util.Rational(clampedW, 1000);
        }
        return new android.util.Rational(16, 9);
    }

    Rect getVideoScreenRect() {
        View target = surfaceView != null ? surfaceView : videoArea;
        if (closed || target == null || target.getWidth() <= 0 || target.getHeight() <= 0) {
            return null;
        }
        int[] loc = new int[2];
        target.getLocationOnScreen(loc);
        return new Rect(loc[0], loc[1], loc[0] + target.getWidth(), loc[1] + target.getHeight());
    }

    void setSystemPipMode(boolean inPip) {
        if (closed || this.inSystemPip == inPip) return;
        if (inPip && inlineGesture != null) {
            inlineGesture.cancel(PlayerGestureStateMachine.InterruptReason.PIP_OR_MINI);
        }
        this.inSystemPip = inPip;
        if (inPip) {
            pipHiddenViews.clear();
            pipHiddenVisibilities.clear();
            container.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
            videoArea.setLayoutParams(new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            if (surfaceView != null) {
                surfaceView.setLayoutParams(new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            }
            if (subtitleView != null
                    && subtitleView.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams sLp =
                        (FrameLayout.LayoutParams) subtitleView.getLayoutParams();
                sLp.bottomMargin = a.dp(6);
                subtitleView.setLayoutParams(sLp);
            }
            for (int i = 0; i < videoArea.getChildCount(); i++) {
                View child = videoArea.getChildAt(i);
                if (child != surfaceView
                        && child != subtitleView
                        && child.getVisibility() != View.GONE) {
                    pipHiddenViews.add(child);
                    pipHiddenVisibilities.add(child.getVisibility());
                    child.setVisibility(View.GONE);
                }
            }
            videoArea.post(this::applyInlineAspect);
        } else {
            container.setLayoutParams(slotLp);
            videoArea.setLayoutParams(vLp);
            if (subtitleView != null
                    && subtitleView.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams sLp =
                        (FrameLayout.LayoutParams) subtitleView.getLayoutParams();
                sLp.bottomMargin = a.dp(44);
                subtitleView.setLayoutParams(sLp);
            }
            for (int i = 0; i < pipHiddenViews.size(); i++) {
                View child = pipHiddenViews.get(i);
                int vis = pipHiddenVisibilities.get(i);
                if (child != null) child.setVisibility(vis);
            }
            pipHiddenViews.clear();
            pipHiddenVisibilities.clear();
            if (loadingCard != null) {
                snapInlineVisibility(loadingCard, loadingCardShown);
            }
            if (nextEpBtn != null) {
                snapInlineVisibility(nextEpBtn, nextEpShown);
            }
            boolean nowPlaying = false;
            try {
                nowPlaying =
                        player != null
                                && prepared
                                && (player.isPlaying()
                                        || (!userPaused
                                                && !pausedForBackground
                                                && !completed
                                                && !playbackErrored));
            } catch (Throwable ignored) {
            }
            syncPlayPauseVisual(nowPlaying);
            videoArea.post(this::applyInlineAspect);
        }
    }

    private void syncPlayPauseVisual(boolean playing) {
        if (a != null && a.inlinePlayer == this) a.syncAutoPip();
        if (playPauseIcon != null) {
            playPauseIcon.setIcon(playing ? MobileIcons.IC_PAUSE : MobileIcons.IC_PLAY);
        }
        if (centerPlayIcon != null) {
            centerPlayIcon.setIcon(playing ? MobileIcons.IC_PAUSE : MobileIcons.IC_PLAY);
        }
        if (specBadgePill != null) {
            String spec = currentSpecText();
            if (!spec.isEmpty()) {
                specBadgePill.setText(spec);
                specBadgePill.setVisibility(View.VISIBLE);
            }
        }
        if (!playing && !inSystemPip && !inlineScreenLocked && !inlineChromeVisible) {
            setInlineChromeVisible(true);
        }
        boolean showCenter = prepared && !loadingCardShown && (inlineChromeVisible || !playing);
        setCenterPlayVisible(showCenter);
        if (playing && inlineChromeVisible) {
            scheduleInlineChromeAutoHide();
        } else if (!playing) {
            cancelInlineChromeAutoHide();
        }
    }

    void showInlineLoading(String message) {
        cancelInlineChromeAutoHide();
        if (statusLabel != null) {
            statusLabel.setText(message == null ? "" : message);
        }
        if (retryBtn != null) {
            retryBtn.setVisibility(View.GONE);
        }
        if (loadingCard != null) {
            loadingCard.setClickable(false);
        }
        setLoadingCardVisible(true);
        setCenterPlayVisible(false);
        if (!inlineChromeVisible && !inSystemPip && !inlineScreenLocked) {
            setInlineChromeVisible(true);
        }
        cancelInlineChromeAutoHide();
    }

    private void showInlineFailure(String message) {
        cancelInlineChromeAutoHide();
        playbackErrored = true;
        pendingExpandFullscreen = false;
        pendingExpandShortDrama = false;
        retryLbl.setText("点击重试");
        if (statusLabel != null) {
            statusLabel.setText(message);
        }
        if (retryBtn != null) {
            retryBtn.setVisibility(View.VISIBLE);
        }
        if (loadingCard != null) {
            loadingCard.setClickable(true);
        }
        setLoadingCardVisible(true);
        setCenterPlayVisible(false);
        if (!inlineChromeVisible && !inSystemPip && !inlineScreenLocked) {
            setInlineChromeVisible(true);
        }
        cancelInlineChromeAutoHide();
    }

    private void hideInlineStatus() {
        if (retryBtn != null) {
            retryBtn.setVisibility(View.GONE);
        }
        if (loadingCard != null) {
            loadingCard.setClickable(false);
        }
        setLoadingCardVisible(false);
    }

    private void toggleInlineMute() {
        try {
            AudioManager am = (AudioManager) a.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0);
                inlineMuted = am.isStreamMute(AudioManager.STREAM_MUSIC);
                if (volumeIcon != null) {
                    volumeIcon.setTint(inlineMuted ? 0x70FFFFFF : Color.WHITE);
                }
                scheduleInlineChromeAutoHide();
                a.toast(inlineMuted ? "已静音" : "已恢复声音");
            }
        } catch (Throwable ignored) {
        }
    }

    /** Pure policy check used across background/lock-screen/surface-destroy transitions. */
    static boolean shouldContinuePlaybackInBackground(
            boolean foreground, boolean inPip, boolean backgroundPlayPref) {
        return foreground || inPip || backgroundPlayPref;
    }

    private boolean allowBackgroundAudio() {
        boolean inPip = android.os.Build.VERSION.SDK_INT >= 24 && a.isInPictureInPictureMode();
        boolean bgPref = a.mobilePrefs().getBoolean(Prefs.BACKGROUND_PLAY, false);
        return shouldContinuePlaybackInBackground(a.foreground, inPip, bgPref);
    }

    static int resolveEpisodeIndex(Cms.Line line, Cms.Episode ep) {
        if (line == null || line.episodes == null || line.episodes.isEmpty() || ep == null) {
            return -1;
        }
        int direct = line.episodes.indexOf(ep);
        if (direct >= 0) return direct;
        String url = ep.url == null ? "" : ep.url.trim();
        if (!url.isEmpty()) {
            for (int i = 0; i < line.episodes.size(); i++) {
                Cms.Episode cand = line.episodes.get(i);
                if (cand != null && cand.url != null && url.equals(cand.url.trim())) {
                    return i;
                }
            }
        }
        String name = ep.name == null ? "" : ep.name.trim();
        if (!name.isEmpty()) {
            int matched = -1;
            for (int i = 0; i < line.episodes.size(); i++) {
                Cms.Episode cand = line.episodes.get(i);
                if (cand != null && cand.name != null && name.equals(cand.name.trim())) {
                    if (matched >= 0) return -1;
                    matched = i;
                }
            }
            if (matched >= 0) return matched;
        }
        return -1;
    }

    static int resolveNextEpisodeIndex(
            int currentIdx, int episodeCount, boolean autoNext, int repeatMode) {
        if (currentIdx < 0 || episodeCount <= 0 || repeatMode == 1) return -1;
        if (!autoNext && repeatMode != 2) return -1;
        int next = currentIdx + 1;
        if (repeatMode == 2) {
            next = next % episodeCount;
        }
        return (next >= 0 && next < episodeCount) ? next : -1;
    }

    private boolean shouldEnableInlineRepeatOne() {
        return a != null
                && a.prefs != null
                && a.prefs.getInt(Prefs.REPEAT_MODE, 0) == 1
                && PlaybackControls.getVideoOutro(a, site, video) == 0;
    }

    private boolean hasNextEpisode() {
        if (activeLine == null || rawEpisode == null || activeLine.episodes == null) return false;
        int idx = resolveEpisodeIndex(activeLine, rawEpisode);
        int repeatMode = a != null && a.prefs != null ? a.prefs.getInt(Prefs.REPEAT_MODE, 0) : 0;
        if (repeatMode == 2 && idx >= 0 && activeLine.episodes.size() > 1) return true;
        return idx >= 0 && idx + 1 < activeLine.episodes.size();
    }

    void onActivityStop(boolean keepBgPlay) {
        cancelInlineChromeAutoHide();
        if (inlineGesture != null) {
            inlineGesture.cancel(PlayerGestureStateMachine.InterruptReason.BACKGROUND);
        }
        flushHistoryProgress();
        if (!keepBgPlay) {
            pausedForBackground = true;
            userPaused = true;
            if (player != null) {
                // Always revoke playback intent even while buffering (when isPlaying() is false)
                // so completing the buffer in the background can never start audio output.
                try {
                    player.pause();
                } catch (Exception ignored) {
                }
                syncPlayPauseVisual(false);
            }
            if (a != null && a.ui != null) {
                a.ui.removeCallbacks(ticker);
            }
        } else if (player != null) {
            player.onSurfaceVisibilityChanged(false);
        }
    }

    void onActivityStart() {
        pausedForBackground = false;
        if (!closed && player != null) {
            player.onSurfaceVisibilityChanged(true);
        }
        if (!closed && player != null && prepared && player.isPlaying()) {
            syncPlayPauseVisual(true);
            a.ui.removeCallbacks(ticker);
            a.ui.post(ticker);
        }
    }

    boolean isClosed() {
        return closed;
    }

    String activeSiteKey() {
        return site != null && site.key != null ? site.key : "";
    }

    /**
     * Reparents and resizes this live inline player container into a posture-updated host slot
     * without destroying the active {@link MoviePlayer} engine or incrementing creation counters.
     */
    void rebindHostSlot(FrameLayout newSlot, int targetWidthPx, int targetHeightPx) {
        rebindHostSlot(newSlot, targetWidthPx, targetHeightPx, 0);
    }

    void rebindHostSlot(
            FrameLayout newSlot, int targetWidthPx, int targetHeightPx, int topInsetPx) {
        if (closed || newSlot == null) return;
        FrameLayout prevSlot = this.hostSlot;
        if (prevSlot != null && prevSlot != newSlot) {
            prevSlot.setVisibility(View.GONE);
        }
        if (container.getParent() != newSlot) {
            if (container.getParent() instanceof ViewGroup) {
                ((ViewGroup) container.getParent()).removeView(container);
            }
            newSlot.removeAllViews();
            newSlot.addView(container, slotLp);
        }
        this.hostSlot = newSlot;
        newSlot.setVisibility(View.VISIBLE);
        if (targetHeightPx > 0) {
            hasExplicitPostureBounds = true;
            int safeTop = Math.max(0, Math.min(topInsetPx, targetHeightPx / 3));
            slotLp.width = targetWidthPx > 0 ? targetWidthPx : -1;
            slotLp.height = targetHeightPx;
            vLp.width = -1;
            vLp.height = Math.max(1, targetHeightPx - safeTop);
        } else {
            hasExplicitPostureBounds = false;
            int inset = Math.max(0, topInsetPx > 0 ? topInsetPx : a.statusBarHeight());
            int w = targetWidthPx > 0 ? targetWidthPx : a.windowWidth();
            int h = videoHeight(w, a.windowHeight(), inset);
            slotLp.width = -1;
            slotLp.height = h + inset;
            vLp.width = -1;
            vLp.height = h;
        }
        container.setLayoutParams(slotLp);
        videoArea.setLayoutParams(vLp);
        videoArea.post(this::applyInlineAspect);
    }

    void castActiveEpisode() {
        if (closed) return;
        if (a.privateMode) {
            a.toast("隐私空间已隔离局域网投屏");
            return;
        }
        String mountedBlurayUrl = BlurayIsoProxy.activeLeaseUrlById(activeBlurayLeaseId());
        String resUrl =
                !mountedBlurayUrl.isEmpty()
                        ? mountedBlurayUrl
                        : (resolvedEpisode != null && resolvedEpisode.url != null
                                ? resolvedEpisode.url.trim()
                                : "");
        String rawUrl = rawEpisode != null && rawEpisode.url != null ? rawEpisode.url.trim() : "";
        if (mountedBlurayUrl.isEmpty()
                && BlurayIsoProxy.isIsoTarget(
                        resUrl.isEmpty() ? rawUrl : resUrl,
                        resolvedEpisode != null ? resolvedEpisode : rawEpisode)) {
            a.toast("正在挂载蓝光原盘，请稍候再投屏");
            return;
        }
        if (resUrl.isEmpty()
                && (resolvedEpisode == null || !Cms.isHttp(rawUrl))
                && !Cms.isMedia(rawUrl)
                && !LanCastMediaRelay.isLocalFileUrl(rawUrl)) {
            a.toast("正在解析播放地址，请稍候再投屏");
            return;
        }
        Map<String, String> mediaHeaders;
        String declaredMime;
        if (!mountedBlurayUrl.isEmpty()) {
            mediaHeaders = Collections.emptyMap();
            declaredMime = "";
        } else {
            mediaHeaders =
                    Cms.inheritedHeaders(
                            site != null ? site.api : "",
                            resUrl.isEmpty() ? rawUrl : resUrl,
                            site != null && site.headers != null
                                    ? site.headers
                                    : Collections.emptyMap());
            if (resolvedEpisode != null && resolvedEpisode.headers != null) {
                Cms.mergeHeaders(mediaHeaders, resolvedEpisode.headers);
            }
            declaredMime =
                    resolvedEpisode != null && resolvedEpisode.media != null
                            ? MediaOptions.mime(resolvedEpisode.media)
                            : "";
        }
        String displayTitle =
                video != null && video.title != null && !video.title.trim().isEmpty()
                        ? video.title.trim()
                        : "Marco Movie";
        if (rawEpisode != null && rawEpisode.name != null && !rawEpisode.name.trim().isEmpty()) {
            EpisodeNameCleaner.CleanedEpisode cleaned =
                    EpisodeNameCleaner.clean(rawEpisode.name, displayTitle, epNum);
            if (!displayTitle.contains(cleaned.shortLabel)) {
                displayTitle = displayTitle + " · " + cleaned.shortLabel;
            }
        }
        DlnaCastClient.CastSourceSpec spec =
                new DlnaCastClient.CastSourceSpec(
                        resUrl, rawUrl, mediaHeaders, declaredMime, displayTitle);
        DlnaCastClient.showCastDevicePicker(a, spec, this::pause);
    }

    void startEpisode(
            Cms.Site s,
            Cms.Video v,
            Cms.Line line,
            Cms.Episode ep,
            int tmdbId,
            boolean isTv,
            int seasonNum,
            int epNum) {
        startEpisode(s, v, line, ep, tmdbId, isTv, seasonNum, epNum, null, false);
    }

    void startEpisode(
            Cms.Site s,
            Cms.Video v,
            Cms.Line line,
            Cms.Episode ep,
            int tmdbId,
            boolean isTv,
            int seasonNum,
            int epNum,
            Cms.Episode resolved,
            boolean paused) {
        if (inlineGesture != null) {
            inlineGesture.cancel(PlayerGestureStateMachine.InterruptReason.EPISODE_SWITCH);
        }
        // Persist the outgoing episode's latest position before tearing down its player.
        flushHistoryProgress();
        // Cancel any in-flight parse from a previously tapped episode so switches feel instant.
        a.clearPlaybackLoading();
        a.stopWeb();
        // Ensure strict single active playback session before mounting inline player.
        MobileFloatingMiniPlayer.closeIfActive(a, true);
        if (a.player != null) {
            a.inlinePlayer = null;
            a.releasePlayer();
        }
        releaseInternalPlayer();
        this.lastKnownPosMs = 0;
        this.lastKnownDurMs = 0;
        this.site = s;
        this.video = v;
        this.activeLine = line;
        this.rawEpisode = ep;
        this.resolvedEpisode = null;
        renewedDriveStream = false;
        lastDriveRenewAtMs = 0L;
        driveRenewCount = 0;
        startPaused = paused;
        userPaused = paused;
        completed = false;
        playbackErrored = false;
        isoProbeInFlight = false;
        pendingExpandFullscreen = false;
        pendingExpandShortDrama = false;
        this.tmdbId = tmdbId;
        this.isTv = isTv;
        this.seasonNum = Math.max(1, seasonNum);
        this.epNum = Math.max(1, epNum);
        this.pausedForBackground = false;
        final long epTok = ++episodeToken;
        int manualIntro = PlaybackControls.getVideoIntro(a, s, v);
        int manualOutro = PlaybackControls.getVideoOutro(a, s, v);
        boolean blockCommIntro = PlaybackControls.isCommunityIntroBlocked(a, s, v);
        boolean blockCommOutro = PlaybackControls.isCommunityOutroBlocked(a, s, v);
        skipEvaluator.resetForEpisode(epTok, manualIntro, manualOutro);
        skipEvaluator.setCommunityBlocks(blockCommIntro, blockCommOutro);
        setInlineChromeVisible(true);

        a.activeLine = line;
        a.activeEpisode = ep;
        MobileDetailScreen.syncActiveEpisodeHighlight(a, line, ep);
        CrossSourceHistoryMerger.EpisodeResumeMatch savedMatch =
                PlaybackController.lookupSavedBookmarkResult(a, s, v, line, ep);
        WatchHistory.Entry saved = savedMatch != null ? savedMatch.bookmark : null;
        this.matchedSavedBookmark = saved != null ? WatchHistory.cloneEntry(saved) : null;
        this.activeTmdbKey = CrossSourceHistoryMerger.resolveTmdbKey(a, s, v, tmdbId, isTv);
        if (this.activeTmdbKey.isEmpty()) {
            this.activeTmdbKey = MobileDetailScreen.activeTmdbKeyForVideo(s, v);
        }
        this.activeDoubanId =
                CrossSourceHistoryMerger.resolveDoubanId(
                        a, s, v, MobileDetailScreen.activeDoubanIdForVideo(s, v));
        this.activeMediaYear = MobileDetailScreen.activeMediaYearForVideo(s, v);
        if (this.activeMediaYear.isEmpty() && v != null) {
            this.activeMediaYear = WatchHistory.sanitizeMediaYear(v.year);
        }
        if (a.resumeAt == 0 && savedMatch != null && savedMatch.resumePositionMs > 0) {
            a.resumeAt = savedMatch.resumePositionMs;
            if (savedMatch.fromCrossSource && savedMatch.resumePositionMs >= 5000) {
                a.toast(
                        "已同步跨源进度 · 从 "
                                + PlaybackController.formatTime(savedMatch.resumePositionMs)
                                + " 继续");
            }
        }
        a.inlinePlayer = this;
        a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        int inlineEngPref = a.prefs.getInt(Prefs.PLAYER_ENGINE, 0);
        boolean preferMpvTexture =
                (inlineEngPref == PlaybackController.ENGINE_MPV
                                && !PlaybackController.requiresMedia3ForMpvIncompatibleDash(
                                        ep != null ? ep.url : "", ep != null ? ep.media : null))
                        || (inlineEngPref == PlaybackController.ENGINE_MEDIA3
                                && (BlurayIsoProxy.isIsoTarget(ep != null ? ep.url : "", ep)
                                        || (!PlaybackController.deviceSupportsNativeDolbyVision(a)
                                                && PlaybackController.isLikelyDolbyVisionMedia(
                                                        ep != null ? ep.url : "",
                                                        ep != null ? ep.name : "",
                                                        line != null ? line.name : "",
                                                        v != null ? v.title : "",
                                                        v != null ? v.remarks : ""))));
        if (surfaceView != null
                && surfaceView.usesSurfaceView()
                && MpvPlayer.isAvailable()
                && preferMpvTexture) {
            replaceSurfaceOutput(new VideoOutput(a, true), false);
        }

        EpisodeNameCleaner.CleanedEpisode cleaned =
                EpisodeNameCleaner.clean(ep.name, v.title, this.epNum);
        titleLabel.setText(v.title + " · " + cleaned.shortLabel);
        setNextEpVisible(hasNextEpisode());
        updateInlineTimeLabels(0, 0);
        if (resolved == null) {
            showInlineLoading("正在解析播放地址…");
        } else {
            hideInlineStatus();
        }

        boolean offlineOrLive = s == null || "live".equals(s.key) || "download".equals(s.key);
        if (!offlineOrLive
                && tmdbId > 0
                && (!blockCommIntro || !blockCommOutro)
                && a.mobilePrefs().getBoolean(Prefs.THEINTRODB_AUTO_SKIP, true)) {
            TmdbService.lookupIntroDbAsync(
                    a,
                    tmdbId,
                    isTv,
                    this.seasonNum,
                    this.epNum,
                    ts -> {
                        if (!closed && ts != null) {
                            skipEvaluator.applyCommunityTimestamps(epTok, ts);
                        }
                    });
        }

        if (resolved == null) a.resolvePlayer(s, v, line, ep);
        else playResolved(s, v, resolved);
    }

    /**
     * Adopts an already-prepared live {@link MoviePlayer} handed off from landscape fullscreen so
     * returning to the portrait inline mini-player never releases the engine, re-buffers, or stalls
     * audio/video playback.
     */
    void adoptLivePlayer(
            MoviePlayer livePlayer,
            Cms.Site s,
            Cms.Video v,
            Cms.Line line,
            Cms.Episode ep,
            Cms.Episode resolved,
            int tmdbId,
            boolean isTv,
            int seasonNum,
            int epNum,
            boolean paused,
            PlaybackController.EnginePlan plan) {
        adoptLivePlayer(
                livePlayer,
                s,
                v,
                line,
                ep,
                resolved,
                tmdbId,
                isTv,
                seasonNum,
                epNum,
                paused,
                plan,
                null);
    }

    void adoptLivePlayer(
            MoviePlayer livePlayer,
            Cms.Site s,
            Cms.Video v,
            Cms.Line line,
            Cms.Episode ep,
            Cms.Episode resolved,
            int tmdbId,
            boolean isTv,
            int seasonNum,
            int epNum,
            boolean paused,
            PlaybackController.EnginePlan plan,
            VideoOutput.RetainedSurface retainedSurface) {
        if (livePlayer == null) {
            if (retainedSurface != null) retainedSurface.releaseIfUnconsumed();
            startEpisode(s, v, line, ep, tmdbId, isTv, seasonNum, epNum, resolved, paused);
            return;
        }
        flushHistoryProgress();
        a.clearPlaybackLoading();
        a.stopWeb();
        releaseInternalPlayer(true);

        this.site = s;
        this.video = v;
        this.activeLine = line;
        this.rawEpisode = ep;
        this.resolvedEpisode = resolved;
        this.playbackErrored = false;
        this.completed = false;
        this.renewedDriveStream = false;
        this.lastDriveRenewAtMs = 0L;
        this.driveRenewCount = 0;
        this.startPaused = false;
        this.userPaused = paused;
        this.completed = false;
        this.playbackErrored = false;
        this.isoProbeInFlight = false;
        this.pendingExpandFullscreen = false;
        this.pendingExpandShortDrama = false;
        this.tmdbId = tmdbId;
        this.isTv = isTv;
        this.seasonNum = Math.max(1, seasonNum);
        this.epNum = Math.max(1, epNum);
        this.pausedForBackground = false;
        final long epTok = ++episodeToken;
        int manualIntro = PlaybackControls.getVideoIntro(a, s, v);
        int manualOutro = PlaybackControls.getVideoOutro(a, s, v);
        boolean blockCommIntro = PlaybackControls.isCommunityIntroBlocked(a, s, v);
        boolean blockCommOutro = PlaybackControls.isCommunityOutroBlocked(a, s, v);
        skipEvaluator.resetForEpisode(epTok, manualIntro, manualOutro);
        skipEvaluator.setCommunityBlocks(blockCommIntro, blockCommOutro);
        skipEvaluator.suppressManualIntro();

        a.activeLine = line;
        a.activeEpisode = ep;
        MobileDetailScreen.syncActiveEpisodeHighlight(a, line, ep);
        WatchHistory.Entry saved = PlaybackController.lookupSavedBookmark(a, s, v, line, ep);
        this.matchedSavedBookmark = saved != null ? WatchHistory.cloneEntry(saved) : null;
        this.activeTmdbKey = CrossSourceHistoryMerger.resolveTmdbKey(a, s, v, tmdbId, isTv);
        if (this.activeTmdbKey.isEmpty()) {
            this.activeTmdbKey = MobileDetailScreen.activeTmdbKeyForVideo(s, v);
        }
        this.activeDoubanId =
                CrossSourceHistoryMerger.resolveDoubanId(
                        a, s, v, MobileDetailScreen.activeDoubanIdForVideo(s, v));
        this.activeMediaYear = MobileDetailScreen.activeMediaYearForVideo(s, v);
        if (this.activeMediaYear.isEmpty() && v != null) {
            this.activeMediaYear = WatchHistory.sanitizeMediaYear(v.year);
        }
        a.resumeAt = 0;
        a.inlinePlayer = this;
        a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        EpisodeNameCleaner.CleanedEpisode cleaned =
                EpisodeNameCleaner.clean(
                        ep != null ? ep.name : "", v != null ? v.title : "", this.epNum);
        titleLabel.setText((v != null ? v.title : "") + " · " + cleaned.shortLabel);
        setNextEpVisible(hasNextEpisode());
        hideInlineStatus();

        final int serial = ++loadSerial;
        this.player = livePlayer;
        this.prepared = true;
        this.activeEnginePlan =
                plan != null
                        ? plan
                        : new PlaybackController.EnginePlan(
                                livePlayer instanceof MpvPlayer
                                        ? PlaybackController.ENGINE_MPV
                                        : (livePlayer instanceof SystemPlayer
                                                ? PlaybackController.ENGINE_SYSTEM
                                                : PlaybackController.ENGINE_MEDIA3),
                                false,
                                0,
                                false,
                                livePlayer.activeEngineShortLabel(),
                                "");
        String effUrl = resolved != null && resolved.url != null ? resolved.url : "";
        inlineVideoWidth = livePlayer.getVideoWidth();
        inlineVideoHeight = livePlayer.getVideoHeight();
        bindInlineRuntimeListeners(
                livePlayer, resolved, this.activeEnginePlan, effUrl, serial, true);

        int pos = Math.max(0, livePlayer.getCurrentPosition());
        int dur = Math.max(0, livePlayer.getDuration());
        this.lastKnownPosMs = pos;
        this.lastKnownDurMs = dur;
        if (dur > 0) {
            seekBar.setMax(dur);
            seekBar.setProgress(Math.min(pos, dur));
        }
        updateInlineTimeLabels(pos, dur);

        if (livePlayer instanceof MpvPlayer) {
            ((MpvPlayer) livePlayer).armSurfaceReattachOnResize();
        }
        if (retainedSurface != null && retainedSurface.isReadyForAdoption()) {
            VideoOutput adopted = new VideoOutput(a, true, retainedSurface);
            if (retainedSurface.isConsumed()) {
                replaceSurfaceOutput(adopted, true);
            } else {
                try {
                    livePlayer.setSurface(null);
                } catch (Throwable ignored) {
                }
                retainedSurface.releaseIfUnconsumed();
                replaceSurfaceOutput(adopted, false);
            }
        } else {
            if (retainedSurface != null) {
                try {
                    livePlayer.setSurface(null);
                } catch (Throwable ignored) {
                }
                retainedSurface.releaseIfUnconsumed();
            }
            if (livePlayer instanceof MpvPlayer
                    && surfaceView != null
                    && surfaceView.usesSurfaceView()) {
                replaceSurfaceOutput(new VideoOutput(a, true), false);
            } else if (surfaceView != null
                    && shouldSwitchInlineToSurfaceView(
                            android.os.Build.VERSION.SDK_INT,
                            livePlayer instanceof MpvPlayer,
                            livePlayer instanceof SystemPlayer,
                            a.miniMode,
                            inSystemPip,
                            surfaceView.usesSurfaceView(),
                            a.prefs.getInt(Prefs.VIDEO_OUTPUT, 0),
                            this.activeEnginePlan.softwareFallback
                                    || a.prefs.getInt(Prefs.DECODER_MODE, 0) == 2)) {
                replaceSurfaceOutput(new VideoOutput(a, false), false);
            }
            if (renderSurface != null && renderSurface.isValid()) {
                int liveW =
                        surfaceView != null && surfaceView.getWidth() > 0
                                ? surfaceView.getWidth()
                                : surfaceWidth;
                int liveH =
                        surfaceView != null && surfaceView.getHeight() > 0
                                ? surfaceView.getHeight()
                                : surfaceHeight;
                if (liveW > 0 && liveH > 0) {
                    surfaceWidth = liveW;
                    surfaceHeight = liveH;
                    livePlayer.setSurfaceSize(liveW, liveH);
                }
                livePlayer.setSurface(renderSurface);
            }
        }
        applyInlineAspect();

        updateInlineHdr(livePlayer, livePlayer.isHdrVideo());
        applyConfiguredBaseSpeedIfNeeded(livePlayer);
        try {
            livePlayer.setRepeatOne(shouldEnableInlineRepeatOne());
        } catch (Throwable ignored) {
        }
        try {
            int liveDur = Math.max(0, livePlayer.getDuration());
            int livePos = Math.max(0, livePlayer.getCurrentPosition());
            if (liveDur > 0) {
                lastKnownDurMs = liveDur;
                lastKnownPosMs = livePos;
                seekBar.setMax(liveDur);
                seekBar.setProgress(Math.min(liveDur, livePos));
                updateInlineTimeLabels(livePos, liveDur);
            }
        } catch (Throwable ignored) {
        }
        boolean shouldPlay = !paused && allowBackgroundAudio();
        if (shouldPlay) {
            if (!livePlayer.isPlaying()) {
                try {
                    livePlayer.start();
                } catch (Exception ignored) {
                }
            }
            syncPlayPauseVisual(true);
            a.ui.removeCallbacks(ticker);
            a.ui.post(ticker);
        } else {
            try {
                livePlayer.pause();
            } catch (Exception ignored) {
            }
            syncPlayPauseVisual(false);
        }

        boolean offlineOrLive = s == null || "live".equals(s.key) || "download".equals(s.key);
        if (!offlineOrLive
                && tmdbId > 0
                && (!blockCommIntro || !blockCommOutro)
                && a.mobilePrefs().getBoolean(Prefs.THEINTRODB_AUTO_SKIP, true)) {
            TmdbService.lookupIntroDbAsync(
                    a,
                    tmdbId,
                    isTv,
                    this.seasonNum,
                    this.epNum,
                    ts -> {
                        if (!closed && ts != null) {
                            skipEvaluator.applyCommunityTimestamps(epTok, ts);
                        }
                    });
        }
    }

    boolean acceptsResolved(Cms.Site s, Cms.Video v) {
        return !closed
                && hostSlot != null
                && (hostSlot.isAttachedToWindow() || container.getParent() == hostSlot)
                && site != null
                && video != null
                && Objects.equals(site.key, s.key)
                && Objects.equals(video.id, v.id);
    }

    void playResolved(Cms.Site s, Cms.Video v, Cms.Episode resolved) {
        if (a != null && a.activeLine != null) {
            this.activeLine = a.activeLine;
        }
        if (a != null && a.activeEpisode != null) {
            this.rawEpisode = a.activeEpisode;
        }
        this.resolvedEpisode = resolved;
        this.playbackErrored = false;
        this.completed = false;
        if (this.resolvedEpisode != null) {
            if (this.resolvedEpisode.media == null) {
                this.resolvedEpisode.media = new JSONObject();
            }
            if (this.resolvedEpisode.media.optString("danmaku", "").trim().isEmpty()) {
                String pushed = CspEngine.consumeRecentPluginDanmaku(30000L);
                if (!pushed.isEmpty()) {
                    attachPluginDanmaku(pushed);
                }
            }
        }
        if (pendingExpandFullscreen) {
            boolean sd = pendingExpandShortDrama;
            pendingExpandFullscreen = false;
            pendingExpandShortDrama = false;
            expandToFullscreenInternal(sd);
            return;
        }
        showInlineLoading("正在加载视频…");
        if (renderSurface != null && renderSurface.isValid()) {
            startResolvedStream();
        }
    }

    void attachPluginDanmaku(String rawUrl) {
        if (closed || rawUrl == null || rawUrl.trim().isEmpty()) return;
        Cms.Episode target = resolvedEpisode;
        if (target == null) return;
        if (target.media == null) target.media = new JSONObject();
        try {
            String rewritten = LocalProxy.rewrite(rawUrl.trim());
            if (rewritten == null || rewritten.isEmpty()) return;
            target.media.put("danmaku", rewritten);
            JSONArray list = target.media.optJSONArray("danmakuList");
            if (list == null) list = new JSONArray();
            boolean exists = false;
            for (int i = 0; i < list.length(); i++) {
                if (rewritten.equals(list.optString(i, ""))) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                JSONArray next = new JSONArray();
                next.put(rewritten);
                for (int i = 0; i < list.length(); i++) next.put(list.opt(i));
                target.media.put("danmakuList", next);
            }
        } catch (Exception ignored) {
        }
    }

    void showAccountWaiting() {
        if (!closed) showInlineFailure("等待哔哩哔哩账号授权，可点击重试");
    }

    void showResolveFailure(String message) {
        if (closed || statusLabel == null) return;
        pendingExpandFullscreen = false;
        pendingExpandShortDrama = false;
        String text = message == null || message.trim().isEmpty() ? "解析失败，请切换线路或片源" : message;
        if (!text.startsWith("解析失败")) text = "解析失败：" + text;
        showInlineFailure(text);
    }

    private void startResolvedStream() {
        releaseInternalPlayer();
        inlineVideoWidth = 0;
        inlineVideoHeight = 0;
        final Cms.Episode ep = resolvedEpisode;
        if (ep == null || closed) return;
        this.completed = false;
        this.playbackErrored = false;
        this.isoProbeInFlight = false;
        if (ep.media == null) {
            ep.media = new JSONObject();
        }
        final int serial = ++loadSerial;
        final int ticket = a.generation;
        final int engPref = a.prefs.getInt(Prefs.PLAYER_ENGINE, 0);
        final Cms.Site siteSnap = this.site;
        final Cms.Video videoSnap = this.video;
        final Cms.Line lineSnap = this.activeLine;
        final String lineNameSnap = lineSnap != null && lineSnap.name != null ? lineSnap.name : "";
        final String lineRawNameSnap = lineSnap != null ? lineSnap.rawName() : "";
        showInlineLoading("正在加载视频…");

        PlaybackController.PLAYER_INIT.execute(
                () -> {
                    try {
                        final Map<String, String> headers =
                                Cms.inheritedHeaders(
                                        siteSnap != null ? siteSnap.api : "",
                                        ep.url,
                                        siteSnap != null && siteSnap.headers != null
                                                ? siteSnap.headers
                                                : java.util.Collections.<String, String>emptyMap());
                        Cms.mergeHeaders(headers, ep.headers);
                        final int motionInterpMode =
                                Prefs.clampMotionInterpolationMode(
                                        a.mobilePrefs().getInt(Prefs.MOTION_INTERPOLATION_MODE, 0));
                        boolean wantMpvForDash =
                                MpvPlayer.isAvailable()
                                        && (engPref == PlaybackController.ENGINE_MPV
                                                || motionInterpMode > 0
                                                || ep.media.optBoolean(
                                                        PlaybackController
                                                                .MEDIA_KEY_TRY_MPV_FALLBACK));
                        if (BiliPlayback.maybeResolveEpisodeDashForMpv(
                                ep, headers, wantMpvForDash)) {
                            Cms.mergeHeaders(headers, ep.headers);
                        }
                        final String effective =
                                PlaybackController.preparePlayUrl(a, siteSnap, ep, headers);
                        PlaybackController.annotateLocalHlsMpvCompatibility(effective, ep.media);
                        PlaybackController.annotateDashMpvCompatibility(
                                ep.url, effective, ep.media);
                        boolean nativeDovi =
                                PlaybackController.deviceSupportsNativeDolbyVision(a)
                                        && a.prefs.getInt(Prefs.DECODER_MODE, 0) != 2;
                        PlaybackController.annotateBlurayIsoPreflight(
                                ep.url, effective, ep, nativeDovi);
                        PlaybackController.annotateDolbyVisionPreflight(
                                effective,
                                ep.name,
                                lineNameSnap,
                                videoSnap != null ? videoSnap.title : "",
                                videoSnap != null ? videoSnap.remarks : "",
                                ep.media,
                                nativeDovi);
                        final PlaybackController.EnginePlan effectivePlan =
                                PlaybackController.planEngine(
                                        engPref,
                                        ep.media,
                                        MpvPlayer.isAvailable(),
                                        motionInterpMode);
                        PlaybackController.commitPreparedLaunchOnMain(
                                a.ui::post,
                                () ->
                                        !closed
                                                && !a.isFinishing()
                                                && !a.isDestroyed()
                                                && a.inlinePlayer == MobileInlinePlayer.this
                                                && a.player == null
                                                && ticket == a.generation
                                                && serial == loadSerial,
                                () -> {
                                    if (renderSurface == null || !renderSurface.isValid()) {
                                        return null;
                                    }
                                    try {
                                        if (ep.name != null && !ep.name.isEmpty()) {
                                            ep.media.put("_episodeName", ep.name);
                                        }
                                        if (!lineNameSnap.isEmpty()) {
                                            ep.media.put("_lineName", lineNameSnap);
                                        }
                                        if (!lineRawNameSnap.isEmpty()) {
                                            ep.media.put("_lineRawName", lineRawNameSnap);
                                        }
                                        if (siteSnap != null) {
                                            if (siteSnap.key != null && !siteSnap.key.isEmpty()) {
                                                ep.media.put("_siteKey", siteSnap.key);
                                            }
                                            if (siteSnap.name != null && !siteSnap.name.isEmpty()) {
                                                ep.media.put("_siteName", siteSnap.name);
                                            }
                                            if (siteSnap.api != null
                                                    && siteSnap.api.startsWith("csp_")) {
                                                ep.media.put("_siteApi", siteSnap.api);
                                            }
                                        }
                                        if (videoSnap != null
                                                && videoSnap.title != null
                                                && !videoSnap.title.isEmpty()) {
                                            ep.media.put("_videoTitle", videoSnap.title);
                                        }
                                        if (videoSnap != null
                                                && videoSnap.remarks != null
                                                && !videoSnap.remarks.isEmpty()) {
                                            ep.media.put("_videoRemarks", videoSnap.remarks);
                                        }
                                        String vKey =
                                                VideoSkipStore.videoKeyFrom(videoSnap, rawEpisode);
                                        if (!vKey.isEmpty()) {
                                            ep.media.put("_videoKey", vKey);
                                        }
                                    } catch (Exception ignored) {
                                    }
                                    MoviePlayer[] out = new MoviePlayer[1];
                                    final PlaybackController.EnginePlan actualPlan =
                                            PlaybackController.createPlayerWithPlan(
                                                    a, ep, effectivePlan, out);
                                    ENGINE_CREATION_COUNT.incrementAndGet();
                                    final MoviePlayer mp = out[0];
                                    try {
                                        if (engPref == PlaybackController.ENGINE_MPV
                                                && actualPlan.engine
                                                        == PlaybackController.ENGINE_MEDIA3) {
                                            ep.media.put(
                                                    PlaybackController
                                                            .MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV,
                                                    true);
                                        } else {
                                            ep.media.remove(
                                                    PlaybackController
                                                            .MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV);
                                        }
                                    } catch (Exception ignored) {
                                    }
                                    try {
                                        mp.configureDefaultAudio();
                                        mp.setDataSource(a, Uri.parse(effective), headers);
                                        mp.setOptions(ep.media);
                                    } catch (Throwable setupErr) {
                                        try {
                                            mp.release();
                                        } catch (Exception ignored) {
                                        }
                                        throw setupErr;
                                    }
                                    try {
                                        player = mp;
                                        activeEnginePlan = actualPlan;
                                        if (!actualPlan.fallbackReason.isEmpty()) {
                                            AppLog.i(
                                                    "MobileInlinePlayer",
                                                    "Engine fallback ("
                                                            + actualPlan.engineLabel
                                                            + "): "
                                                            + actualPlan.fallbackReason);
                                        }
                                        if (mp instanceof MpvPlayer
                                                && surfaceView != null
                                                && surfaceView.usesSurfaceView()) {
                                            replaceSurfaceOutput(new VideoOutput(a, true), false);
                                        } else if (surfaceView != null
                                                && shouldSwitchInlineToSurfaceView(
                                                        android.os.Build.VERSION.SDK_INT,
                                                        mp instanceof MpvPlayer,
                                                        mp instanceof SystemPlayer,
                                                        a.miniMode,
                                                        inSystemPip,
                                                        surfaceView.usesSurfaceView(),
                                                        a.prefs.getInt(Prefs.VIDEO_OUTPUT, 0),
                                                        actualPlan.softwareFallback
                                                                || a.prefs.getInt(
                                                                                Prefs.DECODER_MODE,
                                                                                0)
                                                                        == 2)) {
                                            replaceSurfaceOutput(new VideoOutput(a, false), false);
                                        }
                                        if (renderSurface != null && renderSurface.isValid()) {
                                            int liveW =
                                                    surfaceView != null
                                                                    && surfaceView.getWidth() > 0
                                                            ? surfaceView.getWidth()
                                                            : surfaceWidth;
                                            int liveH =
                                                    surfaceView != null
                                                                    && surfaceView.getHeight() > 0
                                                            ? surfaceView.getHeight()
                                                            : surfaceHeight;
                                            if (liveW > 0 && liveH > 0) {
                                                surfaceWidth = liveW;
                                                surfaceHeight = liveH;
                                                mp.setSurfaceSize(liveW, liveH);
                                            }
                                            mp.setSurface(renderSurface);
                                        }
                                        applyInlineAspect();
                                        mp.setOnPreparedListener(
                                                p -> {
                                                    if (closed
                                                            || a.isFinishing()
                                                            || serial != loadSerial
                                                            || player != mp) {
                                                        return;
                                                    }
                                                    prepared = true;
                                                    applyConfiguredBaseSpeedIfNeeded(p);
                                                    int initDur = 0;
                                                    try {
                                                        initDur = Math.max(0, p.getDuration());
                                                        if (initDur > 0) {
                                                            lastKnownDurMs = initDur;
                                                            seekBar.setMax(initDur);
                                                        }
                                                    } catch (Throwable ignored) {
                                                    }
                                                    updateInlineHdr(p, p.isHdrVideo());
                                                    hideInlineStatus();
                                                    applyInlineAspect();
                                                    applyInlineSubtitleStyle();
                                                    applyInlineRememberedSubtitleIfNeeded(mp, ep);
                                                    try {
                                                        String adNotice =
                                                                HlsStreamProxy
                                                                        .consumeAdStripNoticeForLocalUrl(
                                                                                effective);
                                                        if (!adNotice.isEmpty()) {
                                                            a.toast(adNotice);
                                                        }
                                                    } catch (Throwable ignored) {
                                                    }
                                                    float spd =
                                                            a.prefs.getFloat(Prefs.PLAY_SPEED, 1f);
                                                    if (Math.abs(spd - 1f) > 0.02f) p.setSpeed(spd);
                                                    try {
                                                        p.setRepeatOne(
                                                                shouldEnableInlineRepeatOne());
                                                    } catch (Throwable ignored) {
                                                    }
                                                    long prePositionedMs =
                                                            p.getAppliedInitialStartPositionMs();
                                                    if (prePositionedMs > 0L) {
                                                        skipEvaluator.markLeadingIntroPreSkipped(
                                                                prePositionedMs);
                                                        a.resumeAt = 0;
                                                    } else if (a.resumeAt > 0) {
                                                        skipEvaluator.suppressManualIntro();
                                                        if (initDur <= 0
                                                                || a.resumeAt < initDur - 1000) {
                                                            p.seekTo(a.resumeAt);
                                                        }
                                                        a.resumeAt = 0;
                                                    } else if (a.resumeAt < 0) {
                                                        skipEvaluator.suppressManualIntro();
                                                        a.resumeAt = 0;
                                                    } else if (initDur > 0) {
                                                        IntroSkipEvaluator.Decision initDecision =
                                                                skipEvaluator.evaluate(
                                                                        Math.max(
                                                                                0,
                                                                                p
                                                                                        .getCurrentPosition()),
                                                                        initDur,
                                                                        hasNextEpisode(),
                                                                        a.prefs.getBoolean(
                                                                                Prefs.AUTO_NEXT,
                                                                                true));
                                                        if (initDecision.action
                                                                        == IntroSkipEvaluator
                                                                                .ACTION_SEEK
                                                                && initDecision.targetMs > 0L) {
                                                            lastKnownPosMs =
                                                                    (int) initDecision.targetMs;
                                                            p.seekTo((int) initDecision.targetMs);
                                                            if (!initDecision.toastMessage.isEmpty()
                                                                    && a.foreground) {
                                                                a.toast(initDecision.toastMessage);
                                                            }
                                                        }
                                                    }
                                                    boolean play =
                                                            !startPaused
                                                                    && allowBackgroundAudio()
                                                                    && !pausedForBackground;
                                                    startPaused = false;
                                                    if (play) {
                                                        userPaused = false;
                                                        p.start();
                                                        syncPlayPauseVisual(true);
                                                        a.ui.removeCallbacks(ticker);
                                                        a.ui.post(ticker);
                                                    } else {
                                                        userPaused = true;
                                                        p.pause();
                                                        syncPlayPauseVisual(false);
                                                    }
                                                });
                                        bindInlineRuntimeListeners(
                                                mp, ep, actualPlan, effective, serial);
                                        mp.prepareAsync();
                                    } catch (Throwable prepErr) {
                                        PlaybackController.detachAllPlayerListeners(mp);
                                        try {
                                            mp.setSurface(null);
                                        } catch (Throwable ignored) {
                                        }
                                        try {
                                            mp.release();
                                        } catch (Throwable ignored) {
                                        }
                                        if (player == mp) {
                                            player = null;
                                            activeEnginePlan = null;
                                            prepared = false;
                                        }
                                        a.ui.removeCallbacks(ticker);
                                        if (a.inlinePlayer == MobileInlinePlayer.this) {
                                            VideoOutput.setWindowHdrMode(a, false);
                                            a.syncAutoPip();
                                        }
                                        throw prepErr;
                                    }
                                    boolean baiduReader = isBaiduDriveStream(ep);
                                    boolean isoStream =
                                            BlurayIsoProxy.isIsoTarget(ep.url, ep)
                                                    || effective.contains("/bluray/");
                                    long prepareTimeoutMs =
                                            PlaybackController.resolveVodPrepareTimeoutMs(
                                                    streamDrive(), baiduReader, isoStream);
                                    if (prepareTimeoutMs > 0L) {
                                        a.ui.postDelayed(
                                                () -> {
                                                    if (closed
                                                            || prepared
                                                            || isoProbeInFlight
                                                            || serial != loadSerial
                                                            || player != mp) {
                                                        return;
                                                    }
                                                    releaseInternalPlayer();
                                                    if (tryAdvanceInlineQuality(site, ep)) {
                                                        showInlineLoading("当前画质加载超时，正在切换备用画质…");
                                                        startResolvedStream();
                                                        return;
                                                    }
                                                    showInlineFailure("网盘线路加载超时，点击重试或切换线路");
                                                },
                                                prepareTimeoutMs);
                                    }
                                    return mp;
                                },
                                e -> showInlineFailure("播放失败：" + a.message(e)));
                    } catch (Throwable e) {
                        a.ui.post(
                                () -> {
                                    if (closed || serial != loadSerial) return;
                                    showInlineFailure("播放失败：" + a.message(e));
                                });
                    }
                });
    }

    private void updateInlineHdr(MoviePlayer source, boolean hdr) {
        if (closed || player != source || surfaceView == null || a.inlinePlayer != this) return;
        surfaceView.setHdrContent(hdr);
        VideoOutput.setWindowHdrMode(
                a, hdr && surfaceView.usesSurfaceView() && source.outputsHdrSurface());
    }

    private boolean inlineSubtitlePrefApplied;

    private void applyInlineSubtitleStyle() {
        if (subtitleView == null || a == null || a.prefs == null) return;
        int stylePreset = Prefs.clampSubtitleStyle(a.prefs.getInt(Prefs.SUBTITLE_STYLE, 0));
        int weight = Prefs.clampSubtitleWeight(a.prefs.getInt(Prefs.SUBTITLE_WEIGHT, 50));
        int fullSize = Prefs.clampSubtitleSize(a.prefs.getInt(Prefs.SUBTITLE_SIZE, 45));
        int fullBottom = Prefs.clampSubtitleBottom(a.prefs.getInt(Prefs.SUBTITLE_BOTTOM, 24));
        int offsetX = Prefs.clampSubtitleOffsetX(a.prefs.getInt(Prefs.SUBTITLE_OFFSET_X, 0));
        int inlineSize = Math.max(30, Math.min(72, Math.round(fullSize * 1.10f)));
        int inlineBottom = Math.max(2, Math.min(68, Math.round(fullBottom * 0.35f)));
        subtitleView.applyStylePreset(stylePreset, weight);
        subtitleView.setSubtitleSizeValue(inlineSize);
        subtitleView.setSubtitleBottomDp(inlineBottom);
        subtitleView.setHorizontalOffsetPercent(offsetX);
        if (player != null) {
            player.applySubtitleStyle(inlineSize, inlineBottom, stylePreset, weight, offsetX);
        }
    }

    private void applyInlineRememberedSubtitleIfNeeded(MoviePlayer mp, Cms.Episode ep) {
        if (inlineSubtitlePrefApplied
                || closed
                || mp == null
                || player != mp
                || !prepared
                || site == null
                || "live".equals(site.key)) {
            return;
        }
        String videoKey = VideoSkipStore.videoKeyFrom(video, rawEpisode != null ? rawEpisode : ep);
        SubtitlePreferenceStore.Selection saved = null;
        if (!videoKey.isEmpty()) {
            if (a.privateMode) {
                saved = SubtitlePreferenceStore.getPrivate(site.key, videoKey);
            } else if (a.prefs != null) {
                saved =
                        SubtitlePreferenceStore.read(
                                a.prefs.getString(Prefs.VIDEO_SUBTITLE_RECORDS, "[]"),
                                site.key,
                                videoKey);
            }
        }
        if (saved != null && saved.disabled) {
            inlineSubtitlePrefApplied = true;
            mp.selectTrack(3, -2);
            return;
        }
        if (ep != null && ep.media != null) {
            org.json.JSONArray subs = ep.media.optJSONArray("subtitles");
            if (subs != null) {
                for (int i = 0; i < subs.length(); i++) {
                    org.json.JSONObject sub = subs.optJSONObject(i);
                    if (sub == null || sub.optString("url").trim().isEmpty()) continue;
                    String id = sub.optString("id", "").trim();
                    if (id.startsWith("marco_ext_sub_") || id.startsWith("marco_ai_sub_")) {
                        inlineSubtitlePrefApplied = true;
                        return;
                    }
                }
            }
        }
        java.util.List<String> labels = mp.trackLabels(3);
        if (labels == null || labels.isEmpty()) {
            return;
        }
        if (saved != null) {
            int matched = SubtitlePreferenceStore.matchTrackIndex(saved, labels);
            if (matched >= 0) {
                inlineSubtitlePrefApplied = true;
                String current = labels.get(matched);
                if (current == null || !current.trim().startsWith("✓")) {
                    mp.selectTrack(3, matched);
                }
            }
            return;
        }
        inlineSubtitlePrefApplied = true;
        int autoSub = SubtitlePreferenceStore.pickBestSubtitleTrack(labels);
        if (autoSub >= 0) {
            mp.selectTrack(3, autoSub);
        }
    }

    private void bindInlineRuntimeListeners(
            final MoviePlayer mp,
            final Cms.Episode ep,
            final PlaybackController.EnginePlan actualPlan,
            final String effective,
            final int serial) {
        bindInlineRuntimeListeners(mp, ep, actualPlan, effective, serial, false);
    }

    private void bindInlineRuntimeListeners(
            final MoviePlayer mp,
            final Cms.Episode ep,
            final PlaybackController.EnginePlan actualPlan,
            final String effective,
            final int serial,
            final boolean preserveExistingSubtitleTrack) {
        inlineSubtitlePrefApplied = preserveExistingSubtitleTrack;
        applyInlineSubtitleStyle();
        mp.bindSubtitles(subtitleView, null);
        mp.setOnTextTracksChangedListener(
                () -> {
                    if (!closed && serial == loadSerial && player == mp) {
                        applyInlineRememberedSubtitleIfNeeded(mp, ep);
                    }
                });
        mp.setOnHdrChangedListener(
                hdr -> {
                    if (serial == loadSerial) updateInlineHdr(mp, hdr);
                });
        mp.setOnVideoSizeChangedListener(
                (p, w, h) -> {
                    if (closed || serial != loadSerial || player != mp) {
                        return;
                    }
                    if (w > 0 && h > 0) {
                        inlineVideoWidth = w;
                        inlineVideoHeight = h;
                    }
                    applyInlineAspect();
                    if (a.inlinePlayer == this) a.syncAutoPip();
                });
        mp.setOnCompletionListener(
                p -> {
                    if (closed || serial != loadSerial || player != mp) {
                        return;
                    }
                    handleInlineCompletion(mp);
                });
        mp.setOnErrorListener(
                (p, what, extra) -> {
                    if (closed || serial != loadSerial || player != mp || isoProbeInFlight) {
                        return true;
                    }
                    AppLog.w(
                            "MobileInlinePlayer",
                            "Inline error what="
                                    + what
                                    + " extra="
                                    + extra
                                    + " engine="
                                    + actualPlan.engineLabel,
                            null);
                    final Runnable continueInlineError =
                            () -> {
                                if (closed || serial != loadSerial || player != mp) {
                                    return;
                                }
                                int errPos = 0;
                                int errDur = 0;
                                try {
                                    errPos = Math.max(0, p.getCurrentPosition());
                                    errDur = Math.max(0, p.getDuration());
                                } catch (Throwable ignored) {
                                }
                                if (errPos <= 0) errPos = lastKnownPosMs;
                                if (errDur <= 0) errDur = lastKnownDurMs;
                                if (PlaybackController.shouldTreatErrorAsNaturalCompletion(
                                        site != null && "live".equals(site.key),
                                        prepared,
                                        actualPlan.engine == PlaybackController.ENGINE_MPV,
                                        what,
                                        errPos,
                                        errDur)) {
                                    handleInlineCompletion(mp);
                                    return;
                                }
                                if (isBaiduDriveStream(ep) && what >= 2000 && what < 3000) {
                                    releaseInternalPlayer();
                                    showInlineFailure("百度线路未返回可播放的数据，点击重试或切换线路");
                                    return;
                                }
                                if (!streamDrive().isEmpty()
                                        && isNetdiskRecoverableError(actualPlan.engine, what)) {
                                    int position = captureResumePosition();
                                    if (position > 0) a.resumeAt = position;
                                    releaseInternalPlayer();
                                    boolean autoSwitchDrive =
                                            a.mobilePrefs()
                                                    .getBoolean(Prefs.AUTO_SWITCH_KERNEL, true);
                                    int recovery =
                                            decideNetdiskStreamRecovery(
                                                    site,
                                                    ep,
                                                    actualPlan.engine,
                                                    autoSwitchDrive,
                                                    MpvPlayer.isAvailable(),
                                                    PlaybackController.wasLoopbackCacheOrHlsUrl(
                                                            effective),
                                                    p.isUnsupportedDolbyVisionProfile5(),
                                                    renewedDriveStream);
                                    if (recovery == NETDISK_RECOVERY_RENEW) {
                                        renewedDriveStream = true;
                                        lastDriveRenewAtMs =
                                                android.os.SystemClock.elapsedRealtime();
                                        driveRenewCount++;
                                        String dk = streamDrive();
                                        Cms.Config siteCfg =
                                                PlaybackController.playbackConfig(a, site);
                                        String scope =
                                                site != null
                                                        ? NetdiskCookieSync.siteScope(siteCfg, site)
                                                        : "";
                                        boolean needsCookieSync =
                                                !a.privateMode
                                                        && !dk.isEmpty()
                                                        && NetdiskStore.isLoggedIn(a, dk)
                                                        && !NetdiskCookieSync
                                                                .authorizedSiteAccounts(a, scope)
                                                                .containsKey(dk);
                                        if (needsCookieSync) {
                                            final int syncSerial = loadSerial;
                                            showInlineLoading("正在同步网盘 Cookie 并重新获取播放地址…");
                                            NetdiskCookieSync.syncAllSourcesAsync(
                                                    a,
                                                    siteCfg,
                                                    false,
                                                    true,
                                                    rep -> {
                                                        if (closed
                                                                || syncSerial != loadSerial
                                                                || a.isFinishing()
                                                                || a.isDestroyed()
                                                                || a.inlinePlayer != this) {
                                                            return;
                                                        }
                                                        a.resolvePlayer(
                                                                site,
                                                                video,
                                                                activeLine,
                                                                rawEpisode);
                                                    });
                                        } else {
                                            showInlineLoading("正在重新获取网盘播放地址…");
                                            a.resolvePlayer(site, video, activeLine, rawEpisode);
                                        }
                                    } else if (recovery == NETDISK_RECOVERY_RETRY_STREAM) {
                                        startResolvedStream();
                                    } else {
                                        showInlineFailure("网盘读取中断，点击重试或切换线路");
                                    }
                                    return;
                                }
                                boolean autoSwitch =
                                        a.mobilePrefs().getBoolean(Prefs.AUTO_SWITCH_KERNEL, true);
                                JSONObject media = ep != null ? ep.media : null;
                                if (!autoSwitch
                                        && actualPlan.engine == PlaybackController.ENGINE_MPV
                                        && what == MpvPlayer.ERROR_WHAT_FD_LEAK
                                        && media != null
                                        && !media.optBoolean(
                                                PlaybackController.MEDIA_KEY_MPV_FD_RETRY)) {
                                    try {
                                        media.put(PlaybackController.MEDIA_KEY_MPV_FD_RETRY, true);
                                    } catch (Exception ignored) {
                                    }
                                    int resumePos = captureResumePosition();
                                    if (resumePos > 0) {
                                        a.resumeAt = resumePos;
                                    }
                                    startResolvedStream();
                                    showInlineLoading("检测到播放器渲染句柄异常，正在自动恢复 MPV…");
                                    return;
                                }
                                if (!autoSwitch
                                        && actualPlan.engine == PlaybackController.ENGINE_MPV
                                        && what == -2
                                        && media != null
                                        && !media.optBoolean(
                                                PlaybackController.MEDIA_KEY_MPV_FREEZE_RETRY)) {
                                    try {
                                        if (mp instanceof MpvPlayer) {
                                            media.put(
                                                    PlaybackController
                                                            .MEDIA_KEY_MPV_FREEZE_FROM_HWDEC,
                                                    ((MpvPlayer) mp).currentHwdecForFreezeRetry());
                                        }
                                        media.put(
                                                PlaybackController.MEDIA_KEY_MPV_FREEZE_RETRY,
                                                true);
                                    } catch (Exception ignored) {
                                    }
                                    int resumePos = captureResumePosition();
                                    if (resumePos > 0) {
                                        a.resumeAt = resumePos;
                                    }
                                    startResolvedStream();
                                    showInlineLoading("检测到画面卡住，正在恢复 MPV 解码管线…");
                                    return;
                                }
                                boolean proxyFailureCandidate =
                                        what != MpvPlayer.ERROR_WHAT_VIDEO_FREEZE
                                                && what != MpvPlayer.ERROR_WHAT_FD_LEAK
                                                && PlaybackController.wasLoopbackCacheOrHlsUrl(
                                                        effective);
                                String reason =
                                        PlaybackController.advanceFallbackPlan(
                                                media,
                                                actualPlan.engine,
                                                actualPlan.softwareFallback,
                                                autoSwitch,
                                                MpvPlayer.isAvailable(),
                                                proxyFailureCandidate,
                                                p.isUnsupportedDolbyVisionProfile5());
                                if (reason != null) {
                                    int resumePos = captureResumePosition();
                                    if (resumePos > 0) {
                                        a.resumeAt = resumePos;
                                    }
                                    startResolvedStream();
                                    return;
                                }
                                if (!prepared
                                        && site != null
                                        && !"live".equals(site.key)
                                        && !MobileDownloads.DOWNLOAD_SITE_KEY.equals(site.key)
                                        && video != null
                                        && video.id != null
                                        && !video.id.isEmpty()
                                        && rawEpisode != null
                                        && (rawEpisode.media == null
                                                || !rawEpisode.media.optBoolean(
                                                        "_freshDetailRetried"))) {
                                    if (rawEpisode.media == null) {
                                        rawEpisode.media = new JSONObject();
                                    }
                                    try {
                                        rawEpisode.media.put("_freshDetailRetried", true);
                                    } catch (Exception ignored) {
                                    }
                                    final Cms.Site retrySite = site;
                                    final Cms.Video retryVideo = video;
                                    final Cms.Line retryLine = activeLine;
                                    final Cms.Episode retryRawEp = rawEpisode;
                                    final int retrySerial = loadSerial;
                                    releaseInternalPlayer();
                                    showInlineLoading("播放地址可能已过期，正在刷新详情重试…");
                                    SourceController.invalidateCachedDetail(
                                            a, retrySite, retryVideo.id);
                                    SourceController.loadDetail(
                                            a,
                                            retrySite,
                                            retryVideo.id,
                                            freshVid -> {
                                                if (closed
                                                        || retrySerial != loadSerial
                                                        || freshVid == null
                                                        || freshVid.lines == null
                                                        || freshVid.lines.isEmpty()) {
                                                    if (!closed && retrySerial == loadSerial) {
                                                        a.resolvePlayer(
                                                                retrySite,
                                                                retryVideo,
                                                                retryLine,
                                                                retryRawEp);
                                                    }
                                                    return;
                                                }
                                                Cms.Line matchedLine = null;
                                                if (retryLine != null && retryLine.name != null) {
                                                    for (Cms.Line fl : freshVid.lines) {
                                                        if (fl != null
                                                                && retryLine.name.equals(fl.name)) {
                                                            matchedLine = fl;
                                                            break;
                                                        }
                                                    }
                                                }
                                                if (matchedLine == null) {
                                                    matchedLine = freshVid.lines.get(0);
                                                }
                                                Cms.Episode matchedEp =
                                                        PlaybackController.findMatchingEpisode(
                                                                matchedLine, retryLine, retryRawEp);
                                                if (matchedEp == null
                                                        && matchedLine.episodes != null
                                                        && !matchedLine.episodes.isEmpty()) {
                                                    matchedEp = matchedLine.episodes.get(0);
                                                }
                                                if (matchedEp != null) {
                                                    if (matchedEp.media == null) {
                                                        matchedEp.media = new JSONObject();
                                                    }
                                                    try {
                                                        matchedEp.media.put(
                                                                "_freshDetailRetried", true);
                                                    } catch (Exception ignored) {
                                                    }
                                                    this.activeLine = matchedLine;
                                                    this.rawEpisode = matchedEp;
                                                    a.activeLine = matchedLine;
                                                    a.activeEpisode = matchedEp;
                                                    a.resolvePlayer(
                                                            retrySite,
                                                            retryVideo,
                                                            matchedLine,
                                                            matchedEp);
                                                } else {
                                                    a.resolvePlayer(
                                                            retrySite,
                                                            retryVideo,
                                                            retryLine,
                                                            retryRawEp);
                                                }
                                            },
                                            err -> {
                                                if (!closed && retrySerial == loadSerial) {
                                                    a.resolvePlayer(
                                                            retrySite,
                                                            retryVideo,
                                                            retryLine,
                                                            retryRawEp);
                                                }
                                            });
                                    return;
                                }
                                if (autoSwitch
                                        && video != null
                                        && video.lines != null
                                        && video.lines.size() > 1
                                        && activeLine != null
                                        && rawEpisode != null) {
                                    int curLineIdx = video.lines.indexOf(activeLine);
                                    int hopCount =
                                            rawEpisode.media != null
                                                    ? rawEpisode.media.optInt("_lineHopCount", 0)
                                                    : 0;
                                    if (curLineIdx >= 0
                                            && hopCount < Math.min(3, video.lines.size() - 1)) {
                                        Cms.Line nextLine = null;
                                        Cms.Episode nextEp = null;
                                        for (int off = 1; off < video.lines.size(); off++) {
                                            Cms.Line candLine =
                                                    video.lines.get(
                                                            (curLineIdx + off)
                                                                    % video.lines.size());
                                            if (candLine == null || candLine == activeLine)
                                                continue;
                                            Cms.Episode candEp =
                                                    PlaybackController.findMatchingEpisode(
                                                            candLine, activeLine, rawEpisode);
                                            if (candEp != null
                                                    && PlaybackController.canAutoHopToLine(
                                                            a, site, candLine, candEp)) {
                                                nextLine = candLine;
                                                nextEp = candEp;
                                                break;
                                            }
                                        }
                                        if (nextEp != null
                                                && nextLine != null
                                                && nextLine != activeLine) {
                                            if (nextEp.media == null) {
                                                nextEp.media = new JSONObject();
                                            }
                                            try {
                                                nextEp.media.put("_lineHopCount", hopCount + 1);
                                            } catch (Exception ignored) {
                                            }
                                            int resumePos = captureResumePosition();
                                            if (resumePos > 0) {
                                                a.resumeAt = resumePos;
                                            }
                                            a.toast("当前线路异常，已自动切换至 " + nextLine.name);
                                            startEpisode(
                                                    site, video, nextLine, nextEp, tmdbId, isTv,
                                                    seasonNum, epNum);
                                            return;
                                        }
                                    }
                                }
                                flushHistoryProgress();
                                playbackErrored = true;
                                releaseInternalPlayer();
                                showInlineFailure(
                                        autoSwitch
                                                ? ("播放失败（"
                                                        + actualPlan.engineLabel
                                                        + "），可点右上角外部播放或右下角全屏重试")
                                                : ("播放失败（"
                                                        + actualPlan.engineLabel
                                                        + "，已关闭自动切核），请手动切换内核或线路"));
                            };

                    if (PlaybackController.shouldProbeIsoOnPlaybackError(
                            site != null && "live".equals(site.key),
                            actualPlan.engine == PlaybackController.ENGINE_MPV,
                            what,
                            prepared,
                            ep)) {
                        isoProbeInFlight = true;
                        try {
                            if (ep.media == null) ep.media = new JSONObject();
                            ep.media.put(PlaybackController.MEDIA_KEY_ISO_PROBE_ATTEMPTED, true);
                        } catch (Exception ignored) {
                        }
                        String normProbeUrl = ep.url;
                        if (Cms.isHttp(ep.url)) {
                            try {
                                normProbeUrl =
                                        ProxyAddress.normalizeMediaHttpUrl(
                                                Cms.normalizeHttp(ep.url));
                            } catch (Exception ignored) {
                                normProbeUrl = ProxyAddress.normalizeMediaHttpUrl(ep.url);
                            }
                        }
                        final String probeTarget = normProbeUrl;
                        final Map<String, String> probeHeaders =
                                site != null
                                        ? Cms.inheritedHeaders(site.api, ep.url, site.headers)
                                        : new java.util.LinkedHashMap<>();
                        Cms.mergeHeaders(probeHeaders, ep.headers);
                        final int resumePos = captureResumePosition();
                        showInlineLoading("正在识别媒体格式…");
                        PlaybackController.PLAYER_RESOLVE.execute(
                                () -> {
                                    boolean detectedIso =
                                            BlurayIsoProxy.probeIsIsoStream(
                                                    probeTarget, probeHeaders);
                                    a.ui.post(
                                            () -> {
                                                if (closed
                                                        || serial != loadSerial
                                                        || player != mp) {
                                                    return;
                                                }
                                                isoProbeInFlight = false;
                                                if (detectedIso) {
                                                    try {
                                                        ep.media.put("_isoHint", true);
                                                        ep.media.remove(
                                                                PlaybackController
                                                                        .MEDIA_KEY_DIRECT_URL_FALLBACK);
                                                        PlaybackController
                                                                .clearTransientFallbackFlags(
                                                                        ep.media);
                                                    } catch (Exception ignored) {
                                                    }
                                                    if (resumePos > 0) a.resumeAt = resumePos;
                                                    showInlineLoading("检测到蓝光/DVD 原盘镜像，正在挂载正片流…");
                                                    startResolvedStream();
                                                } else {
                                                    hideInlineStatus();
                                                    continueInlineError.run();
                                                }
                                            });
                                });
                        return true;
                    }
                    continueInlineError.run();
                    return true;
                });
    }

    private void handleInlineCompletion(MoviePlayer mp) {
        PlaybackController.finishCloudTransfer(a, resolvedEpisode, mp);
        int repeatMode = a != null && a.prefs != null ? a.prefs.getInt(Prefs.REPEAT_MODE, 0) : 0;
        if (repeatMode == 1 && mp != null && prepared) {
            int introSec = PlaybackControls.getVideoIntro(a, site, video);
            int targetMs = Math.max(0, introSec * 1000);
            int dur = Math.max(0, mp.getDuration());
            if (dur > 0 && targetMs >= dur - 1000) targetMs = 0;
            try {
                mp.seekTo(targetMs);
                mp.start();
                completed = false;
                userPaused = false;
                syncPlayPauseVisual(true);
                a.ui.removeCallbacks(ticker);
                a.ui.post(ticker);
                return;
            } catch (Throwable ignored) {
            }
        }
        if (!stepNextEpisode()) {
            completed = true;
            userPaused = true;
            syncPlayPauseVisual(false);
        }
    }

    private boolean stepNextEpisode() {
        return stepNextEpisode(false);
    }

    private boolean stepNextEpisode(boolean manual) {
        if (activeLine == null || activeLine.episodes == null || rawEpisode == null) {
            return false;
        }
        boolean autoNext = manual || a.prefs.getBoolean(Prefs.AUTO_NEXT, true);
        int rawRepeatMode = a.prefs.getInt(Prefs.REPEAT_MODE, 0);
        int effectiveRepeatMode = manual && rawRepeatMode == 1 ? 0 : rawRepeatMode;
        int idx = resolveEpisodeIndex(activeLine, rawEpisode);
        int nextIdx =
                resolveNextEpisodeIndex(
                        idx, activeLine.episodes.size(), autoNext, effectiveRepeatMode);
        if (nextIdx >= 0 && nextIdx < activeLine.episodes.size()) {
            flushHistoryProgress();
            Cms.Episode next = activeLine.episodes.get(nextIdx);
            int targetEpNum = (nextIdx == idx + 1) ? (epNum + 1) : (nextIdx + 1);
            a.resumeAt = 0;
            if (trySeamlessInlineStep(next, targetEpNum)) {
                return true;
            }
            if (nextIdx == idx + 1) {
                startEpisode(site, video, activeLine, next, tmdbId, isTv, seasonNum, epNum + 1);
            } else {
                startEpisode(site, video, activeLine, next, tmdbId, isTv, seasonNum, targetEpNum);
            }
            return true;
        }
        return false;
    }

    private boolean trySeamlessInlineStep(Cms.Episode nextRaw, int nextEpNum) {
        if (closed
                || player == null
                || !player.isStandardMedia3Engine()
                || renderSurface == null
                || !renderSurface.isValid()
                || site == null
                || video == null
                || activeLine == null
                || nextRaw == null) {
            return false;
        }
        NextEpisodePreloader.PreloadedEntry pre =
                NextEpisodePreloader.consumeEntryIfFresh(
                        site, activeLine, nextRaw, SystemClock.elapsedRealtime());
        Cms.Episode resolvedCand =
                (pre != null && pre.resolvedEpisode != null && Cms.isMedia(pre.resolvedEpisode.url))
                        ? pre.resolvedEpisode
                        : null;
        if (resolvedCand == null
                && site.supported()
                && !site.requiresParser
                && nextRaw.url != null) {
            String rewritten = LocalProxy.rewrite(nextRaw.url.trim());
            if (Cms.isDirectStreamUrl(rewritten) && !Cms.isNetdiskSharePage(rewritten)) {
                resolvedCand = new Cms.Episode();
                resolvedCand.name = nextRaw.name;
                resolvedCand.url = rewritten;
                resolvedCand.headers.putAll(nextRaw.headers);
                try {
                    resolvedCand.media =
                            nextRaw.media != null
                                    ? new JSONObject(nextRaw.media.toString())
                                    : new JSONObject();
                } catch (Exception ignored) {
                    resolvedCand.media = new JSONObject();
                }
            }
        }
        if (resolvedCand == null) {
            return false;
        }
        int engPref = a.prefs != null ? a.prefs.getInt(Prefs.PLAYER_ENGINE, 0) : 0;
        int decMode = a.prefs != null ? a.prefs.getInt(Prefs.DECODER_MODE, 0) : 0;
        if (!PlaybackController.isSeamlessMedia3SwitchEligible(
                site.key,
                a.miniMode,
                a.isCast(),
                engPref,
                decMode,
                PlaybackController.deviceSupportsNativeDolbyVision(a),
                resolvedCand.url,
                nextRaw.name,
                activeLine.name,
                video.title,
                video.remarks,
                resolvedCand)) {
            return false;
        }

        final MoviePlayer mp = this.player;
        final Cms.Episode resolvedNext = resolvedCand;
        if (inlineGesture != null) {
            inlineGesture.cancel(PlayerGestureStateMachine.InterruptReason.EPISODE_SWITCH);
        }
        PlaybackController.finishCloudTransfer(a, this.resolvedEpisode, mp);
        a.clearPlaybackLoading();
        a.stopWeb();

        String incomingCloud =
                resolvedNext.media != null ? resolvedNext.media.optString("_cloudLeaseId", "") : "";
        PersonalNetdiskBrowser.releaseActiveLeaseExcept(incomingCloud);
        PersonalNetdiskBrowser.adoptLeaseIfMatching(incomingCloud);
        String incomingBluray =
                resolvedNext.media != null
                        ? resolvedNext.media.optString("_blurayLeaseId", "")
                        : "";
        BlurayIsoProxy.releaseInactiveLeases(a, incomingBluray);

        prepared = false;
        a.ui.removeCallbacks(ticker);
        try {
            mp.pause();
        } catch (Throwable ignored) {
        }
        a.syncAutoPip();
        checkpointPolicy.reset();
        lastKnownPosMs = 0;
        lastKnownDurMs = 0;
        completed = false;
        playbackErrored = false;
        isoProbeInFlight = false;
        renewedDriveStream = false;
        lastDriveRenewAtMs = 0L;
        driveRenewCount = 0;
        userPaused = false;
        startPaused = false;

        this.rawEpisode = nextRaw;
        this.resolvedEpisode = resolvedNext;
        this.epNum = Math.max(1, nextEpNum);
        a.activeLine = activeLine;
        a.activeEpisode = nextRaw;
        MobileDetailScreen.syncActiveEpisodeHighlight(a, activeLine, nextRaw);

        CrossSourceHistoryMerger.EpisodeResumeMatch savedMatch =
                PlaybackController.lookupSavedBookmarkResult(a, site, video, activeLine, nextRaw);
        WatchHistory.Entry saved = savedMatch != null ? savedMatch.bookmark : null;
        this.matchedSavedBookmark = saved != null ? WatchHistory.cloneEntry(saved) : null;
        int savedResume = savedMatch != null ? savedMatch.resumePositionMs : 0;
        int manualIntro = PlaybackControls.getVideoIntro(a, site, video);
        int manualOutro = PlaybackControls.getVideoOutro(a, site, video);
        boolean blockCommIntro = PlaybackControls.isCommunityIntroBlocked(a, site, video);
        boolean blockCommOutro = PlaybackControls.isCommunityOutroBlocked(a, site, video);
        boolean introDbOn = a.mobilePrefs().getBoolean(Prefs.THEINTRODB_AUTO_SKIP, true);
        TmdbService.IntroTimestamps prefetchedTs =
                (introDbOn && pre != null) ? pre.prefetchedIntroDb : null;
        final int seamlessStartMs =
                IntroSkipEvaluator.computeSeamlessNextStartMs(
                        savedResume, manualIntro, blockCommIntro ? null : prefetchedTs);
        final boolean autoPreSkippedIntro = savedResume <= 0 && seamlessStartMs > 0;
        a.resumeAt = 0;

        final long epTok = ++episodeToken;
        skipEvaluator.resetForEpisode(epTok, manualIntro, manualOutro);
        skipEvaluator.setCommunityBlocks(blockCommIntro, blockCommOutro);
        if (seamlessStartMs > 0) {
            skipEvaluator.markLeadingIntroPreSkipped(seamlessStartMs);
        }
        boolean offlineOrLive = "live".equals(site.key) || "download".equals(site.key);
        if (!offlineOrLive && introDbOn && (!blockCommIntro || !blockCommOutro)) {
            if (prefetchedTs != null) {
                skipEvaluator.applyCommunityTimestamps(epTok, prefetchedTs);
            } else if (tmdbId > 0) {
                TmdbService.lookupIntroDbAsync(
                        a,
                        tmdbId,
                        isTv,
                        this.seasonNum,
                        this.epNum,
                        ts -> {
                            if (!closed && ts != null) {
                                skipEvaluator.applyCommunityTimestamps(epTok, ts);
                            }
                        });
            }
        }

        EpisodeNameCleaner.CleanedEpisode cleaned =
                EpisodeNameCleaner.clean(nextRaw.name, video.title, this.epNum);
        titleLabel.setText(video.title + " · " + cleaned.shortLabel);
        setNextEpVisible(hasNextEpisode());
        if (subtitleView != null) {
            subtitleView.setCues(Collections.emptyList());
        }
        scheduleDelayedInlineSeamlessLoading("正在无感缓冲下一集…");

        if (resolvedNext.media == null) {
            resolvedNext.media = new JSONObject();
        }
        final int serial = ++loadSerial;
        final int ticket = a.generation;
        final Cms.Site siteSnap = this.site;
        final Cms.Video videoSnap = this.video;
        final Cms.Line lineSnap = this.activeLine;
        final String lineNameSnap = lineSnap != null && lineSnap.name != null ? lineSnap.name : "";
        final String lineRawNameSnap = lineSnap != null ? lineSnap.rawName() : "";
        final PlaybackController.EnginePlan planSnap =
                this.activeEnginePlan != null
                        ? this.activeEnginePlan
                        : new PlaybackController.EnginePlan(
                                PlaybackController.ENGINE_MEDIA3,
                                false,
                                0,
                                false,
                                mp.activeEngineShortLabel(),
                                "");

        PlaybackController.PLAYER_INIT.execute(
                () -> {
                    try {
                        final Map<String, String> headers =
                                Cms.inheritedHeaders(
                                        siteSnap != null ? siteSnap.api : "",
                                        resolvedNext.url,
                                        siteSnap != null && siteSnap.headers != null
                                                ? siteSnap.headers
                                                : java.util.Collections.<String, String>emptyMap());
                        Cms.mergeHeaders(headers, resolvedNext.headers);
                        final String effective =
                                PlaybackController.preparePlayUrl(
                                        a, siteSnap, resolvedNext, headers);
                        a.ui.post(
                                () -> {
                                    if (closed
                                            || a.isFinishing()
                                            || serial != loadSerial
                                            || ticket != a.generation
                                            || player != mp) {
                                        return;
                                    }
                                    try {
                                        if (resolvedNext.name != null
                                                && !resolvedNext.name.isEmpty()) {
                                            resolvedNext.media.put(
                                                    "_episodeName", resolvedNext.name);
                                        }
                                        if (!lineNameSnap.isEmpty()) {
                                            resolvedNext.media.put("_lineName", lineNameSnap);
                                        }
                                        if (!lineRawNameSnap.isEmpty()) {
                                            resolvedNext.media.put("_lineRawName", lineRawNameSnap);
                                        }
                                        if (siteSnap != null && siteSnap.key != null) {
                                            resolvedNext.media.put("_siteKey", siteSnap.key);
                                        }
                                        if (videoSnap != null && videoSnap.title != null) {
                                            resolvedNext.media.put("_videoTitle", videoSnap.title);
                                        }
                                    } catch (Exception ignored) {
                                    }
                                    mp.setOnPreparedListener(
                                            p -> {
                                                if (closed
                                                        || a.isFinishing()
                                                        || serial != loadSerial
                                                        || player != mp) {
                                                    return;
                                                }
                                                prepared = true;
                                                applyConfiguredBaseSpeedIfNeeded(p);
                                                int initDur = 0;
                                                try {
                                                    initDur = Math.max(0, p.getDuration());
                                                    if (initDur > 0) {
                                                        lastKnownDurMs = initDur;
                                                        seekBar.setMax(initDur);
                                                    }
                                                    int curPos =
                                                            Math.max(0, p.getCurrentPosition());
                                                    lastKnownPosMs = curPos;
                                                    if (initDur > 0) {
                                                        seekBar.setProgress(
                                                                Math.min(curPos, initDur));
                                                        updateInlineTimeLabels(curPos, initDur);
                                                    }
                                                } catch (Throwable ignored) {
                                                }
                                                updateInlineHdr(p, p.isHdrVideo());
                                                hideInlineStatus();
                                                applyInlineAspect();
                                                applyInlineSubtitleStyle();
                                                applyInlineRememberedSubtitleIfNeeded(
                                                        mp, resolvedNext);
                                                float spd = a.prefs.getFloat(Prefs.PLAY_SPEED, 1f);
                                                if (Math.abs(spd - 1f) > 0.02f) p.setSpeed(spd);
                                                try {
                                                    p.setRepeatOne(shouldEnableInlineRepeatOne());
                                                } catch (Throwable ignored) {
                                                }
                                                long prePos = p.getAppliedInitialStartPositionMs();
                                                if (prePos > 0L) {
                                                    skipEvaluator.markLeadingIntroPreSkipped(
                                                            prePos);
                                                }
                                                a.resumeAt = 0;
                                                boolean play =
                                                        allowBackgroundAudio()
                                                                && !pausedForBackground;
                                                if (play) {
                                                    userPaused = false;
                                                    p.start();
                                                    syncPlayPauseVisual(true);
                                                    a.ui.removeCallbacks(ticker);
                                                    a.ui.post(ticker);
                                                } else {
                                                    userPaused = true;
                                                    p.pause();
                                                    syncPlayPauseVisual(false);
                                                }
                                            });
                                    bindInlineRuntimeListeners(
                                            mp, resolvedNext, planSnap, effective, serial);
                                    boolean switched =
                                            mp.hotTransitionToEpisode(
                                                    Uri.parse(effective),
                                                    headers,
                                                    resolvedNext.media,
                                                    Math.max(0, seamlessStartMs));
                                    if (!switched) {
                                        startResolvedStream();
                                        return;
                                    }
                                    if (autoPreSkippedIntro && a.foreground) {
                                        a.toast(
                                                "已无感切集 · 自动跳过片头 ("
                                                        + Math.max(
                                                                1,
                                                                Math.round(seamlessStartMs / 1000f))
                                                        + "s)");
                                    }
                                });
                    } catch (Throwable err) {
                        a.ui.post(
                                () -> {
                                    if (!closed && serial == loadSerial && player == mp) {
                                        startResolvedStream();
                                    }
                                });
                    }
                });
        return true;
    }

    private void togglePlayPause() {
        if (player == null || !prepared) return;
        if (player.isPlaying() || (!userPaused && !completed && !pausedForBackground)) {
            if (inlineGesture != null) {
                inlineGesture.cancel(PlayerGestureStateMachine.InterruptReason.PLAYBACK_PAUSED);
            }
            userPaused = true;
            player.pause();
            syncPlayPauseVisual(false);
            flushHistoryProgress();
        } else {
            if (completed) {
                completed = false;
                try {
                    player.seekTo(0);
                } catch (Exception ignored) {
                }
            }
            userPaused = false;
            pausedForBackground = false;
            player.start();
            syncPlayPauseVisual(true);
            a.ui.removeCallbacks(ticker);
            a.ui.post(ticker);
        }
    }

    void pause() {
        if (inlineGesture != null) {
            inlineGesture.cancel(PlayerGestureStateMachine.InterruptReason.PLAYBACK_PAUSED);
        }
        if (player != null) {
            userPaused = true;
            try {
                player.pause();
            } catch (Exception ignored) {
            }
            syncPlayPauseVisual(false);
            flushHistoryProgress();
        }
    }

    int captureResumePosition() {
        int pos = 0;
        if (player != null && prepared) {
            try {
                pos = Math.max(0, player.getCurrentPosition());
            } catch (Exception ignored) {
            }
        }
        return PlaybackController.resolveFallbackResumePosition(
                pos, lastKnownPosMs, a != null ? a.resumeAt : 0);
    }

    void updateCanonicalIdentity(String tmdbKey, String doubanId, String mediaYear) {
        String ct = WatchHistory.sanitizeTmdbKey(tmdbKey);
        if (!ct.isEmpty()) this.activeTmdbKey = ct;
        String cd = WatchHistory.sanitizeDoubanId(doubanId);
        if (!cd.isEmpty()) this.activeDoubanId = cd;
        String cy = WatchHistory.sanitizeMediaYear(mediaYear);
        if (!cy.isEmpty()) this.activeMediaYear = cy;
    }

    WatchHistory.Entry snapshotCurrentBookmark() {
        if (site == null
                || "live".equals(site.key)
                || "download".equals(site.key)
                || video == null
                || activeLine == null
                || rawEpisode == null) {
            return null;
        }
        int pos = captureResumePosition();
        int dur = lastKnownDurMs;
        if (player != null && prepared) {
            try {
                int liveDur = Math.max(0, player.getDuration());
                if (liveDur > 0) dur = liveDur;
            } catch (Exception ignored) {
            }
        }
        if (pos <= 0 && matchedSavedBookmark != null && matchedSavedBookmark.position > 0) {
            pos = matchedSavedBookmark.position;
        }
        if (dur <= 0 && matchedSavedBookmark != null && matchedSavedBookmark.duration > 0) {
            dur = matchedSavedBookmark.duration;
        }
        WatchHistory.Entry snapEntry =
                WatchHistory.buildPlaybackEntry(
                        site.key,
                        video.id,
                        video.title,
                        video.poster,
                        activeLine.rawName(),
                        activeLine.lineId(),
                        NetdiskStore.detectLineDriveKey(activeLine),
                        rawEpisode.name,
                        rawEpisode.url != null ? rawEpisode.url : "",
                        activeLine.episodes.indexOf(rawEpisode),
                        pos,
                        dur,
                        System.currentTimeMillis(),
                        matchedSavedBookmark,
                        activeTmdbKey,
                        activeDoubanId,
                        activeMediaYear);
        WatchHistory.attachSourceContext(snapEntry, site, a.config, a.configOrigin);
        return snapEntry;
    }

    void flushHistoryProgress() {
        if (player == null && lastKnownPosMs <= 0) return;
        try {
            int pos = 0;
            int dur = 0;
            if (player != null && prepared) {
                pos = Math.max(0, player.getCurrentPosition());
                dur = Math.max(0, player.getDuration());
            }
            if (pos <= 0) pos = lastKnownPosMs;
            if (dur <= 0) dur = lastKnownDurMs;
            if (dur > 0) {
                saveHistoryProgress(pos, dur, true);
            }
        } catch (Exception ignored) {
        }
    }

    void expandToShortDramaMode() {
        expandToFullscreenInternal(true);
    }

    void expandToFullscreen() {
        expandToFullscreenInternal(false);
    }

    private PlaybackController.LivePlayerHandoff detachForFullscreenHandoff(
            Cms.Site s, Cms.Video v, Cms.Line l, Cms.Episode raw, Cms.Episode res) {
        if (inlineGesture != null) {
            inlineGesture.cancel(PlayerGestureStateMachine.InterruptReason.EXIT_PLAYER);
        }
        if (!PlaybackController.canHandoffLivePlayer(player, prepared) || res == null) {
            return null;
        }
        MoviePlayer live = player;
        boolean wasPlaying = false;
        int vw = 0;
        int vh = 0;
        boolean hdr = false;
        try {
            wasPlaying =
                    live.isPlaying()
                            || (!userPaused
                                    && !pausedForBackground
                                    && !completed
                                    && !playbackErrored);
            vw = live.getVideoWidth();
            vh = live.getVideoHeight();
            hdr = live.isHdrVideo();
        } catch (Exception ignored) {
        }
        VideoOutput.RetainedSurface retained =
                (live instanceof MpvPlayer && surfaceView != null)
                        ? surfaceView.detachTextureForHandoff()
                        : null;
        boolean compatibleOutput =
                retained != null
                        || (surfaceView != null && !surfaceView.usesSurfaceView())
                        || live instanceof MpvPlayer;
        String leaseId = res.media != null ? res.media.optString("_cloudLeaseId", "") : "";
        PlaybackController.EnginePlan plan = activeEnginePlan;

        int curPosMs = 0;
        try {
            curPosMs = Math.max(0, live.getCurrentPosition());
        } catch (Exception ignored) {
        }
        boolean introAlreadyHandled = skipEvaluator.isManualIntroApplied() || curPosMs > 1500;
        flushHistoryProgress();
        PlaybackController.detachAllPlayerListeners(live);
        if (retained == null) {
            try {
                live.setSurface(null);
            } catch (Exception ignored) {
            }
        }
        // Clear ownership BEFORE detach() so detach() tears down inline UI without releasing live.
        this.player = null;
        this.prepared = false;
        this.activeEnginePlan = null;
        detach(true);
        return new PlaybackController.LivePlayerHandoff(
                live,
                s,
                v,
                l,
                raw,
                res,
                plan,
                wasPlaying,
                vw,
                vh,
                hdr,
                compatibleOutput,
                leaseId,
                retained,
                true,
                introAlreadyHandled);
    }

    boolean shrinkToFloatingMiniPlayer() {
        if (closed || !PlaybackController.canHandoffLivePlayer(player, prepared)) {
            return false;
        }
        Cms.Site s = site;
        Cms.Video v = video;
        Cms.Line l = activeLine;
        Cms.Episode raw = rawEpisode;
        Cms.Episode res = resolvedEpisode;
        if (res != null) {
            if (res.media == null) res.media = new JSONObject();
            try {
                if (tmdbId > 0) {
                    res.media.put("_tmdbId", tmdbId);
                    res.media.put("_isTv", isTv);
                    res.media.put("_seasonNum", seasonNum);
                    res.media.put("_epNum", epNum);
                }
            } catch (Exception ignored) {
            }
        }
        PlaybackController.LivePlayerHandoff handoff =
                detachForFullscreenHandoff(s, v, l, raw, res);
        if (handoff == null) return false;
        boolean mounted = MobileFloatingMiniPlayer.show(a, handoff) != null;
        if (onClosed != null) {
            onClosed.run();
        }
        return mounted;
    }

    private void expandToFullscreenInternal(boolean shortDrama) {
        Cms.Site s = site;
        Cms.Video v = video;
        Cms.Line l = activeLine;
        Cms.Episode raw = rawEpisode;
        Cms.Episode res = resolvedEpisode;
        int pos = captureResumePosition();
        if (res != null) {
            if (res.media == null) res.media = new JSONObject();
            try {
                if (tmdbId > 0) {
                    res.media.put("_tmdbId", tmdbId);
                    res.media.put("_isTv", isTv);
                    res.media.put("_seasonNum", seasonNum);
                    res.media.put("_epNum", epNum);
                }
            } catch (Exception ignored) {
            }
        }
        PlaybackController.setShortDramaMode(a, shortDrama);
        PlaybackController.LivePlayerHandoff handoff =
                detachForFullscreenHandoff(s, v, l, raw, res);
        if (handoff != null) {
            if (onClosed != null) onClosed.run();
            a.activeLine = l;
            a.activeEpisode = raw;
            a.resumeAt = 0;
            PlaybackController.LivePlayerHandoff staleHandoff = a.pendingLiveHandoff;
            a.pendingLiveHandoff = handoff;
            if (staleHandoff != null && staleHandoff != handoff) {
                PlaybackController.cleanupOrphanedLiveHandoff(
                        a,
                        staleHandoff,
                        handoff.cloudLeaseId,
                        PlaybackController.extractEpisodeBlurayLeaseId(handoff.resolvedEpisode));
            }
            PlaybackController.openPlayer(a, s, v, res);
            return;
        }
        if (res != null) {
            flushHistoryProgress();
            detach();
            if (onClosed != null) onClosed.run();
            a.activeLine = l;
            a.activeEpisode = raw;
            a.resumeAt = pos;
            PlaybackController.openPlayer(a, s, v, res);
            return;
        }
        if (s != null && v != null && l != null && raw != null) {
            pendingExpandFullscreen = true;
            pendingExpandShortDrama = shortDrama;
            showInlineLoading("正在解析并进入全屏…");
            if (a.playbackLoading == null) {
                a.resolvePlayer(s, v, l, raw);
            }
        }
    }

    private void saveHistoryProgress(int pos, int dur, boolean force) {
        if (a.privateMode || a.switchingPrivacy) {
            return;
        }
        if (site == null
                || "live".equals(site.key)
                || "download".equals(site.key)
                || video == null
                || activeLine == null
                || rawEpisode == null
                || dur <= 0) {
            return;
        }
        long now = System.currentTimeMillis();
        String lineKey = activeLine.rawName();
        String lineId = activeLine.lineId();
        String epUrl = rawEpisode.url != null ? rawEpisode.url : "";
        String epKey =
                site.key
                        + "\n"
                        + video.id
                        + "\n"
                        + (lineId.isEmpty() ? lineKey : lineId)
                        + "\n"
                        + rawEpisode.name
                        + "\n"
                        + epUrl;
        if (!checkpointPolicy.shouldWrite(now, pos, dur, epKey, force)) {
            return;
        }
        WatchHistory.Entry entry =
                WatchHistory.buildPlaybackEntry(
                        site.key,
                        video.id,
                        video.title,
                        video.poster,
                        lineKey,
                        lineId,
                        NetdiskStore.detectLineDriveKey(activeLine),
                        rawEpisode.name,
                        epUrl,
                        activeLine.episodes.indexOf(rawEpisode),
                        pos,
                        dur,
                        now,
                        matchedSavedBookmark,
                        activeTmdbKey,
                        activeDoubanId,
                        activeMediaYear);
        WatchHistory.attachSourceContext(entry, site, a.config, a.configOrigin);
        WatchHistory.enqueueUpsert(a.historyPersistence(), entry);
        MobileDynamicPill.markPlaybackReturned();
        CloudSyncDialog.scheduleAutoPush(a, force);
    }

    static final int NETDISK_RECOVERY_FAIL = 0;
    static final int NETDISK_RECOVERY_RETRY_STREAM = 1;
    static final int NETDISK_RECOVERY_RENEW = 2;

    static boolean tryAdvanceInlineQuality(Cms.Site site, Cms.Episode ep) {
        if (ep == null || ep.media == null) return false;
        org.json.JSONArray qualities = ep.media.optJSONArray("qualities");
        int qIdx = ep.media.optInt("_qualityIdx", 0);
        if (qualities == null || qIdx + 1 >= qualities.length()) return false;
        for (int nextIdx = qIdx + 1; nextIdx < qualities.length(); nextIdx++) {
            JSONObject nextQ = qualities.optJSONObject(nextIdx);
            String nextUrl = nextQ != null ? nextQ.optString("url", "").trim() : "";
            if (nextUrl.isEmpty() || LiveQualityPolicy.isEmbyLiveUrl(nextUrl)) continue;
            if (!MediaOptions.looksLikePlayableUrl(nextUrl)) continue;
            try {
                ep.media.put("_qualityIdx", nextIdx);
                PlaybackController.clearTransientFallbackFlags(ep.media);
                ep.media.remove(PlaybackController.MEDIA_KEY_DIRECT_URL_FALLBACK);
                ep.media.remove(PlaybackController.MEDIA_KEY_MPV_INCOMPATIBLE_DASH);
                ep.media.remove(PlaybackController.MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS);
            } catch (Exception ignored) {
            }
            PlaybackController.applyCandidateHeaders(site, ep, nextQ);
            ep.url = LocalProxy.rewrite(nextUrl);
            return true;
        }
        return false;
    }

    static boolean isNetdiskRecoverableError(int activeEngine, int what) {
        if (what >= 2000 && what < 3000) return true;
        return activeEngine == PlaybackController.ENGINE_MPV && what == -1;
    }

    static int decideNetdiskStreamRecovery(
            Cms.Site site,
            Cms.Episode ep,
            int activeEngine,
            boolean autoSwitchKernel,
            boolean mpvAvailable,
            boolean wasLoopbackCacheOrHls,
            boolean unsupportedDv5,
            boolean alreadyRenewedDriveStream) {
        JSONObject media = ep != null ? ep.media : null;
        if (autoSwitchKernel
                && wasLoopbackCacheOrHls
                && media != null
                && !media.optBoolean(PlaybackController.MEDIA_KEY_DIRECT_URL_FALLBACK)) {
            try {
                media.put(PlaybackController.MEDIA_KEY_DIRECT_URL_FALLBACK, true);
                PlaybackController.clearTransientFallbackFlags(media);
            } catch (Exception ignored) {
            }
            return NETDISK_RECOVERY_RETRY_STREAM;
        }
        if (tryAdvanceInlineQuality(site, ep)) {
            return NETDISK_RECOVERY_RETRY_STREAM;
        }
        if (!alreadyRenewedDriveStream) {
            return NETDISK_RECOVERY_RENEW;
        }
        if (autoSwitchKernel
                && media != null
                && (activeEngine == PlaybackController.ENGINE_MEDIA3
                        || activeEngine == PlaybackController.ENGINE_IJK)) {
            JSONObject drmObj = media.optJSONObject("drm");
            String drmScheme =
                    drmObj == null
                            ? media.optString("drmScheme", "")
                            : drmObj.optString("scheme", drmObj.optString("type", ""));
            if (mpvAvailable
                    && drmScheme.isEmpty()
                    && !media.optBoolean("_mpvFallback")
                    && !media.optBoolean(PlaybackController.MEDIA_KEY_TRY_MPV_FALLBACK)
                    && !media.optBoolean(PlaybackController.MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS)
                    && !media.optBoolean(PlaybackController.MEDIA_KEY_MPV_INCOMPATIBLE_DASH)) {
                try {
                    media.put(PlaybackController.MEDIA_KEY_TRY_MPV_FALLBACK, true);
                    if (unsupportedDv5) {
                        media.put(PlaybackController.MEDIA_KEY_FORCE_MPV_SOFTWARE_DOVI, true);
                    }
                } catch (Exception ignored) {
                }
                return NETDISK_RECOVERY_RETRY_STREAM;
            }
            if (!unsupportedDv5 && !media.optBoolean("_systemFallback")) {
                try {
                    media.put("_systemFallback", true);
                } catch (Exception ignored) {
                }
                return NETDISK_RECOVERY_RETRY_STREAM;
            }
        }
        // When MPV was the initial kernel (not already a fallback from Media3/IJK), allow one
        // fallback to Media3 before failing with "网盘读取中断".
        if (autoSwitchKernel
                && media != null
                && activeEngine == PlaybackController.ENGINE_MPV
                && !unsupportedDv5
                && !media.optBoolean(PlaybackController.MEDIA_KEY_TRY_MPV_FALLBACK)
                && !media.optBoolean("_mpvFallback")
                && !media.optBoolean("_mpvToMedia3Fallback")) {
            try {
                media.put("_mpvFallback", true);
                media.put("_mpvToMedia3Fallback", true);
            } catch (Exception ignored) {
            }
            return NETDISK_RECOVERY_RETRY_STREAM;
        }
        return NETDISK_RECOVERY_FAIL;
    }

    private void releaseInternalPlayer() {
        releaseInternalPlayer(false);
    }

    private void releaseInternalPlayer(boolean preserveLeasesForHandoff) {
        isoProbeInFlight = false;
        loadSerial++;
        cancelInlineChromeAutoHide();
        if (a.inlinePlayer == this) VideoOutput.setWindowHdrMode(a, false);
        a.ui.removeCallbacks(ticker);
        prepared = false;
        a.syncAutoPip();
        activeEnginePlan = null;
        checkpointPolicy.reset();
        if (subtitleView != null) {
            subtitleView.setCues(Collections.emptyList());
        }
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
        if (!preserveLeasesForHandoff) {
            String keepId = resolvedEpisode != null && !closed ? activeBlurayLeaseId() : "";
            BlurayIsoProxy.releaseInactiveLeases(a, keepId);
        }
    }

    private int videoHeight(int width, int height, int topInset) {
        int available = Math.max(1, height - topInset - a.navigationBarHeight());
        return Math.max(1, Math.min(Math.round(width * 9f / 16f), available / 2));
    }

    void closeWithTransition() {
        if (closed || closingWithTransition) return;
        if (MobileMotion.isReduced(a) || container == null || !container.isAttachedToWindow()) {
            closeAndNotify();
            return;
        }
        closingWithTransition = true;
        if (player != null) {
            try {
                if (player.isPlaying()) {
                    player.pause();
                }
            } catch (Throwable ignored) {
            }
        }
        container.animate().cancel();
        container
                .animate()
                .alpha(0f)
                .translationY(-a.dp(18))
                .scaleX(0.965f)
                .scaleY(0.965f)
                .setDuration(180L)
                .setInterpolator(MotionTokens.createAccelerateInterpolator())
                .withEndAction(
                        () -> {
                            if (container != null) {
                                container.setAlpha(1f);
                                container.setTranslationY(0f);
                                container.setScaleX(1f);
                                container.setScaleY(1f);
                            }
                            closingWithTransition = false;
                            if (!closed) {
                                closeAndNotify();
                            }
                        })
                .start();
    }

    void closeAndNotify() {
        MobileDynamicPill.markPlaybackReturned();
        detach(false);
        if (onClosed != null) {
            onClosed.run();
        }
    }

    void detach() {
        detach(false);
    }

    private void detach(boolean preserveLeasesForHandoff) {
        if (inlineGesture != null) {
            inlineGesture.cancel(PlayerGestureStateMachine.InterruptReason.EXIT_PLAYER);
        }
        flushHistoryProgress();
        closed = true;
        closingWithTransition = false;
        if (container != null) {
            container.animate().cancel();
        }
        pendingExpandFullscreen = false;
        pendingExpandShortDrama = false;
        if (a.playbackLoading != null) {
            a.clearPlaybackLoading();
        }
        if (sizeHost != null) sizeHost.removeOnLayoutChangeListener(sizeListener);
        episodeToken++;
        releaseInternalPlayer(preserveLeasesForHandoff);
        if (a.inlinePlayer == this) {
            a.inlinePlayer = null;
        }
        if (!preserveLeasesForHandoff) {
            BlurayIsoProxy.releaseInactiveLeases(a);
        }
        if (a.player == null && !MobileFloatingMiniPlayer.isPlaying(a)) {
            a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        if (container != null && container.getParent() instanceof ViewGroup) {
            ((ViewGroup) container.getParent()).removeView(container);
        }
        if (!preserveLeasesForHandoff && surfaceView != null) {
            surfaceView.release();
        }
        if (hostSlot != null) {
            hostSlot.setVisibility(View.GONE);
        }
    }

    /**
     * Touch gesture controller for {@link MobileInlinePlayer} small-window playback: supports
     * horizontal scrub seek, left/right vertical brightness &amp; volume adjustment, stationary
     * long-press (&gt;= 350ms) speed boost with horizontal slide detents (1.25x / 1.5x / 2.0x /
     * 3.0x) and swipe-up speed lock, single-tap chrome toggle, and double-tap play/pause &amp; side
     * +/-10s combo seek.
     */
    private final class InlineGestureController implements View.OnTouchListener {
        private final LinearLayout hudCard;
        private final TextView hudLabel;
        private final TouchPlayerGesture.SeekProgressBarView hudProgress;
        private final SpeedLockCapsule speedCapsule;
        private final PlayerGestureStateMachine fsm;
        private final Rect hitRect = new Rect();
        private final Rect areaRect = new Rect();
        private VelocityTracker velocityTracker;
        private long lastMoveTimeMs;
        private int startPositionMs;
        private int durationMs;
        private int targetSeekMs;
        private float startBrightness = 0.5f;
        private float startVolume = 0.5f;
        private int pendingDoubleTapSeekTargetMs = -1;
        private boolean hudShown;

        private final Runnable fsmTick = this::onFsmTick;
        private final Runnable hideHudTask = this::hideHud;
        private final Runnable commitDoubleTapSeekTask = this::flushPendingDoubleTapSeek;

        InlineGestureController(MainActivity activity) {
            boolean reducedTrans = activity.isReducedTransparency();
            int accent = MobileTheme.of(activity).accent;

            hudCard = activity.vertical();
            hudCard.setTag("inline-gesture-hud");
            hudCard.setGravity(Gravity.CENTER_HORIZONTAL);
            hudCard.setPadding(activity.dp(14), activity.dp(7), activity.dp(14), activity.dp(7));
            GradientDrawable bg = activity.bg(reducedTrans ? 0xF2141720 : 0xDC141720, 14);
            bg.setStroke(MobileTheme.hairlinePx(activity), 0x2CFFFFFF);
            hudCard.setBackground(bg);
            hudCard.setVisibility(View.GONE);

            hudLabel = activity.text("", 12f, Color.WHITE);
            hudLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            hudLabel.setGravity(Gravity.CENTER);
            hudLabel.setSingleLine(true);
            hudCard.addView(hudLabel, new LinearLayout.LayoutParams(-2, -2));

            hudProgress = new TouchPlayerGesture.SeekProgressBarView(activity);
            hudProgress.setVisibility(View.GONE);
            LinearLayout.LayoutParams pLp =
                    new LinearLayout.LayoutParams(activity.dp(140), activity.dp(4));
            pLp.topMargin = activity.dp(5);
            hudCard.addView(hudProgress, pLp);

            videoArea.addView(hudCard, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

            speedCapsule = new SpeedLockCapsule(activity);
            speedCapsule.setTag("inline-speed-capsule");
            speedCapsule.setAccentColor(accent);
            speedCapsule.setStatusIcons(
                    MobileIcons.drawable(activity, MobileIcons.IC_LOCK, 13.5f, Color.WHITE),
                    MobileIcons.drawable(activity, MobileIcons.IC_SPEED, 13.5f, Color.WHITE));
            speedCapsule.setAccessibilityFlags(MobileMotion.isReduced(activity), reducedTrans);
            FrameLayout.LayoutParams sLp =
                    new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            sLp.topMargin = activity.dp(10);
            videoArea.addView(speedCapsule, sLp);

            fsm = new PlayerGestureStateMachine(createFsmListener());
            refreshConfig();
        }

        private void refreshConfig() {
            PlayerGestureStateMachine.Config cfg = fsm.config();
            cfg.doubleTapCenter = PlayerHudPrefs.getDoubleTapCenter(a);
            cfg.doubleTapSides = PlayerHudPrefs.getDoubleTapSides(a);
            android.content.SharedPreferences prefs = a.mobilePrefs();
            cfg.doubleTapLeft = prefs.getString("gesture_tap_left", null);
            cfg.doubleTapCenter = prefs.getString("gesture_tap_center", cfg.doubleTapCenter);
            cfg.doubleTapRight = prefs.getString("gesture_tap_right", null);
            cfg.holdSpeed = prefs.getFloat(Prefs.LONG_PRESS_SPEED, 2f);
            cfg.holdLeft = prefs.getString("gesture_hold_left", "speed");
            cfg.holdCenter = prefs.getString("gesture_hold_center", "speed");
            cfg.holdRight = prefs.getString("gesture_hold_right", "speed");
            cfg.longPressRestoreMode = PlayerHudPrefs.getLongPressRestoreMode(a);
            int accent = MobileTheme.of(a).accent;
            hudProgress.setAccentColor(accent);
            speedCapsule.setAccentColor(accent);
            speedCapsule.setAccessibilityFlags(
                    MobileMotion.isReduced(a), a.isReducedTransparency());
        }

        private void onFsmTick() {
            if (closed) return;
            long nowMs = SystemClock.uptimeMillis();
            fsm.onTick(nowMs, buildEnv(0f, 0f, false));
            scheduleNextTick();
        }

        private void scheduleNextTick() {
            a.ui.removeCallbacks(fsmTick);
            long deadline = fsm.nextDeadlineMs();
            if (deadline >= 0L) {
                a.ui.postDelayed(fsmTick, Math.max(0L, deadline - SystemClock.uptimeMillis()));
            }
        }

        void onScreenLockedChanged(boolean locked) {
            long now = SystemClock.uptimeMillis();
            if (locked) {
                cancel(PlayerGestureStateMachine.InterruptReason.SCREEN_LOCKED);
            }
            fsm.setScreenLocked(locked, now);
        }

        void cancelForControlInteraction() {
            cancel(PlayerGestureStateMachine.InterruptReason.ACTION_CANCEL);
        }

        void cancel(PlayerGestureStateMachine.InterruptReason reason) {
            a.ui.removeCallbacks(fsmTick);
            a.ui.removeCallbacks(hideHudTask);
            if (reason == PlayerGestureStateMachine.InterruptReason.EXIT_PLAYER
                    || reason == PlayerGestureStateMachine.InterruptReason.EPISODE_SWITCH) {
                a.ui.removeCallbacks(commitDoubleTapSeekTask);
                pendingDoubleTapSeekTargetMs = -1;
            } else {
                flushPendingDoubleTapSeek();
            }
            userSeeking = false;
            recycleVelocity();
            fsm.cancel(reason, SystemClock.uptimeMillis());
            hideHud();
            speedCapsule.hide();
        }

        private void flushPendingDoubleTapSeek() {
            a.ui.removeCallbacks(commitDoubleTapSeekTask);
            int target = pendingDoubleTapSeekTargetMs;
            pendingDoubleTapSeekTargetMs = -1;
            if (target < 0 || closed || player == null || !prepared) return;
            lastKnownPosMs = target;
            player.seekToFast(target);
        }

        private void applySpeedSafely(float speed) {
            if (player != null && prepared && speed > 0f) {
                try {
                    player.setSpeed(speed);
                } catch (Throwable ignored) {
                }
            }
        }

        private void tickHaptic() {
            try {
                videoArea.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            } catch (Throwable ignored) {
            }
        }

        private void requestParentNoIntercept() {
            if (videoArea.getParent() != null) {
                videoArea.getParent().requestDisallowInterceptTouchEvent(true);
            }
        }

        void showScrubHud(String text, float progressFraction) {
            a.ui.removeCallbacks(hideHudTask);
            hudLabel.setText(text);
            if (progressFraction >= 0f) {
                hudProgress.setAccentColor(MobileTheme.of(a).accent);
                hudProgress.setProgressFraction(progressFraction);
                hudProgress.setVisibility(View.VISIBLE);
            } else {
                hudProgress.setVisibility(View.GONE);
            }
            if (!hudShown || hudCard.getVisibility() != View.VISIBLE) {
                hudShown = true;
                hudCard.bringToFront();
                snapInlineVisibility(hudCard, true);
            }
        }

        private void showBriefHud(String text) {
            showScrubHud(text, -1f);
            a.ui.postDelayed(hideHudTask, 1100L);
        }

        void hideHud() {
            a.ui.removeCallbacks(hideHudTask);
            hudShown = false;
            hudProgress.setVisibility(View.GONE);
            if (hudCard.getVisibility() != View.GONE) {
                snapInlineVisibility(hudCard, false);
            }
        }

        private int stageWidth() {
            return Math.max(1, videoArea.getWidth() > 0 ? videoArea.getWidth() : a.windowWidth());
        }

        private int verticalDragSpanPx() {
            int h = videoArea.getHeight();
            return Math.max(a.dp(170), h > 0 ? h : a.dp(210));
        }

        private void adjustInlineBrightness(float dy) {
            float level = SeekGesture.dragVerticalLevel(startBrightness, dy, verticalDragSpanPx());
            float clamped = Math.max(0.02f, Math.min(1.0f, level));
            WindowManager.LayoutParams attrs = a.getWindow().getAttributes();
            attrs.screenBrightness = clamped;
            a.getWindow().setAttributes(attrs);
            showScrubHud("屏幕亮度 " + Math.round(clamped * 100) + "%", clamped);
        }

        private void adjustInlineVolume(float dy) {
            float level = SeekGesture.dragVerticalLevel(startVolume, dy, verticalDragSpanPx());
            float clamped = Math.max(0f, Math.min(1f, level));
            AudioManager audio = (AudioManager) a.getSystemService(Context.AUDIO_SERVICE);
            if (audio != null) {
                int max = Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(clamped * max), 0);
                inlineMuted = audio.isStreamMute(AudioManager.STREAM_MUSIC) || clamped <= 0.01f;
                if (volumeIcon != null) {
                    volumeIcon.setTint(inlineMuted ? 0x70FFFFFF : Color.WHITE);
                }
            }
            showScrubHud("媒体音量 " + Math.round(clamped * 100) + "%", clamped);
        }

        private PlayerGestureStateMachine.Listener createFsmListener() {
            return new PlayerGestureStateMachine.ListenerAdapter() {
                @Override
                public void onSingleTap() {
                    if (closed || inSystemPip || inlineScreenLocked) return;
                    setInlineChromeVisible(!inlineChromeVisible);
                }

                @Override
                public void onDoubleTapPlayPause() {
                    if (closed || inSystemPip || inlineScreenLocked) return;
                    togglePlayPause();
                }

                @Override
                public void onDoubleTapFullscreen() {
                    if (closed || inSystemPip || inlineScreenLocked) return;
                    expandToFullscreen();
                }

                @Override
                public void onDoubleTapSeek(int stepMs, int accumulatedMs) {
                    if (closed
                            || inSystemPip
                            || inlineScreenLocked
                            || player == null
                            || !prepared) {
                        return;
                    }
                    int dur = effectiveDurationMs();
                    if (dur <= 0) return;
                    int cur =
                            pendingDoubleTapSeekTargetMs >= 0
                                    ? pendingDoubleTapSeekTargetMs
                                    : Math.max(0, player.getCurrentPosition());
                    int next = Math.max(0, Math.min(dur, cur + stepMs));
                    pendingDoubleTapSeekTargetMs = next;
                    seekBar.setMax(dur);
                    seekBar.setProgress(next);
                    updateInlineTimeLabels(next, dur);
                    a.ui.removeCallbacks(commitDoubleTapSeekTask);
                    a.ui.postDelayed(commitDoubleTapSeekTask, 150L);
                    int absSec = Math.abs(accumulatedMs) / 1000;
                    showBriefHud((accumulatedMs >= 0 ? "快进 +" : "快退 -") + absSec + " 秒");
                }

                @Override
                public void onMultiTapSeekEnd() {
                    flushPendingDoubleTapSeek();
                    a.ui.removeCallbacks(hideHudTask);
                    a.ui.postDelayed(hideHudTask, 600L);
                    if (inlineChromeVisible) {
                        scheduleInlineChromeAutoHide();
                    }
                }

                @Override
                public void onSeekBegin(float downX, float downY) {
                    flushPendingDoubleTapSeek();
                    requestParentNoIntercept();
                    if (player != null && prepared) {
                        startPositionMs = Math.max(0, player.getCurrentPosition());
                        durationMs = effectiveDurationMs();
                        targetSeekMs = startPositionMs;
                        userSeeking = true;
                        cancelInlineChromeAutoHide();
                        if (!inlineChromeVisible) {
                            setInlineChromeVisible(true);
                        }
                    }
                }

                @Override
                public void onSeekMove(float dx, float stepDx, float rawX, long nowMs) {
                    if (player == null || !prepared || durationMs <= 0) return;
                    requestParentNoIntercept();
                    int width = stageWidth();
                    long dtMs = Math.max(1L, nowMs - lastMoveTimeMs);
                    lastMoveTimeMs = nowMs;
                    float vx = (stepDx * 1000f) / dtMs;
                    if (velocityTracker != null) {
                        velocityTracker.computeCurrentVelocity(1000);
                        float trackedVx = velocityTracker.getXVelocity();
                        if (Math.abs(trackedVx) > 10f) vx = trackedVx;
                    }
                    float speedMul = SeekGesture.linearSeekSpeedMultiplier(vx, width);
                    targetSeekMs =
                            SeekGesture.stepLinearSeekTarget(
                                    targetSeekMs, durationMs, stepDx, vx, width);
                    seekBar.setMax(durationMs);
                    seekBar.setProgress(targetSeekMs);
                    updateInlineTimeLabels(targetSeekMs, durationMs);
                    String speedText = String.format(Locale.US, "%.1f×", speedMul);
                    showScrubHud(
                            (dx >= 0 ? "快进至 " : "快退至 ")
                                    + PlaybackController.formatTime(targetSeekMs)
                                    + " / "
                                    + PlaybackController.formatTime(durationMs)
                                    + " · "
                                    + speedText,
                            targetSeekMs / (float) durationMs);
                }

                @Override
                public void onSeekCommit() {
                    userSeeking = false;
                    if (player != null && prepared && durationMs > 0) {
                        lastKnownPosMs = targetSeekMs;
                        seekBar.setMax(durationMs);
                        seekBar.setProgress(targetSeekMs);
                        updateInlineTimeLabels(targetSeekMs, durationMs);
                        player.seekToFast(targetSeekMs);
                    }
                    hideHud();
                    scheduleInlineChromeAutoHide();
                }

                @Override
                public void onSeekCancel() {
                    userSeeking = false;
                    hideHud();
                    scheduleInlineChromeAutoHide();
                }

                @Override
                public void onBrightnessBegin() {
                    requestParentNoIntercept();
                }

                @Override
                public void onBrightnessMove(float dy) {
                    requestParentNoIntercept();
                    if (a.mobilePrefs().getBoolean(Prefs.SWIPE_SWAP_LR, false)) {
                        adjustInlineVolume(dy);
                    } else {
                        adjustInlineBrightness(dy);
                    }
                }

                @Override
                public void onVolumeBegin() {
                    requestParentNoIntercept();
                }

                @Override
                public void onVolumeMove(float dy) {
                    requestParentNoIntercept();
                    if (a.mobilePrefs().getBoolean(Prefs.SWIPE_SWAP_LR, false)) {
                        adjustInlineBrightness(dy);
                    } else {
                        adjustInlineVolume(dy);
                    }
                }

                @Override
                public void onVerticalDragEnd() {
                    a.ui.removeCallbacks(hideHudTask);
                    a.ui.postDelayed(hideHudTask, 450L);
                }

                @Override
                public void onSpeedBoostStart(float speed, int detentIndex) {
                    requestParentNoIntercept();
                    applySpeedSafely(speed);
                    tickHaptic();
                    hideHud();
                    speedCapsule.bringToFront();
                    speedCapsule.showBoosting(speed, detentIndex, false);
                }

                @Override
                public void onSpeedBoostChanged(float speed, int detentIndex) {
                    requestParentNoIntercept();
                    applySpeedSafely(speed);
                    tickHaptic();
                    boolean lockReady =
                            fsm.getState() == PlayerGestureStateMachine.State.SPEED_LOCK_READY;
                    speedCapsule.showBoosting(speed, detentIndex, lockReady);
                }

                @Override
                public void onSpeedLockReadyChanged(boolean lockReady, float speed) {
                    tickHaptic();
                    speedCapsule.showBoosting(speed, fsm.getCurrentDetentIndex(), lockReady);
                }

                @Override
                public void onSpeedLocked(float lockedSpeed) {
                    tickHaptic();
                    speedCapsule.bringToFront();
                    speedCapsule.showLocked(
                            lockedSpeed,
                            () -> {
                                fsm.unlockLockedSpeed(SystemClock.uptimeMillis());
                                scheduleNextTick();
                            });
                }

                @Override
                public void onSpeedBoostEnd(float restoredSpeed, boolean cancelled) {
                    applySpeedSafely(restoredSpeed > 0f ? restoredSpeed : 1.0f);
                    speedCapsule.hide();
                }

                @Override
                public void onSpeedUnlocked(float restoredSpeed) {
                    speedCapsule.hide();
                    float target = restoredSpeed > 0f ? restoredSpeed : 1.0f;
                    applySpeedSafely(target);
                    if (!closed) {
                        showBriefHud("已恢复 " + SpeedLockCapsule.formatSpeed(target) + " 播放");
                    }
                }
            };
        }

        private boolean isTouchInsideChild(
                View child, float localX, float localY, int areaLeft, int areaTop) {
            if (child == null || !child.isShown()) return false;
            if (!child.getGlobalVisibleRect(hitRect)) return false;
            return TouchPlayerGesture.isLocalTouchInsideWindowRect(
                    localX,
                    localY,
                    areaLeft,
                    areaTop,
                    hitRect.left,
                    hitRect.top,
                    hitRect.right,
                    hitRect.bottom);
        }

        private boolean isStartedInsideInlineControls(float localX, float localY) {
            int areaLeft = 0;
            int areaTop = 0;
            if (videoArea.getGlobalVisibleRect(areaRect)) {
                areaLeft = areaRect.left;
                areaTop = areaRect.top;
            }
            if (speedCapsule.getVisibility() == View.VISIBLE
                    && speedCapsule.isClickable()
                    && isTouchInsideChild(speedCapsule, localX, localY, areaLeft, areaTop)) {
                return true;
            }
            if (loadingCardShown
                    && isTouchInsideChild(loadingCard, localX, localY, areaLeft, areaTop)) {
                return true;
            }
            if (centerPlayShown
                    && isTouchInsideChild(centerOrbRow, localX, localY, areaLeft, areaTop)) {
                return true;
            }
            if (!inlineChromeVisible) return false;
            return isTouchInsideChild(inlineTopBar, localX, localY, areaLeft, areaTop)
                    || isTouchInsideChild(inlineBottomBar, localX, localY, areaLeft, areaTop)
                    || isTouchInsideChild(inlineLockBtn, localX, localY, areaLeft, areaTop);
        }

        private PlayerGestureStateMachine.Env buildEnv(
                float localX, float localY, boolean downEvent) {
            PlayerGestureStateMachine.Env env = new PlayerGestureStateMachine.Env();
            env.density = a.getResources().getDisplayMetrics().density;
            env.screenWidthPx = stageWidth();
            env.screenHeightPx = Math.max(1, videoArea.getHeight());
            // Keep edge guards minimal inside inline 16:9 card so full width/height is usable.
            env.systemGestureInsetLeftPx = a.dp(8);
            env.systemGestureInsetRightPx = a.dp(8);
            env.systemInsetTopPx = a.dp(4);
            env.systemInsetBottomPx = a.dp(4);
            env.screenLocked = inlineScreenLocked;
            env.miniOrPip = inSystemPip;
            env.liveStream = site != null && "live".equals(site.key);
            env.prepared = prepared;
            boolean nowPlaying = false;
            if (player != null && prepared) {
                try {
                    nowPlaying =
                            player.isPlaying()
                                    || (!userPaused
                                            && !pausedForBackground
                                            && !completed
                                            && !playbackErrored);
                } catch (Throwable ignored) {
                }
            }
            env.playing = nowPlaying;
            env.durationMs = effectiveDurationMs();
            env.controlsVisible = inlineChromeVisible;
            env.startedInsideControls = downEvent && isStartedInsideInlineControls(localX, localY);
            env.userNormalSpeed = a.prefs != null ? a.prefs.getFloat(Prefs.PLAY_SPEED, 1.0f) : 1.0f;
            return env;
        }

        private void recycleVelocity() {
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            if (closed || inSystemPip || inlineScreenLocked) {
                return false;
            }
            long nowMs = SystemClock.uptimeMillis();
            int action = event.getActionMasked();
            int pointerCount = event.getPointerCount();
            int pointerId = event.getPointerId(0);
            float localX = event.getX();
            float localY = event.getY();

            if (action == MotionEvent.ACTION_POINTER_DOWN || pointerCount > 1) {
                cancel(PlayerGestureStateMachine.InterruptReason.MULTI_TOUCH);
                return true;
            }

            if (action == MotionEvent.ACTION_DOWN) {
                refreshConfig();
                fsm.setScreenLocked(inlineScreenLocked, nowMs);
                lastMoveTimeMs = nowMs;
                if (velocityTracker == null) {
                    velocityTracker = VelocityTracker.obtain();
                } else {
                    velocityTracker.clear();
                }
                velocityTracker.addMovement(event);
                if (player != null && prepared) {
                    startPositionMs = Math.max(0, player.getCurrentPosition());
                    durationMs = effectiveDurationMs();
                    targetSeekMs = startPositionMs;
                }
                WindowManager.LayoutParams attrs = a.getWindow().getAttributes();
                startBrightness =
                        attrs.screenBrightness >= 0f && attrs.screenBrightness <= 1f
                                ? attrs.screenBrightness
                                : 0.5f;
                AudioManager audio = (AudioManager) a.getSystemService(Context.AUDIO_SERVICE);
                if (audio != null) {
                    int max = Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                    int cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
                    startVolume = cur / (float) max;
                }
                PlayerGestureStateMachine.Env env = buildEnv(localX, localY, true);
                boolean accepted =
                        fsm.onPointerDown(pointerId, pointerCount, localX, localY, nowMs, env);
                if (accepted) {
                    requestParentNoIntercept();
                }
                scheduleNextTick();
                return accepted;
            }

            if (action == MotionEvent.ACTION_MOVE) {
                if (velocityTracker != null) velocityTracker.addMovement(event);
                fsm.onPointerMove(
                        pointerId,
                        pointerCount,
                        localX,
                        localY,
                        nowMs,
                        buildEnv(localX, localY, false));
                scheduleNextTick();
                return true;
            }

            if (action == MotionEvent.ACTION_UP) {
                fsm.onPointerUp(pointerId, localX, localY, nowMs, buildEnv(localX, localY, false));
                recycleVelocity();
                scheduleNextTick();
                return true;
            }

            if (action == MotionEvent.ACTION_CANCEL) {
                cancel(PlayerGestureStateMachine.InterruptReason.ACTION_CANCEL);
                return true;
            }
            return true;
        }
    }
}
