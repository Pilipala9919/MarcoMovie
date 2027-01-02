package com.pilipala.marcomovie;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.WeakHashMap;

/**
 * Global in-app floating mini-player ({@code DecorView}-hosted {@code 16:9} / {@code 9:16} {@link
 * VideoOutput} card) allowing uninterrupted video playback while browsing Home, Search, Detail,
 * Settings, and Offline Downloads.
 *
 * <p>Preserves {@link VideoOutput.RetainedSurface} across fullscreen ↔ mini-window transitions so
 * {@link MpvPlayer} and Media3 decoders never flush or re-buffer, and enforces {@code R3}
 * background-pause and {@code R4} single-engine invariants.
 */
final class MobileFloatingMiniPlayer {
    static final String OVERLAY_TAG = "mobile-floating-mini-overlay";
    static final String CARD_TAG = "mobile-floating-mini-card";

    private static final long HUD_AUTO_HIDE_MS = 3200L;
    private static final long HISTORY_SAVE_INTERVAL_MS = 10_000L;

    private static final WeakHashMap<MainActivity, MobileFloatingMiniPlayer> ACTIVE =
            new WeakHashMap<>();

    static {
        MobileLivePage.autoPreviewSuppressionCheck = MobileFloatingMiniPlayer::isActive;
    }

    static MobileFloatingMiniPlayer getActive(MainActivity a) {
        if (a == null) return null;
        MobileFloatingMiniPlayer cur = ACTIVE.get(a);
        return (cur != null && !cur.closed) ? cur : null;
    }

    static boolean isActive(MainActivity a) {
        return getActive(a) != null;
    }

    static boolean isPlaying(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        return cur != null && cur.isCurrentlyPlaying();
    }

    static boolean isActiveForPip(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        return cur != null && cur.canEnterSystemPip();
    }

    static android.util.Rational activePipAspectRatio(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        return cur != null ? cur.resolveAspectRatio() : null;
    }

    static android.graphics.Rect activeCardScreenRect(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        return cur != null ? cur.getCardScreenRect() : null;
    }

    static boolean expandToOrigin(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        if (cur == null) return false;
        cur.expandToOrigin();
        return true;
    }

    static String activeCloudLeaseId(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        return cur != null ? cur.cloudLeaseId : "";
    }

    static String activeBlurayLeaseId(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        return cur != null ? cur.blurayLeaseId : "";
    }

    static String activeSiteKey(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        return (cur != null && cur.site != null && cur.site.key != null) ? cur.site.key : "";
    }

    static void onActivityStop(MainActivity a, boolean keepBgPlay) {
        MobileFloatingMiniPlayer cur = getActive(a);
        if (cur != null) cur.handleActivityStop(keepBgPlay);
    }

    static void onSystemPipDismissed(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        if (cur != null) cur.handleSystemPipDismissed();
    }

    static void onActivityStart(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        if (cur != null) cur.handleActivityStart();
    }

    static void flushHistory(MainActivity a) {
        MobileFloatingMiniPlayer cur = getActive(a);
        if (cur != null) cur.saveHistoryProgress(true);
    }

    static void setSystemPipMode(MainActivity a, boolean inPip) {
        MobileFloatingMiniPlayer cur = getActive(a);
        if (cur != null) cur.applySystemPipMode(inPip);
    }

    static void closeIfActive(MainActivity a, boolean flushBookmark) {
        MobileFloatingMiniPlayer cur = getActive(a);
        if (cur != null) {
            cur.close(flushBookmark, false);
        }
    }

    static MobileFloatingMiniPlayer show(
            MainActivity a, PlaybackController.LivePlayerHandoff handoff) {
        if (a == null
                || a.isFinishing()
                || (Build.VERSION.SDK_INT >= 17 && a.isDestroyed())
                || handoff == null
                || handoff.player == null) {
            if (handoff != null) {
                try {
                    if (handoff.player != null) handoff.player.release();
                } catch (Throwable ignored) {
                }
                if (handoff.retainedSurface != null) {
                    handoff.retainedSurface.releaseIfUnconsumed();
                }
                PersonalNetdiskBrowser.releaseLeaseById(handoff.cloudLeaseId);
                if (a != null && a.player == null && a.inlinePlayer == null) {
                    BlurayIsoProxy.releaseInactiveLeases(a, "");
                }
            }
            return null;
        }
        MobileLivePage.onPageExit();
        closeIfActive(a, true);
        MobileFloatingMiniPlayer instance = new MobileFloatingMiniPlayer(a, handoff);
        ACTIVE.put(a, instance);
        instance.mount();
        a.syncAutoPip();
        return instance.closed ? null : instance;
    }

    private final MainActivity a;
    private MoviePlayer player;
    private final Cms.Site site;
    private final Cms.Video video;
    private final Cms.Line activeLine;
    private final Cms.Episode rawEpisode;
    private final Cms.Episode resolvedEpisode;
    private final PlaybackController.EnginePlan enginePlan;
    private final String cloudLeaseId;
    private final String blurayLeaseId;
    private final boolean hasDetailOrigin;
    private final WatchHistory.Entry baseBookmark;
    private final String activeTmdbKey;
    private final String activeDoubanId;
    private final String activeMediaYear;

    private int videoWidth;
    private int videoHeight;
    private final boolean hdrVideo;
    private boolean closed;
    private boolean userPaused;
    private boolean pausedForBackground;
    private boolean inSystemPip;
    private boolean hudVisible;
    private boolean completed;
    private boolean playbackErrored;
    private int lastKnownPosMs;
    private long lastHistorySaveMs;

    private FrameLayout overlayHost;
    private FrameLayout cardView;
    private VideoOutput videoOutput;
    private Surface renderSurface;
    private FrameLayout hudLayer;
    private MobileIcons.IconView playPauseIcon;
    private View progressFill;
    private View progressTrack;

    private int cardWidthPx;
    private int cardHeightPx;
    private int savedCardLeftPx = -1;
    private int savedCardTopPx = -1;
    private int prePipCardLeftPx = -1;
    private int prePipCardTopPx = -1;
    private int prePipHostW;
    private int prePipHostH;
    private boolean awaitingPostPipRelayout;
    private int pipExitHostW;
    private int pipExitHostH;

    private final Runnable hideHudRunnable = () -> setHudVisible(false);
    private final Runnable postPipRelayoutFallback =
            new Runnable() {
                @Override
                public void run() {
                    if (closed || inSystemPip || !awaitingPostPipRelayout || cardView == null) {
                        return;
                    }
                    awaitingPostPipRelayout = false;
                    computeCardDimensions();
                    applyClampedCardPosition(prePipCardLeftPx, prePipCardTopPx, true);
                    applyMiniAspect();
                    if (userPaused || completed || playbackErrored) {
                        setHudVisible(true);
                    }
                    a.syncAutoPip();
                }
            };
    private final Runnable progressTicker =
            new Runnable() {
                @Override
                public void run() {
                    if (closed || a.isFinishing()) return;
                    updateProgressUiAndCheckpoint();
                    if (!closed) {
                        boolean activelyRunning =
                                !userPaused
                                        && !pausedForBackground
                                        && !completed
                                        && !playbackErrored;
                        if (activelyRunning) {
                            a.ui.postDelayed(this, 500L);
                        } else {
                            syncPlayIcon(false);
                            syncKeepScreenOn(false);
                            a.syncAutoPip();
                        }
                    }
                }
            };

    private MobileFloatingMiniPlayer(
            MainActivity activity, PlaybackController.LivePlayerHandoff handoff) {
        this.a = activity;
        this.player = handoff.player;
        this.site = handoff.site;
        this.video = handoff.video;
        this.activeLine = handoff.line;
        this.rawEpisode = handoff.rawEpisode;
        this.resolvedEpisode = handoff.resolvedEpisode;
        this.enginePlan = handoff.enginePlan;
        this.videoWidth = handoff.videoWidth;
        this.videoHeight = handoff.videoHeight;
        this.hdrVideo = handoff.hdrVideo;
        this.cloudLeaseId = handoff.cloudLeaseId == null ? "" : handoff.cloudLeaseId;
        this.blurayLeaseId =
                (handoff.resolvedEpisode != null && handoff.resolvedEpisode.media != null)
                        ? handoff.resolvedEpisode.media.optString("_blurayLeaseId", "")
                        : "";
        this.hasDetailOrigin =
                handoff.hasDetailOrigin
                        && this.site != null
                        && !"live".equals(this.site.key)
                        && !"download".equals(this.site.key)
                        && !"cast".equals(this.site.key)
                        && !PersonalNetdiskLibrary.isPersonalCloudSiteKey(this.site.key)
                        && this.video != null
                        && !PersonalNetdiskLibrary.isPersonalCloudPlayId(this.video.id)
                        && this.activeLine != null
                        && this.rawEpisode != null;
        this.userPaused = !handoff.playing;
        this.hudVisible = this.userPaused;

        try {
            this.lastKnownPosMs = Math.max(0, handoff.player.getCurrentPosition());
        } catch (Throwable ignored) {
        }

        WatchHistory.Entry saved = null;
        if (!a.privateMode
                && site != null
                && !"live".equals(site.key)
                && video != null
                && activeLine != null
                && rawEpisode != null) {
            saved = PlaybackController.lookupSavedBookmark(a, site, video, activeLine, rawEpisode);
        }
        this.baseBookmark = saved != null ? WatchHistory.cloneEntry(saved) : null;
        int tmdbId =
                resolvedEpisode != null && resolvedEpisode.media != null
                        ? resolvedEpisode.media.optInt("_tmdbId", 0)
                        : 0;
        boolean isTv =
                resolvedEpisode == null
                        || resolvedEpisode.media == null
                        || resolvedEpisode.media.optBoolean("_isTv", true);
        String tk =
                site != null && video != null
                        ? MobileDetailScreen.activeTmdbKeyForVideo(site, video)
                        : "";
        if (tk.isEmpty() && site != null && video != null) {
            tk = CrossSourceHistoryMerger.resolveTmdbKey(a, site, video, tmdbId, isTv);
        }
        this.activeTmdbKey = tk;
        this.activeDoubanId =
                (site != null && video != null)
                        ? CrossSourceHistoryMerger.resolveDoubanId(
                                a,
                                site,
                                video,
                                MobileDetailScreen.activeDoubanIdForVideo(site, video))
                        : "";
        String yr =
                (site != null && video != null)
                        ? MobileDetailScreen.activeMediaYearForVideo(site, video)
                        : "";
        if (yr.isEmpty() && video != null) {
            yr = WatchHistory.sanitizeMediaYear(video.year);
        }
        this.activeMediaYear = yr;

        buildViews(handoff.retainedSurface, handoff.playing);
    }

    private void computeCardDimensions() {
        float density =
                a.getResources() != null && a.getResources().getDisplayMetrics() != null
                        ? Math.max(1f, a.getResources().getDisplayMetrics().density)
                        : 2.5f;
        int winW = Math.max(a.dp(320), a.windowWidth());
        int winH = Math.max(a.dp(480), a.windowHeight());
        float smallestDp = Math.min(winW, winH) / density;
        boolean tablet = smallestDp >= 600f;
        boolean portraitVideo = videoWidth > 0 && videoHeight > videoWidth * 1.12f;
        if (portraitVideo) {
            cardWidthPx = a.dp(tablet ? 164 : 134);
            cardHeightPx = Math.round(cardWidthPx * 16f / 10f);
        } else {
            cardWidthPx = a.dp(tablet ? 268 : 212);
            cardHeightPx = Math.round(cardWidthPx * 9f / 16f);
        }
    }

    private void buildViews(
            final VideoOutput.RetainedSurface retainedSurface, final boolean startPlaying) {
        final MobileTheme.Palette p = MobileTheme.of(a);
        computeCardDimensions();

        overlayHost =
                new FrameLayout(a) {
                    @Override
                    public boolean onInterceptTouchEvent(MotionEvent ev) {
                        return false;
                    }
                };
        overlayHost.setTag(OVERLAY_TAG);
        overlayHost.setClickable(false);
        overlayHost.setFocusable(false);
        overlayHost.setClipChildren(false);
        overlayHost.setClipToPadding(false);
        UiCompat.setElevation(overlayHost, a.dp(44f));

        cardView = new FrameLayout(a);
        cardView.setTag(CARD_TAG);
        cardView.setBackground(buildMiniCardBackground());
        if (Build.VERSION.SDK_INT >= 21) {
            cardView.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
            UiCompat.setClipToOutline(cardView, true);
        }
        UiCompat.setElevation(cardView, a.dp(12f));

        if (player instanceof MpvPlayer) {
            ((MpvPlayer) player).armSurfaceReattachOnResize();
        }
        boolean hasAdoptable = retainedSurface != null && retainedSurface.isReadyForAdoption();
        videoOutput = new VideoOutput(a, true, hasAdoptable ? retainedSurface : null);
        if (retainedSurface != null && !retainedSurface.isConsumed()) {
            try {
                player.setSurface(null);
            } catch (Throwable ignored) {
            }
            retainedSurface.releaseIfUnconsumed();
        }
        videoOutput.listen(
                new VideoOutput.Listener() {
                    @Override
                    public void available(Surface surface) {
                        renderSurface = surface;
                        if (closed || player == null) return;
                        try {
                            player.setSurface(surface);
                        } catch (Throwable ignored) {
                        }
                        if (videoOutput.getWidth() > 0 && videoOutput.getHeight() > 0) {
                            try {
                                player.setSurfaceSize(
                                        videoOutput.getWidth(), videoOutput.getHeight());
                            } catch (Throwable ignored) {
                            }
                        }
                        applyMiniAspect();
                    }

                    @Override
                    public void resized(int width, int height) {
                        if (!closed && player != null && width > 0 && height > 0) {
                            try {
                                player.setSurfaceSize(width, height);
                            } catch (Throwable ignored) {
                            }
                        }
                    }

                    @Override
                    public void framePresented() {
                        if (!closed && player != null) {
                            player.onSurfaceFramePresented();
                        }
                    }

                    @Override
                    public void visibilityChanged(boolean visible) {
                        if (!closed && player != null) {
                            player.onSurfaceVisibilityChanged(visible);
                        }
                    }

                    @Override
                    public void destroyed() {
                        renderSurface = null;
                        if (!closed && player != null) {
                            try {
                                player.setSurface(null);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });
        cardView.addView(videoOutput, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        cardView.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    if (closed) return;
                    if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                        applyMiniAspect();
                    }
                });

        // Clean, borderless-feel HUD layer (hidden while playing, revealed on single tap)
        hudLayer = new FrameLayout(a);

        LinearLayout topBar = a.row();
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(a.dp(6), a.dp(5), a.dp(6), a.dp(5));
        topBar.setBackground(
                new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[] {0x7A000000, 0x00000000}));

        FrameLayout expandBtn = new FrameLayout(a);
        expandBtn.setTag("floating-mini-expand");
        expandBtn.setContentDescription(hasDetailOrigin ? "返回播放页" : "返回全屏播放");
        expandBtn.setBackground(a.bg(0x52000000, 999));
        MobileIcons.IconView expIc =
                MobileIcons.create(a, MobileIcons.IC_FULLSCREEN, 13f, Color.WHITE);
        expandBtn.addView(expIc, new FrameLayout.LayoutParams(a.dp(13), a.dp(13), Gravity.CENTER));
        MobileMotion.bindPress(expandBtn, 0.90f);
        expandBtn.setOnClickListener(v -> expandToOrigin());
        topBar.addView(expandBtn, new LinearLayout.LayoutParams(a.dp(26), a.dp(26)));

        if (cardWidthPx >= a.dp(240)) {
            String displayTitle = buildDisplayTitle();
            TextView titleTv = a.text(displayTitle, 11f, Color.WHITE);
            titleTv.setTypeface(null, Typeface.BOLD);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleTv.setPadding(a.dp(6), 0, a.dp(6), 0);
            titleTv.setShadowLayer(a.dp(2), 0, a.dp(1), 0x88000000);
            topBar.addView(titleTv, new LinearLayout.LayoutParams(0, -2, 1f));
        } else {
            topBar.addView(new View(a), new LinearLayout.LayoutParams(0, 1, 1f));
        }

        FrameLayout closeBtn = new FrameLayout(a);
        closeBtn.setTag("floating-mini-close");
        closeBtn.setContentDescription("关闭悬浮小窗");
        closeBtn.setBackground(a.bg(0x52000000, 999));
        MobileIcons.IconView closeIc =
                MobileIcons.create(a, MobileIcons.IC_CLOSE, 12f, Color.WHITE);
        closeBtn.addView(closeIc, new FrameLayout.LayoutParams(a.dp(12), a.dp(12), Gravity.CENTER));
        MobileMotion.bindPress(closeBtn, 0.90f);
        closeBtn.setOnClickListener(v -> close(true, true));
        topBar.addView(closeBtn, new LinearLayout.LayoutParams(a.dp(26), a.dp(26)));

        hudLayer.addView(topBar, new FrameLayout.LayoutParams(-1, a.dp(36), Gravity.TOP));

        FrameLayout centerPlayBtn = new FrameLayout(a);
        centerPlayBtn.setTag("floating-mini-play-pause");
        centerPlayBtn.setContentDescription("播放或暂停");
        GradientDrawable playBg = a.bg(0x66000000, 999);
        playBg.setStroke(MobileTheme.hairlinePx(a), 0x28FFFFFF);
        centerPlayBtn.setBackground(playBg);
        playPauseIcon =
                MobileIcons.create(
                        a,
                        startPlaying ? MobileIcons.IC_PAUSE : MobileIcons.IC_PLAY,
                        16f,
                        Color.WHITE);
        playPauseIcon.setFilled(true);
        centerPlayBtn.addView(
                playPauseIcon, new FrameLayout.LayoutParams(a.dp(16), a.dp(16), Gravity.CENTER));
        MobileMotion.bindPress(centerPlayBtn, 0.90f);
        centerPlayBtn.setOnClickListener(v -> togglePlayPause());
        hudLayer.addView(
                centerPlayBtn, new FrameLayout.LayoutParams(a.dp(34), a.dp(34), Gravity.CENTER));

        cardView.addView(hudLayer, new FrameLayout.LayoutParams(-1, -1));

        // Ultra-slim 2dp bottom progress bar
        progressTrack = new FrameLayout(a);
        progressTrack.setBackgroundColor(0x24FFFFFF);
        progressFill = new View(a);
        progressFill.setBackgroundColor(p.accent);
        ((FrameLayout) progressTrack)
                .addView(progressFill, new FrameLayout.LayoutParams(0, -1, Gravity.START));
        if (isLiveStream()) {
            progressTrack.setVisibility(View.GONE);
        }
        cardView.addView(progressTrack, new FrameLayout.LayoutParams(-1, a.dp(2f), Gravity.BOTTOM));

        bindDragAndTapGestures();
        bindPlayerListeners();
        applyMiniAspect();

        if (startPlaying) {
            try {
                if (!player.isPlaying()) player.start();
            } catch (Throwable ignored) {
            }
            syncKeepScreenOn(true);
            syncPlayIcon(true);
        } else {
            syncKeepScreenOn(false);
            syncPlayIcon(false);
        }
    }

    private String buildDisplayTitle() {
        String vTitle = video != null && video.title != null ? video.title.trim() : "";
        String epTitle =
                rawEpisode != null && rawEpisode.name != null
                        ? rawEpisode.name.trim()
                        : (resolvedEpisode != null && resolvedEpisode.name != null
                                ? resolvedEpisode.name.trim()
                                : "");
        if (vTitle.isEmpty()) return epTitle.isEmpty() ? "小窗播放中" : epTitle;
        if (epTitle.isEmpty() || vTitle.equals(epTitle) || "正片".equals(epTitle)) return vTitle;
        return vTitle + " · " + epTitle;
    }

    private boolean isLiveStream() {
        if (site != null && "live".equals(site.key)) return true;
        return resolvedEpisode != null
                && resolvedEpisode.media != null
                && resolvedEpisode.media.optBoolean("live", false);
    }

    private void applyMiniAspect() {
        if (closed || cardView == null || videoOutput == null) return;
        int stageW =
                inSystemPip
                        ? (cardView.getWidth() > 0 ? cardView.getWidth() : a.windowWidth())
                        : (cardView.getWidth() > 0 ? cardView.getWidth() : cardWidthPx);
        int stageH =
                inSystemPip
                        ? (cardView.getHeight() > 0 ? cardView.getHeight() : a.windowHeight())
                        : (cardView.getHeight() > 0 ? cardView.getHeight() : cardHeightPx);
        boolean isMpv = player instanceof MpvPlayer;
        if (stageW <= 0 || stageH <= 0) {
            if (isMpv && player != null) {
                try {
                    player.setAspectMode(VideoAspectPolicy.MODE_FIT);
                } catch (Throwable ignored) {
                }
            }
            return;
        }
        VideoAspectPolicy.LayoutPlan plan =
                VideoAspectPolicy.compute(
                        stageW,
                        stageH,
                        videoWidth,
                        videoHeight,
                        VideoAspectPolicy.MODE_FIT,
                        isMpv,
                        videoOutput.usesSurfaceView());
        if (plan == null) return;
        if (player != null) {
            try {
                player.setAspectMode(plan.playerAspectMode);
            } catch (Throwable ignored) {
            }
        }
        videoOutput.setCropScale(plan.textureScaleX, plan.textureScaleY);
        ViewGroup.LayoutParams curLp = videoOutput.getLayoutParams();
        if (!(curLp instanceof FrameLayout.LayoutParams)
                || curLp.width != plan.viewWidth
                || curLp.height != plan.viewHeight
                || ((FrameLayout.LayoutParams) curLp).gravity != Gravity.CENTER) {
            videoOutput.setLayoutParams(
                    new FrameLayout.LayoutParams(plan.viewWidth, plan.viewHeight, Gravity.CENTER));
        }
    }

    private void bindPlayerListeners() {
        if (player == null) return;
        try {
            player.setRepeatOne(
                    a != null && a.prefs != null && a.prefs.getInt(Prefs.REPEAT_MODE, 0) == 1);
        } catch (Throwable ignored) {
        }
        player.setOnVideoSizeChangedListener(
                (mp, w, h) -> {
                    if (closed || w <= 0 || h <= 0) return;
                    boolean prevPortrait = videoWidth > 0 && videoHeight > videoWidth * 1.12f;
                    videoWidth = w;
                    videoHeight = h;
                    boolean nextPortrait = w > 0 && h > w * 1.12f;
                    if (prevPortrait != nextPortrait && !inSystemPip && cardView != null) {
                        computeCardDimensions();
                        applyClampedCardPosition(savedCardLeftPx, savedCardTopPx, true);
                    } else {
                        applyMiniAspect();
                    }
                    a.syncAutoPip();
                });
        player.setOnCompletionListener(
                mp -> {
                    if (closed || player != mp || playbackErrored) return;
                    PlaybackController.finishCloudTransfer(a, resolvedEpisode, player);
                    completed = true;
                    saveHistoryProgress(true);
                    syncPlayIcon(false);
                    syncKeepScreenOn(false);
                    setHudVisible(true);
                    a.syncAutoPip();
                });
        player.setOnErrorListener(
                (mp, what, extra) -> {
                    if (closed) return true;
                    playbackErrored = true;
                    try {
                        mp.pause();
                    } catch (Throwable ignored) {
                    }
                    syncPlayIcon(false);
                    syncKeepScreenOn(false);
                    setHudVisible(true);
                    a.syncAutoPip();
                    a.toast("小窗播放中断，点击放大可重试或切换线路");
                    return true;
                });
    }

    private void bindDragAndTapGestures() {
        final int touchSlop = Math.max(a.dp(6), ViewConfiguration.get(a).getScaledTouchSlop());
        final GestureDetector detector =
                new GestureDetector(
                        a,
                        new GestureDetector.SimpleOnGestureListener() {
                            @Override
                            public boolean onSingleTapConfirmed(MotionEvent e) {
                                if (closed || inSystemPip) return false;
                                setHudVisible(!hudVisible);
                                return true;
                            }

                            @Override
                            public boolean onDoubleTap(MotionEvent e) {
                                if (closed || inSystemPip) return false;
                                expandToOrigin();
                                return true;
                            }
                        });

        final float[] downRawX = {0f};
        final float[] downRawY = {0f};
        final int[] startLeft = {0};
        final int[] startTop = {0};
        final boolean[] dragging = {false};

        cardView.setOnTouchListener(
                (v, event) -> {
                    if (inSystemPip || closed || cardView == null) return false;
                    detector.onTouchEvent(event);
                    // onDoubleTap() runs synchronously on the 2nd ACTION_DOWN and closes/nulls
                    // cardView.
                    if (inSystemPip || closed || cardView == null) return true;
                    int action = event.getActionMasked();
                    if (action == MotionEvent.ACTION_DOWN) {
                        cardView.animate().cancel();
                        downRawX[0] = event.getRawX();
                        downRawY[0] = event.getRawY();
                        FrameLayout.LayoutParams lp =
                                (FrameLayout.LayoutParams) cardView.getLayoutParams();
                        startLeft[0] = lp != null ? lp.leftMargin : savedCardLeftPx;
                        startTop[0] = lp != null ? lp.topMargin : savedCardTopPx;
                        dragging[0] = false;
                        return true;
                    } else if (action == MotionEvent.ACTION_MOVE) {
                        float dx = event.getRawX() - downRawX[0];
                        float dy = event.getRawY() - downRawY[0];
                        if (!dragging[0] && Math.hypot(dx, dy) > touchSlop) {
                            dragging[0] = true;
                            a.ui.removeCallbacks(hideHudRunnable);
                        }
                        if (dragging[0]) {
                            int nextL = Math.round(startLeft[0] + dx);
                            int nextT = Math.round(startTop[0] + dy);
                            applyClampedCardPosition(nextL, nextT, false);
                        }
                        return true;
                    } else if (action == MotionEvent.ACTION_UP
                            || action == MotionEvent.ACTION_CANCEL) {
                        if (dragging[0]) {
                            dragging[0] = false;
                            snapCardToNearestHorizontalEdge();
                            if (hudVisible) scheduleHudHide();
                        }
                        return true;
                    }
                    return false;
                });
    }

    private int[] computeSafeBounds() {
        int hostW =
                overlayHost != null && overlayHost.getWidth() > 0
                        ? overlayHost.getWidth()
                        : Math.max(a.dp(320), a.windowWidth());
        int hostH =
                overlayHost != null && overlayHost.getHeight() > 0
                        ? overlayHost.getHeight()
                        : Math.max(a.dp(480), a.windowHeight());
        int margin = a.dp(12);
        int minLeft = margin;
        int maxLeft = Math.max(minLeft, hostW - cardWidthPx - margin);
        int minTop = Math.max(a.statusBarHeight() + a.dp(8), margin);
        int bottomSafe = a.navigationBarHeight() + a.dp(18);
        int maxTop = Math.max(minTop, hostH - cardHeightPx - bottomSafe);
        return new int[] {minLeft, maxLeft, minTop, maxTop, hostW, hostH};
    }

    private void applyClampedCardPosition(int targetLeft, int targetTop, boolean updateSize) {
        if (cardView == null || inSystemPip) return;
        int[] bounds = computeSafeBounds();
        int minL = bounds[0], maxL = bounds[1], minT = bounds[2], maxT = bounds[3];
        int hostH = bounds[5];
        int defaultLeft = maxL;
        int defaultTop =
                Math.max(
                        minT,
                        Math.min(maxT, hostH - cardHeightPx - a.navigationBarHeight() - a.dp(88)));
        int clampedL = targetLeft < 0 ? defaultLeft : Math.max(minL, Math.min(maxL, targetLeft));
        int clampedT = targetTop < 0 ? defaultTop : Math.max(minT, Math.min(maxT, targetTop));
        savedCardLeftPx = clampedL;
        savedCardTopPx = clampedT;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) cardView.getLayoutParams();
        if (lp == null) {
            lp =
                    new FrameLayout.LayoutParams(
                            cardWidthPx, cardHeightPx, Gravity.TOP | Gravity.LEFT);
        }
        if (updateSize) {
            lp.width = cardWidthPx;
            lp.height = cardHeightPx;
        }
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.leftMargin = clampedL;
        lp.topMargin = clampedT;
        lp.rightMargin = 0;
        lp.bottomMargin = 0;
        cardView.setLayoutParams(lp);
        if (updateSize) {
            applyMiniAspect();
        }
    }

    private void snapCardToNearestHorizontalEdge() {
        if (cardView == null || inSystemPip) return;
        int[] bounds = computeSafeBounds();
        int minL = bounds[0], maxL = bounds[1], minT = bounds[2], maxT = bounds[3];
        int hostW = bounds[4];
        int centerX = savedCardLeftPx + cardWidthPx / 2;
        final int snapLeft = (centerX <= hostW / 2) ? minL : maxL;
        final int snapTop = Math.max(minT, Math.min(maxT, savedCardTopPx));
        if (MobileMotion.isReduced(a) || Math.abs(snapLeft - savedCardLeftPx) <= a.dp(3)) {
            applyClampedCardPosition(snapLeft, snapTop, false);
            a.syncAutoPip();
            return;
        }
        final int deltaX = snapLeft - savedCardLeftPx;
        applyClampedCardPosition(snapLeft, snapTop, false);
        cardView.setTranslationX(-deltaX);
        cardView.animate()
                .translationX(0f)
                .setDuration(180L)
                .setInterpolator(MotionTokens.createDecelerateInterpolator())
                .withEndAction(
                        () -> {
                            if (!closed) a.syncAutoPip();
                        })
                .start();
    }

    private GradientDrawable buildMiniCardBackground() {
        GradientDrawable cardBg = a.bg(0xFF000000, 16);
        cardBg.setStroke(MobileTheme.hairlinePx(a), 0x1EFFFFFF);
        return cardBg;
    }

    private android.graphics.Rect getCardScreenRect() {
        if (closed || cardView == null || cardView.getWidth() <= 0 || cardView.getHeight() <= 0) {
            return null;
        }
        int[] loc = new int[2];
        cardView.getLocationOnScreen(loc);
        return new android.graphics.Rect(
                loc[0], loc[1], loc[0] + cardView.getWidth(), loc[1] + cardView.getHeight());
    }

    private void mount() {
        Window win = a.getWindow();
        if (win == null || !(win.getDecorView() instanceof ViewGroup)) {
            close(false, false);
            return;
        }
        ViewGroup decor = (ViewGroup) win.getDecorView();
        FrameLayout.LayoutParams cardLp =
                new FrameLayout.LayoutParams(cardWidthPx, cardHeightPx, Gravity.TOP | Gravity.LEFT);
        overlayHost.addView(cardView, cardLp);
        decor.addView(overlayHost, new FrameLayout.LayoutParams(-1, -1));
        applyClampedCardPosition(-1, -1, true);
        overlayHost.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    if (closed || inSystemPip || cardView == null) return;
                    int newW = r - l;
                    int newH = b - t;
                    if (awaitingPostPipRelayout) {
                        boolean restoredHostSize =
                                prePipHostW > 0 && prePipHostH > 0
                                        ? (newW >= Math.round(prePipHostW * 0.75f)
                                                || newH >= Math.round(prePipHostH * 0.75f))
                                        : (newW > pipExitHostW || newH > pipExitHostH);
                        if (restoredHostSize) {
                            awaitingPostPipRelayout = false;
                            a.ui.removeCallbacks(postPipRelayoutFallback);
                            computeCardDimensions();
                            applyClampedCardPosition(prePipCardLeftPx, prePipCardTopPx, true);
                            applyMiniAspect();
                            if (userPaused || completed || playbackErrored) {
                                setHudVisible(true);
                            }
                            a.syncAutoPip();
                        }
                        return;
                    }
                    if (newW != (or - ol) || newH != (ob - ot)) {
                        computeCardDimensions();
                        cardView.post(
                                () -> {
                                    if (!closed
                                            && !inSystemPip
                                            && !awaitingPostPipRelayout
                                            && cardView != null) {
                                        applyClampedCardPosition(
                                                savedCardLeftPx, savedCardTopPx, true);
                                        snapCardToNearestHorizontalEdge();
                                    }
                                });
                    }
                });
        if (!MobileMotion.isReduced(a)) {
            cardView.setAlpha(0f);
            cardView.setScaleX(0.90f);
            cardView.setScaleY(0.90f);
            cardView.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(200L)
                    .setInterpolator(MotionTokens.createDecelerateInterpolator())
                    .withEndAction(
                            () -> {
                                if (!closed) a.syncAutoPip();
                            })
                    .start();
        }
        if (userPaused) {
            hudLayer.setAlpha(1f);
            hudLayer.setVisibility(View.VISIBLE);
            hudVisible = true;
        } else {
            hudLayer.setAlpha(0f);
            hudLayer.setVisibility(View.GONE);
            hudVisible = false;
        }
        cardView.post(
                () -> {
                    if (!closed) a.syncAutoPip();
                });
        a.ui.removeCallbacks(progressTicker);
        a.ui.post(progressTicker);
    }

    private void setHudVisible(boolean visible) {
        a.ui.removeCallbacks(hideHudRunnable);
        hudVisible = visible;
        if (hudLayer == null) return;
        if (visible) {
            hudLayer.setVisibility(View.VISIBLE);
            hudLayer.animate().alpha(1f).setDuration(140L).start();
            if (isCurrentlyPlaying()) {
                scheduleHudHide();
            }
        } else {
            hudLayer.animate()
                    .alpha(0f)
                    .setDuration(160L)
                    .withEndAction(
                            () -> {
                                if (!hudVisible && hudLayer != null) {
                                    hudLayer.setVisibility(View.GONE);
                                }
                            })
                    .start();
        }
    }

    private void scheduleHudHide() {
        a.ui.removeCallbacks(hideHudRunnable);
        a.ui.postDelayed(hideHudRunnable, HUD_AUTO_HIDE_MS);
    }

    private boolean isCurrentlyPlaying() {
        if (closed || player == null) return false;
        try {
            return player.isPlaying();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void togglePlayPause() {
        if (closed || player == null) return;
        if (playbackErrored) {
            expandToOrigin();
            return;
        }
        try {
            if (!userPaused && !completed) {
                userPaused = true;
                player.pause();
                pausedForBackground = false;
                saveHistoryProgress(true);
                syncPlayIcon(false);
                syncKeepScreenOn(false);
                a.ui.removeCallbacks(hideHudRunnable);
            } else {
                userPaused = false;
                if (completed) {
                    completed = false;
                    player.seekTo(0);
                }
                player.start();
                pausedForBackground = false;
                syncPlayIcon(true);
                syncKeepScreenOn(true);
                a.ui.removeCallbacks(progressTicker);
                a.ui.post(progressTicker);
                scheduleHudHide();
            }
            a.syncAutoPip();
        } catch (Throwable ignored) {
        }
    }

    private void syncPlayIcon(boolean playing) {
        if (playPauseIcon != null) {
            playPauseIcon.setIcon(playing ? MobileIcons.IC_PAUSE : MobileIcons.IC_PLAY);
        }
    }

    private void syncKeepScreenOn(boolean keepOn) {
        Window win = a.getWindow();
        if (win == null) return;
        if (keepOn) {
            win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else if (a.player == null && a.inlinePlayer == null) {
            win.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void updateProgressUiAndCheckpoint() {
        if (closed || player == null) return;
        int pos = 0;
        int dur = 0;
        try {
            pos = Math.max(0, player.getCurrentPosition());
            dur = Math.max(0, player.getDuration());
        } catch (Throwable ignored) {
        }
        if (pos > 0) {
            lastKnownPosMs = pos;
        }
        if (progressTrack != null
                && progressFill != null
                && progressTrack.getVisibility() == View.VISIBLE
                && dur > 0) {
            int trackW = progressTrack.getWidth() > 0 ? progressTrack.getWidth() : cardWidthPx;
            int fillW = Math.max(0, Math.min(trackW, Math.round(trackW * (pos / (float) dur))));
            ViewGroup.LayoutParams flp = progressFill.getLayoutParams();
            if (flp != null && flp.width != fillW) {
                flp.width = fillW;
                progressFill.setLayoutParams(flp);
            }
        }
        long now = System.currentTimeMillis();
        if (dur > 0 && now - lastHistorySaveMs >= HISTORY_SAVE_INTERVAL_MS) {
            saveHistoryProgress(false);
        }
    }

    private void saveHistoryProgress(boolean force) {
        if (closed
                || player == null
                || a.privateMode
                || a.switchingPrivacy
                || site == null
                || "live".equals(site.key)
                || video == null
                || activeLine == null
                || rawEpisode == null) {
            return;
        }
        int pos;
        int dur;
        try {
            pos = Math.max(0, player.getCurrentPosition());
            dur = Math.max(0, player.getDuration());
        } catch (Throwable ignored) {
            return;
        }
        if (dur <= 0 || (!force && pos <= 0)) return;
        long now = System.currentTimeMillis();
        lastHistorySaveMs = now;
        String bookmarkId =
                video.id != null && !video.id.trim().isEmpty()
                        ? video.id.trim()
                        : (rawEpisode.url != null && !rawEpisode.url.trim().isEmpty()
                                ? rawEpisode.url.trim()
                                : (video.title != null ? video.title.trim() : ""));
        if (bookmarkId.isEmpty()) return;
        WatchHistory.Entry entry =
                WatchHistory.buildPlaybackEntry(
                        site.key,
                        bookmarkId,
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
                        now,
                        baseBookmark,
                        activeTmdbKey,
                        activeDoubanId,
                        activeMediaYear);
        if (a.prefs != null && entry != null) {
            WatchHistory.attachSourceContext(entry, site, a.config, a.configOrigin);
            WatchHistory.enqueueUpsert(a.historyPersistence(), entry);
            MobileDynamicPill.markPlaybackReturned();
            if (force) {
                CloudSyncDialog.scheduleAutoPush(a, false);
            }
        }
    }

    private boolean canEnterSystemPip() {
        return !closed
                && player != null
                && !userPaused
                && !pausedForBackground
                && !completed
                && !playbackErrored;
    }

    private android.util.Rational resolveAspectRatio() {
        if (videoWidth > 0 && videoHeight > 0) {
            float r = videoWidth / (float) videoHeight;
            if (r >= 0.43f && r <= 2.38f) {
                return new android.util.Rational(videoWidth, videoHeight);
            }
            int clampedW = Math.round(Math.max(0.43f, Math.min(2.38f, r)) * 1000f);
            return new android.util.Rational(clampedW, 1000);
        }
        return new android.util.Rational(16, 9);
    }

    private void applySystemPipMode(boolean inPip) {
        if (closed || cardView == null || this.inSystemPip == inPip) return;
        this.inSystemPip = inPip;
        if (inPip) {
            awaitingPostPipRelayout = false;
            prePipHostW =
                    overlayHost != null && overlayHost.getWidth() > 0
                            ? overlayHost.getWidth()
                            : a.windowWidth();
            prePipHostH =
                    overlayHost != null && overlayHost.getHeight() > 0
                            ? overlayHost.getHeight()
                            : a.windowHeight();
            prePipCardLeftPx = savedCardLeftPx;
            prePipCardTopPx = savedCardTopPx;
            cardView.animate().cancel();
            cardView.setAlpha(1f);
            cardView.setScaleX(1f);
            cardView.setScaleY(1f);
            a.ui.removeCallbacks(hideHudRunnable);
            if (hudLayer != null) hudLayer.setVisibility(View.GONE);
            if (progressTrack != null) progressTrack.setVisibility(View.GONE);
            cardView.setBackgroundColor(Color.BLACK);
            a.ui.removeCallbacks(postPipRelayoutFallback);
            if (Build.VERSION.SDK_INT >= 21) {
                UiCompat.setClipToOutline(cardView, false);
            }
            FrameLayout.LayoutParams fullLp = new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER);
            cardView.setTranslationX(0f);
            cardView.setTranslationY(0f);
            cardView.setLayoutParams(fullLp);
            cardView.post(this::applyMiniAspect);
        } else {
            pipExitHostW = overlayHost != null ? overlayHost.getWidth() : 0;
            pipExitHostH = overlayHost != null ? overlayHost.getHeight() : 0;
            boolean alreadyFullHost =
                    prePipHostW > 0
                            && prePipHostH > 0
                            && (pipExitHostW >= Math.round(prePipHostW * 0.75f)
                                    || pipExitHostH >= Math.round(prePipHostH * 0.75f));
            awaitingPostPipRelayout = !alreadyFullHost && pipExitHostW > 0 && pipExitHostH > 0;
            a.ui.removeCallbacks(postPipRelayoutFallback);
            if (awaitingPostPipRelayout) {
                a.ui.postDelayed(postPipRelayoutFallback, 500L);
            }
            cardView.setBackground(buildMiniCardBackground());
            if (Build.VERSION.SDK_INT >= 21) {
                cardView.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
                UiCompat.setClipToOutline(cardView, true);
            }
            if (!isLiveStream() && progressTrack != null) {
                progressTrack.setVisibility(View.VISIBLE);
            }
            Runnable restoreAfterPip =
                    () -> {
                        if (closed || inSystemPip || cardView == null) return;
                        int curHostW = overlayHost != null ? overlayHost.getWidth() : 0;
                        int curHostH = overlayHost != null ? overlayHost.getHeight() : 0;
                        boolean hostRestored =
                                prePipHostW > 0 && prePipHostH > 0
                                        ? (curHostW >= Math.round(prePipHostW * 0.75f)
                                                || curHostH >= Math.round(prePipHostH * 0.75f))
                                        : (curHostW > pipExitHostW || curHostH > pipExitHostH);
                        if (awaitingPostPipRelayout && !hostRestored) {
                            return;
                        }
                        awaitingPostPipRelayout = false;
                        a.ui.removeCallbacks(postPipRelayoutFallback);
                        computeCardDimensions();
                        applyClampedCardPosition(prePipCardLeftPx, prePipCardTopPx, true);
                        applyMiniAspect();
                        if (userPaused || completed || playbackErrored) {
                            setHudVisible(true);
                        }
                        a.syncAutoPip();
                    };
            if (overlayHost != null) {
                overlayHost.post(restoreAfterPip);
            } else {
                restoreAfterPip.run();
            }
        }
    }

    private void handleActivityStop(boolean keepBgPlay) {
        if (closed || player == null) return;
        saveHistoryProgress(true);
        if (!keepBgPlay) {
            // R3 invariant: pause unconditionally when background play is disabled, even if
            // currently buffering.
            try {
                pausedForBackground = !userPaused && !completed && !playbackErrored;
                player.pause();
            } catch (Throwable ignored) {
            }
            syncPlayIcon(false);
            syncKeepScreenOn(false);
        } else {
            player.onSurfaceVisibilityChanged(false);
        }
    }

    private void handleSystemPipDismissed() {
        if (closed || player == null) return;
        saveHistoryProgress(true);
        userPaused = true;
        pausedForBackground = false;
        try {
            player.pause();
        } catch (Throwable ignored) {
        }
        syncPlayIcon(false);
        syncKeepScreenOn(false);
        a.syncAutoPip();
    }

    private void handleActivityStart() {
        if (closed || player == null) return;
        player.onSurfaceVisibilityChanged(true);
        if (pausedForBackground && !userPaused) {
            pausedForBackground = false;
            try {
                player.start();
                syncPlayIcon(true);
                syncKeepScreenOn(true);
                a.ui.removeCallbacks(progressTicker);
                a.ui.post(progressTicker);
                if (hudVisible) scheduleHudHide();
            } catch (Throwable ignored) {
            }
            a.syncAutoPip();
        }
    }

    void expandToOrigin() {
        if (closed || player == null || site == null || video == null || resolvedEpisode == null) {
            close(true, false);
            return;
        }
        if (hasDetailOrigin) {
            expandToDetailOrigin();
            return;
        }
        expandToFullscreenPlayer();
    }

    private void expandToDetailOrigin() {
        final int resumePos = Math.max(0, lastKnownPosMs);
        final int epNumber =
                activeLine != null && rawEpisode != null
                        ? Math.max(1, activeLine.episodes.indexOf(rawEpisode) + 1)
                        : 1;
        final org.json.JSONObject media = resolvedEpisode != null ? resolvedEpisode.media : null;
        final int tmdbId = media != null ? media.optInt("_tmdbId", 0) : 0;
        final boolean isTv = media == null || media.optBoolean("_isTv", true);
        final int seasonNum = media != null ? Math.max(1, media.optInt("_seasonNum", 1)) : 1;

        MoviePlayer live = null;
        VideoOutput.RetainedSurface retained = null;
        boolean pausedNow = userPaused || completed;
        if (!playbackErrored) {
            saveHistoryProgress(true);
            live = this.player;
            pausedNow = userPaused || completed || (!isCurrentlyPlaying() && pausedForBackground);
            PlaybackController.detachAllPlayerListeners(live);
            if (videoOutput != null) {
                retained = videoOutput.detachTextureForHandoff();
            }
            if (retained == null && live != null) {
                try {
                    live.setSurface(null);
                } catch (Throwable ignored) {
                }
            }
            this.player = null;
        }
        close(false, false, true);

        boolean handedOff = false;
        a.inlineReturnLeaseId = cloudLeaseId;
        a.inlineReturnBlurayLeaseId = blurayLeaseId;
        try {
            a.applyMobileSystemBars(false);
            if (a.shouldLockPortraitOnPlayerExit()
                    && a.usableWidth > a.usableHeight
                    && a.usableHeight > 0) {
                a.setRequestedOrientation(
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                int tmp = a.usableWidth;
                a.usableWidth = a.usableHeight;
                a.usableHeight = tmp;
                a.ui.postDelayed(
                        () -> {
                            if (!a.isFinishing() && (a.current == null || !a.current.player)) {
                                a.setRequestedOrientation(
                                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
                            }
                        },
                        450L);
            } else {
                a.setRequestedOrientation(
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
            }
            boolean alreadyOnTargetDetail =
                    a.current != null
                            && a.current.mobileDetail
                            && MobileDetailScreen.isShowingVideo(a, site, video);
            if (!alreadyOnTargetDetail) {
                a.dismissOnboarding();
                a.cancelActiveTransition();
                MainActivity.Screen detailScreen =
                        new MainActivity.Screen(
                                () -> {
                                    if (!MobileDetailScreen.tryResumeRetainedDetailForInlineReturn(
                                            a, site, video, activeLine, rawEpisode)) {
                                        a.detail(site, video, video);
                                    }
                                });
                detailScreen.mobileDetail = true;
                a.openScreenNow(detailScreen, a.current != null && !a.current.player);
            }
            MobileInlinePlayer inline = MobileDetailScreen.obtainInlinePlayer(a);
            if (inline != null) {
                if (live != null) {
                    inline.adoptLivePlayer(
                            live,
                            site,
                            video,
                            activeLine,
                            rawEpisode,
                            resolvedEpisode,
                            tmdbId,
                            isTv,
                            seasonNum,
                            epNumber,
                            pausedNow,
                            enginePlan,
                            retained);
                } else {
                    a.resumeAt = resumePos;
                    inline.startEpisode(
                            site,
                            video,
                            activeLine,
                            rawEpisode,
                            tmdbId,
                            isTv,
                            seasonNum,
                            epNumber,
                            resolvedEpisode,
                            false);
                }
                handedOff = true;
            }
        } finally {
            if (!handedOff) {
                if (live != null) {
                    try {
                        live.setSurface(null);
                    } catch (Throwable ignored) {
                    }
                    try {
                        live.release();
                    } catch (Throwable ignored) {
                    }
                }
                if (retained != null) {
                    retained.releaseIfUnconsumed();
                }
                if (!cloudLeaseId.isEmpty() && a.player == null && a.inlinePlayer == null) {
                    PersonalNetdiskBrowser.releaseLeaseById(cloudLeaseId);
                }
                if (a.player == null && a.inlinePlayer == null) {
                    BlurayIsoProxy.releaseInactiveLeases(a, "");
                }
            }
            a.inlineReturnLeaseId = "";
            a.inlineReturnBlurayLeaseId = "";
        }
    }

    void expandToFullscreen() {
        expandToOrigin();
    }

    private void expandToFullscreenPlayer() {
        if (closed || player == null || site == null || video == null || resolvedEpisode == null) {
            close(true, false);
            return;
        }
        if (playbackErrored) {
            int resumePos = Math.max(0, lastKnownPosMs);
            // Release the errored player while preserving any active local cloud/Blu-ray ISO lease
            // so fullscreen playerPage can immediately reconnect and retry cleanly without
            // triggering an unrelated underlying Detail page's poster transition.
            close(false, false, true);
            boolean enteredPlayerPage = false;
            try {
                if (a.inlinePlayer != null) {
                    a.inlinePlayer.detach();
                    a.inlinePlayer = null;
                }
                boolean portraitShortDrama =
                        !isLiveStream() && videoWidth > 0 && videoHeight > videoWidth * 1.15f;
                PlaybackController.setShortDramaMode(a, portraitShortDrama);
                a.activeLine = activeLine;
                a.activeEpisode = rawEpisode;
                a.resumeAt = isLiveStream() ? 0 : resumePos;
                PlaybackController.releaseUnusedPendingLiveHandoff(a, cloudLeaseId, blurayLeaseId);
                a.dismissOnboarding();
                a.cancelActiveTransition();
                MainActivity.Screen screen =
                        new MainActivity.Screen(
                                () ->
                                        PlaybackController.playerPage(
                                                a, site, video, resolvedEpisode));
                screen.player = true;
                a.openScreenNow(screen, a.current == null || !a.current.player);
                enteredPlayerPage = a.current != null && a.current.player;
            } finally {
                if (!enteredPlayerPage) {
                    PersonalNetdiskBrowser.releaseLeaseById(cloudLeaseId);
                    if (a.player == null && a.inlinePlayer == null) {
                        BlurayIsoProxy.releaseInactiveLeases(a, "");
                    }
                }
            }
            return;
        }
        saveHistoryProgress(true);
        final MoviePlayer live = this.player;
        final boolean wasPlaying = !userPaused && !completed;
        PlaybackController.detachAllPlayerListeners(live);
        VideoOutput.RetainedSurface retained =
                videoOutput != null ? videoOutput.detachTextureForHandoff() : null;
        if (retained == null) {
            try {
                live.setSurface(null);
            } catch (Throwable ignored) {
            }
        }
        // Transfer ownership BEFORE close() so close() removes the floating view without releasing
        // live or revoking its cloud / Blu-ray ISO leases!
        this.player = null;
        close(false, false, true);

        if (a.inlinePlayer != null) {
            a.inlinePlayer.detach();
            a.inlinePlayer = null;
        }
        boolean portraitShortDrama =
                !isLiveStream() && videoWidth > 0 && videoHeight > videoWidth * 1.15f;
        PlaybackController.setShortDramaMode(a, portraitShortDrama);
        a.activeLine = activeLine;
        a.activeEpisode = rawEpisode;
        a.resumeAt = 0;
        PlaybackController.setPendingLiveHandoff(
                a,
                new PlaybackController.LivePlayerHandoff(
                        live,
                        site,
                        video,
                        activeLine,
                        rawEpisode,
                        resolvedEpisode,
                        enginePlan,
                        wasPlaying,
                        videoWidth,
                        videoHeight,
                        hdrVideo,
                        true,
                        cloudLeaseId,
                        retained,
                        false));
        PlaybackController.openPlayer(a, site, video, resolvedEpisode);
    }

    private void close(boolean flushBookmark, boolean animateOut) {
        close(flushBookmark, animateOut, false);
    }

    private void close(
            boolean flushBookmark, boolean animateOut, final boolean preserveLeasesForHandoff) {
        if (closed) return;
        if (flushBookmark) {
            saveHistoryProgress(true);
        }
        closed = true;
        if (ACTIVE.get(a) == this) {
            ACTIVE.remove(a);
        }
        a.ui.removeCallbacks(hideHudRunnable);
        a.ui.removeCallbacks(progressTicker);
        a.ui.removeCallbacks(postPipRelayoutFallback);

        final MoviePlayer toRelease = this.player;
        this.player = null;
        if (toRelease != null) {
            PlaybackController.detachAllPlayerListeners(toRelease);
            try {
                toRelease.pause();
            } catch (Throwable ignored) {
            }
            try {
                toRelease.setSurface(null);
            } catch (Throwable ignored) {
            }
            try {
                toRelease.release();
            } catch (Throwable ignored) {
            }
        }
        if (!preserveLeasesForHandoff) {
            if (!cloudLeaseId.isEmpty() && !cloudLeaseId.equals(a.inlineReturnLeaseId)) {
                PersonalNetdiskBrowser.releaseLeaseById(cloudLeaseId);
            }
            if (!blurayLeaseId.isEmpty() && !blurayLeaseId.equals(a.inlineReturnBlurayLeaseId)) {
                BlurayIsoProxy.releaseInactiveLeases(a, "");
            }
        }
        syncKeepScreenOn(false);
        a.syncAutoPip();

        final FrameLayout host = this.overlayHost;
        final FrameLayout card = this.cardView;
        final VideoOutput vo = this.videoOutput;
        this.overlayHost = null;
        this.cardView = null;
        this.videoOutput = null;
        if (host != null) {
            final Runnable removeHostOnce =
                    new Runnable() {
                        private boolean removed;

                        @Override
                        public void run() {
                            if (removed) return;
                            removed = true;
                            if (host.getParent() instanceof ViewGroup) {
                                ((ViewGroup) host.getParent()).removeView(host);
                            }
                            if (vo != null) {
                                vo.release();
                            }
                        }
                    };
            if (animateOut
                    && !MobileMotion.isReduced(a)
                    && card != null
                    && host.isAttachedToWindow()) {
                card.animate().cancel();
                card.animate()
                        .alpha(0f)
                        .scaleX(0.88f)
                        .scaleY(0.88f)
                        .setDuration(150L)
                        .setListener(
                                new android.animation.AnimatorListenerAdapter() {
                                    @Override
                                    public void onAnimationEnd(
                                            android.animation.Animator animation) {
                                        card.animate().setListener(null);
                                        removeHostOnce.run();
                                    }

                                    @Override
                                    public void onAnimationCancel(
                                            android.animation.Animator animation) {
                                        card.animate().setListener(null);
                                        removeHostOnce.run();
                                    }
                                })
                        .start();
            } else {
                removeHostOnce.run();
            }
        } else if (vo != null) {
            vo.release();
        }
    }
}
