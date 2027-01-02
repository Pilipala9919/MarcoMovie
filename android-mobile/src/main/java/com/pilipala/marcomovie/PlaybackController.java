package com.pilipala.marcomovie;

import android.graphics.Color;
import android.net.Uri;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.pilipala.marcomovie.hud.EpisodeHoldSwitchOverlay;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Playback resolution (direct, plugin/JS player, web resolver, magnet stream), player page
 * lifecycle, mini-player transitions, remote seek gesture, control overlay auto-hide, and watch
 * history bookmark persistence extracted from {@link MainActivity}.
 */
final class PlaybackController {
    static final ExecutorService PLAYER_RESOLVE = createPlayerResolveExecutor();

    private static ExecutorService createPlayerResolveExecutor() {
        java.util.concurrent.ThreadPoolExecutor exec =
                new java.util.concurrent.ThreadPoolExecutor(
                        8,
                        8,
                        30L,
                        java.util.concurrent.TimeUnit.SECONDS,
                        new java.util.concurrent.LinkedBlockingQueue<Runnable>(),
                        r -> {
                            Thread t = new Thread(r, "player-resolve");
                            t.setDaemon(true);
                            return t;
                        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    static final ExecutorService PLAYER_INIT =
            Executors.newSingleThreadExecutor(
                    r -> {
                        Thread t = new Thread(r, "player-init");
                        t.setDaemon(true);
                        return t;
                    });
    static final ExecutorService STORAGE_EXECUTOR = WatchHistory.STORAGE_EXECUTOR;
    private static final long DISK_SAVE_INTERVAL_MS = 15000L;
    private static final long PLAYBACK_RESOLVE_TIMEOUT_MS = 20000L;
    private static final Map<MainActivity, Boolean> SHORT_DRAMA_SESSIONS =
            Collections.synchronizedMap(new WeakHashMap<MainActivity, Boolean>());
    private static final Map<MainActivity, MoviePlayer> ISO_PROBE_IN_FLIGHT =
            Collections.synchronizedMap(new WeakHashMap<MainActivity, MoviePlayer>());
    private static final long LIVE_HEALTHY_RESET_DELAY_MS = 8000L;
    private static final Map<MainActivity, Runnable> FULLSCREEN_LIVE_STALL_WATCHDOGS =
            Collections.synchronizedMap(new WeakHashMap<MainActivity, Runnable>());
    private static final Map<MainActivity, Runnable> FULLSCREEN_LIVE_HEALTHY_RESETS =
            Collections.synchronizedMap(new WeakHashMap<MainActivity, Runnable>());

    private PlaybackController() {}

    static long resolveLiveStallTimeoutMs(MainActivity a) {
        if (a == null) {
            return LiveQualityPolicy.resolveStallSwitchTimeoutMs(
                    LiveQualityPolicy.DEFAULT_STALL_SWITCH_SECONDS);
        }
        int sec =
                a.mobilePrefs()
                        .getInt(
                                Prefs.LIVE_STALL_SWITCH_SECONDS,
                                LiveQualityPolicy.DEFAULT_STALL_SWITCH_SECONDS);
        return LiveQualityPolicy.resolveStallSwitchTimeoutMs(sec);
    }

    static void armFullscreenLiveStallWatchdog(
            final MainActivity a,
            final int ticket,
            final int sessionId,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Episode ep,
            final MoviePlayer ready,
            final boolean initialConnect) {
        cancelFullscreenLiveStallWatchdog(a);
        if (a == null
                || s == null
                || !"live".equals(s.key)
                || ep == null
                || ep.media == null
                || ready == null) {
            return;
        }
        final long liveTimeoutMs = resolveLiveStallTimeoutMs(a);
        if (liveTimeoutMs <= 0L) return;
        JSONArray liveQs = ep.media.optJSONArray("qualities");
        int curQIdx = ep.media.optInt("_qualityIdx", 0);
        int triedCount = ep.media.optInt("_liveFailoverTried", 0);
        if (liveQs == null
                || LiveQualityPolicy.nextFailoverStreamIndex(curQIdx, liveQs.length(), triedCount)
                        < 0) {
            return;
        }
        scheduleFullscreenLiveStallWatchdog(
                a,
                liveTimeoutMs,
                () -> {
                    if (resolveLiveStallTimeoutMs(a) <= 0L) return;
                    if (!isFullscreenSessionActive(a, ticket, sessionId) || a.player != ready) {
                        return;
                    }
                    boolean stalled =
                            initialConnect
                                    ? !a.prepared
                                    : (a.prepared
                                            && a.playing
                                            && SeekCommitGuard.forHost(a).buffering);
                    if (!stalled) return;
                    boolean switched =
                            tryAdvanceQualityOrLiveStream(a, ticket, sessionId, s, v, ep);
                    if (a.playStatus != null) {
                        if (switched) {
                            a.playStatus.setText(
                                    (initialConnect ? "连接超时（" : "缓冲卡顿超时（")
                                            + (liveTimeoutMs / 1000L)
                                            + "秒），正在自动换源…");
                        } else {
                            a.playStatus.setText("暂无更多可用备用线路");
                        }
                    }
                });
    }

    static void refreshFullscreenLiveStallWatchdog(MainActivity a) {
        if (a == null
                || a.current == null
                || !a.current.player
                || a.player == null
                || a.playbackControls == null
                || a.playbackControls.site == null
                || !"live".equals(a.playbackControls.site.key)
                || a.playbackControls.resolved == null) {
            return;
        }
        if (resolveLiveStallTimeoutMs(a) <= 0L) {
            cancelFullscreenLiveStallWatchdog(a);
            return;
        }
        boolean initialConnect = !a.prepared;
        boolean midBuffer = a.prepared && a.playing && SeekCommitGuard.forHost(a).buffering;
        if (initialConnect || midBuffer) {
            armFullscreenLiveStallWatchdog(
                    a,
                    a.generation,
                    a.fullscreenPlaybackSession,
                    a.playbackControls.site,
                    a.playbackControls.video,
                    a.playbackControls.resolved,
                    a.player,
                    initialConnect);
        }
    }

    static void scheduleFullscreenLiveStallWatchdog(MainActivity a, long delayMs, Runnable action) {
        cancelFullscreenLiveStallWatchdog(a);
        if (a == null || action == null || delayMs <= 0L) return;
        Runnable wrapped =
                () -> {
                    FULLSCREEN_LIVE_STALL_WATCHDOGS.remove(a);
                    action.run();
                };
        FULLSCREEN_LIVE_STALL_WATCHDOGS.put(a, wrapped);
        a.ui.postDelayed(wrapped, delayMs);
    }

    static void cancelFullscreenLiveStallWatchdog(MainActivity a) {
        if (a == null) return;
        Runnable prev = FULLSCREEN_LIVE_STALL_WATCHDOGS.remove(a);
        if (prev != null) {
            a.ui.removeCallbacks(prev);
        }
    }

    static void scheduleFullscreenLiveHealthyReset(
            final MainActivity a,
            final int ticket,
            final int sessionId,
            final MoviePlayer ready,
            final Cms.Episode ep) {
        cancelFullscreenLiveHealthyReset(a);
        if (a == null || ready == null || ep == null || ep.media == null) return;
        Runnable resetTask =
                () -> {
                    FULLSCREEN_LIVE_HEALTHY_RESETS.remove(a);
                    if (isFullscreenSessionActive(a, ticket, sessionId)
                            && a.player == ready
                            && a.prepared
                            && a.playing
                            && !SeekCommitGuard.forHost(a).buffering) {
                        try {
                            ep.media.put("_liveFailoverTried", 0);
                        } catch (Exception ignored) {
                        }
                    }
                };
        FULLSCREEN_LIVE_HEALTHY_RESETS.put(a, resetTask);
        a.ui.postDelayed(resetTask, LIVE_HEALTHY_RESET_DELAY_MS);
    }

    static void cancelFullscreenLiveHealthyReset(MainActivity a) {
        if (a == null) return;
        Runnable prev = FULLSCREEN_LIVE_HEALTHY_RESETS.remove(a);
        if (prev != null) {
            a.ui.removeCallbacks(prev);
        }
    }

    static boolean isFullscreenIsoProbeInFlight(MainActivity a, MoviePlayer ready) {
        return a != null && ready != null && ISO_PROBE_IN_FLIGHT.get(a) == ready;
    }

    static void setShortDramaMode(MainActivity a, boolean enabled) {
        if (a == null) return;
        if (enabled) {
            SHORT_DRAMA_SESSIONS.put(a, Boolean.TRUE);
        } else {
            SHORT_DRAMA_SESSIONS.remove(a);
        }
    }

    static boolean isShortDramaMode(MainActivity a) {
        return a != null && Boolean.TRUE.equals(SHORT_DRAMA_SESSIONS.get(a));
    }

    static WatchHistory.Entry cloneBookmark(WatchHistory.Entry src) {
        return WatchHistory.cloneEntry(src);
    }

    static void updateInMemoryBookmark(MainActivity a) {
        if (a.player == null || !a.prepared || a.playingBookmark == null) return;
        try {
            int rawPos = a.player.getCurrentPosition();
            boolean isPlayingNow = a.player.isPlaying();
            SeekCommitGuard guard = SeekCommitGuard.forHost(a);
            guard.onPlaybackTick(rawPos, isPlayingNow, guard.buffering);
            int position;
            if (guard.isPendingSeek()) {
                // Keep last confirmed reached position while a seek is still unconfirmed/stalled.
                position = guard.historyPositionMs();
            } else {
                position =
                        a.playbackControls != null
                                ? a.playbackControls.displayPosition(rawPos)
                                : rawPos;
                if (a.playbackControls != null
                        && a.playbackControls.pendingResumeMs > 0
                        && position < 2000) {
                    position = a.playbackControls.pendingResumeMs;
                }
                if (position < 1000 && a.playingBookmark.position >= 1000) {
                    position = a.playingBookmark.position;
                }
                if (guard.historyPositionMs() > 0 && guard.buffering) {
                    position = guard.historyPositionMs();
                }
            }
            a.playingBookmark.position = Math.max(0, position);
            int dur = a.player.getDuration();
            if (dur > 0) {
                a.playingBookmark.duration = dur;
            }
            a.playingBookmark.updated = System.currentTimeMillis();
        } catch (Exception ignored) {
        }
    }

    static String formatTime(int ms) {
        int sec = Math.max(0, ms / 1000);
        return sec >= 3600
                ? String.format(Locale.ROOT, "%d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60)
                : String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60);
    }

    static void stopMagnet(MainActivity a) {
        if (a.magnetStream != null) {
            a.magnetStream.close();
            a.magnetStream = null;
        }
    }

    static void stopWeb(MainActivity a) {
        if (a.webResolver != null) {
            a.webResolver.stop();
            a.webResolver = null;
        }
    }

    static Cms.Config playbackConfig(MainActivity a, Cms.Site site) {
        return site != null && site.ownerConfig != null ? site.ownerConfig : a.config;
    }

    static void resolveWebPage(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode ep, String prefix) {
        String address = ExternalParserResolver.buildWebParserUrl(prefix, ep.url);
        if (!Cms.isHttp(address)) {
            a.changingMiniEpisode = false;
            clearPlaybackLoading(a);
            failInPlaceSwitch(a, "解析页面地址不受支持。");
            return;
        }
        // Disarm the spider/JSON resolve watchdog so WebResolver's own 30s sniffing timer governs
        // web page resolution without premature 22s collisions.
        if (a.playbackResolveWatchdog != null) {
            a.ui.removeCallbacks(a.playbackResolveWatchdog);
            a.playbackResolveWatchdog = null;
        }
        a.playbackResolveFuture = null;
        final int ticket = a.generation;
        final int serial = a.playbackResolveSerial;
        stopWeb(a);
        try {
            Cms.Config cfg = playbackConfig(a, s);
            List<Cms.SniffRule> sniffRules =
                    cfg != null ? cfg.rules : java.util.Collections.emptyList();
            List<String> adHosts = cfg != null ? cfg.ads : java.util.Collections.emptyList();
            String clickJs = ep.media != null ? ep.media.optString("click", "") : "";
            a.webResolver =
                    new WebResolver(
                            a,
                            address,
                            ep.headers,
                            sniffRules,
                            adHosts,
                            clickJs,
                            new WebResolver.Listener() {
                                public void media(String url, Map<String, String> headers) {
                                    mediaCandidates(
                                            url,
                                            headers,
                                            java.util.Collections
                                                    .<WebResolver.SniffCandidate>emptyList());
                                }

                                public void mediaCandidates(
                                        String url,
                                        Map<String, String> headers,
                                        List<WebResolver.SniffCandidate> standby) {
                                    if (ticket != a.generation || serial != a.playbackResolveSerial)
                                        return;
                                    a.webResolver = null;
                                    clearPlaybackLoading(a);
                                    Cms.Episode resolved = new Cms.Episode();
                                    resolved.name = ep.name;
                                    resolved.url = url;
                                    resolved.headers.putAll(headers);
                                    resolved.media = ep.media != null ? ep.media : new JSONObject();
                                    WebResolver.attachStandbyCandidates(
                                            resolved.media, url, headers, standby);
                                    openPlayer(a, s, v, resolved);
                                }

                                public void failed(String reason) {
                                    if (ticket == a.generation
                                            && serial == a.playbackResolveSerial) {
                                        a.changingMiniEpisode = false;
                                        clearPlaybackLoading(a);
                                        stopWeb(a);
                                        failInPlaceSwitch(a, reason);
                                    }
                                }
                            });
            if (a.webResolver.view() != null) {
                ViewGroup host =
                        (a.playbackLoading != null && UiCompat.isAttached(a.playbackLoading))
                                ? a.playbackLoading
                                : a.root;
                if (host != null) {
                    host.addView(a.webResolver.view(), new FrameLayout.LayoutParams(1, 1));
                }
            }
        } catch (Exception error) {
            AppLog.w("PlaybackController", "WebResolver init failed", error);
            a.changingMiniEpisode = false;
            clearPlaybackLoading(a);
            failInPlaceSwitch(a, "这台设备无法打开网页播放组件。");
        }
    }

    static void failInPlaceSwitch(MainActivity a, String message) {
        failInPlaceSwitchQuiet(a, message);
        a.toast(message);
    }

    static void failInPlaceSwitchQuiet(MainActivity a, String message) {
        if (a.current != null && a.current.player && a.player != null && !a.prepared) {
            MoviePlayer held = a.player;
            a.player = null;
            detachAllPlayerListeners(held);
            try {
                held.release();
            } catch (Throwable ignored) {
            }
            a.syncAutoPip();
        }
        if (a.playerChrome != null) a.playerChrome.setLoading(false);
        if (a.playbackControls != null) a.playbackControls.transitioning = false;
        if (a.current != null && a.current.player) {
            if (a.playStatus != null) a.playStatus.setText(message);
            showControls(a, true);
        } else if (a.inlinePlayer != null) {
            a.inlinePlayer.showResolveFailure(message);
        }
    }

    private static boolean tryHistoryCrossSourceFailover(
            MainActivity a, Cms.Site failedSite, int currentPositionMs, String reason) {
        if (a == null
                || failedSite == null
                || "live".equals(failedSite.key)
                || a.historyFallbackInFlight) {
            return false;
        }
        WatchHistory.Entry bm = a.historyFallbackBookmark;
        if (bm == null || bm.title == null || bm.title.trim().isEmpty()) {
            return false;
        }
        if (!CatalogScreen.hasAlternativeHistorySources(a, failedSite.key)) {
            return false;
        }
        WatchHistory.Entry updated = WatchHistory.cloneEntry(bm);
        if (currentPositionMs > updated.position) {
            updated.position = currentPositionMs;
        }
        a.historyFallbackBookmark = null;
        CatalogScreen.resumeHistoryFromAlternativeSources(
                a, updated, failedSite.key, reason, false);
        return true;
    }

    static CrossSourceHistoryMerger.EpisodeResumeMatch lookupSavedBookmarkResult(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        if (a == null
                || s == null
                || s.key == null
                || "live".equals(s.key)
                || v == null
                || v.id == null
                || ep == null) {
            return null;
        }
        int epIdx = line != null ? line.episodes.indexOf(ep) : -1;
        boolean merge = CrossSourceHistoryMerger.isEnabled(a);
        if (!merge) {
            String key = s.key + "\n" + v.id;
            WatchHistory.Entry probe = new WatchHistory.Entry();
            probe.title = v.title == null ? "" : v.title;
            for (WatchHistory.Entry e : a.watchHistory()) {
                if (e == null || !key.equals(e.key()) || !WatchHistory.areEntriesSameWork(e, probe))
                    continue;
                int pos = HistoryResumeMatcher.resolveResumePositionMs(line, ep, epIdx, e);
                if (pos > 0) {
                    return new CrossSourceHistoryMerger.EpisodeResumeMatch(
                            e, pos, false, CrossSourceHistoryMerger.MATCH_NONE);
                }
            }
            return null;
        }
        String tmdbKey = MobileDetailScreen.activeTmdbKeyForVideo(s, v);
        if (tmdbKey.isEmpty()) {
            tmdbKey = CrossSourceHistoryMerger.resolveTmdbKey(a, s, v, 0, true);
        }
        String doubanId =
                CrossSourceHistoryMerger.resolveDoubanId(
                        a, s, v, MobileDetailScreen.activeDoubanIdForVideo(s, v));
        String year = MobileDetailScreen.activeMediaYearForVideo(s, v);
        if (year.isEmpty()) year = WatchHistory.sanitizeMediaYear(v.year);
        return CrossSourceHistoryMerger.findBestBookmarkForEpisode(
                a.watchHistory(), s, v, line, ep, epIdx, tmdbKey, doubanId, year, true);
    }

    static WatchHistory.Entry lookupSavedBookmark(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        CrossSourceHistoryMerger.EpisodeResumeMatch match =
                lookupSavedBookmarkResult(a, s, v, line, ep);
        return match != null ? match.bookmark : null;
    }

    static Cms.Site findPushSite(MainActivity a) {
        return findPushSite(a, null);
    }

    static Cms.Site findPushSite(MainActivity a, Cms.Site contextSite) {
        return PanSearchSupport.findPushSite(a, contextSite);
    }

    private static final class PushPlayerAttempt {
        final JSONObject result;
        final Cms.Episode episode;
        final Cms.Site site;

        PushPlayerAttempt(JSONObject result, Cms.Episode episode, Cms.Site site) {
            this.result = result;
            this.episode = episode;
            this.site = site;
        }
    }

    /**
     * Resolves a {@code push://...} or raw cloud-drive share URL via {@code push_agent} with
     * bounded recursion depth, cycle protection, and multi-line candidate fallback (never blindly
     * stopping at {@code lines.get(0).episodes.get(0)}).
     */
    private static PushPlayerAttempt resolveShareOrPushTarget(
            MainActivity a,
            Cms.Site contextSite,
            Cms.Episode chosenEp,
            int preferredEpisodeIndex,
            String rawTarget,
            java.util.Set<String> visitedTargets,
            int hopDepth)
            throws Exception {
        if (hopDepth >= PanSearchSupport.MAX_PUSH_HOPS || rawTarget == null) return null;
        String cleanTarget = PanSearchSupport.stripPushScheme(rawTarget);
        if (cleanTarget.isEmpty() || !visitedTargets.add(cleanTarget)) return null;
        Cms.Site pushSite = findPushSite(a, contextSite);
        if (pushSite == null) return null;
        SourceEngine pushEngine = SourceController.engineForPlayback(a, pushSite);
        Cms.Listing pushList = Cms.listing(pushEngine.detail(cleanTarget));
        if (pushList.videos.isEmpty() || pushList.videos.get(0).lines.isEmpty()) return null;
        List<PanSearchSupport.PushLineCandidate> candidates =
                PanSearchSupport.selectPushLineCandidates(
                        pushList.videos.get(0).lines, preferredEpisodeIndex);
        PushPlayerAttempt lastAttempt = null;
        Exception lastErr = null;
        for (PanSearchSupport.PushLineCandidate cand : candidates) {
            try {
                JSONObject pushRes = new JSONObject(pushEngine.player(cand.flag, cand.episode.url));
                Cms.Episode epRes = MediaOptions.episode(pushSite, chosenEp, pushRes);
                String u = epRes.url == null ? "" : epRes.url.trim();
                if (PanSearchSupport.isShareOrPushTarget(u)) {
                    PushPlayerAttempt nested =
                            resolveShareOrPushTarget(
                                    a,
                                    pushSite,
                                    chosenEp,
                                    preferredEpisodeIndex,
                                    u,
                                    visitedTargets,
                                    hopDepth + 1);
                    if (nested != null) return nested;
                }
                lastAttempt = new PushPlayerAttempt(pushRes, epRes, pushSite);
                boolean playable =
                        !u.isEmpty()
                                && !Cms.isNetdiskSharePage(u)
                                && !PanSearchSupport.isPushUrl(u)
                                && (Cms.isMedia(u)
                                        || u.startsWith("magnet:?")
                                        || pushRes.optInt("parse", 0) != 0
                                        || pushRes.optInt("jx", 0) != 0);
                if (playable) return lastAttempt;
            } catch (Exception e) {
                lastErr = e;
            }
        }
        if (lastAttempt != null) return lastAttempt;
        if (lastErr != null) throw lastErr;
        return null;
    }

    private static boolean looksLikeNetdiskLine(Cms.Site s, Cms.Line line, String url) {
        return !detectNetdiskDriveFromLine(s, line, url).isEmpty()
                || NetdiskStore.isExtendedNetdiskLine(line);
    }

    static Cms.Episode findMatchingEpisode(Cms.Line targetLine, Cms.Line fromLine, Cms.Episode ep) {
        if (targetLine == null || targetLine.episodes.isEmpty()) return null;
        if (ep != null && ep.name != null) {
            for (Cms.Episode candidate : targetLine.episodes) {
                if (ep.name.equalsIgnoreCase(candidate.name)) {
                    return candidate;
                }
            }
        }
        int idx = fromLine != null && ep != null ? fromLine.episodes.indexOf(ep) : 0;
        if (idx >= 0 && idx < targetLine.episodes.size()) {
            return targetLine.episodes.get(idx);
        }
        return targetLine.episodes.get(0);
    }

    static Cms.Episode matchUcShareFile(Cms.Line targetLine, JSONObject selected) {
        if (targetLine == null
                || selected == null
                || !"uc".equals(NetdiskStore.detectDriveKeyFromLineName(targetLine.rawName())))
            return null;
        String fid = selected.optString("fid"), share = selected.optString("sId");
        if (selected.isNull("fid")
                || selected.isNull("sId")
                || fid.trim().isEmpty()
                || share.trim().isEmpty()) return null;
        for (Cms.Episode candidate : targetLine.episodes) {
            if (candidate == null || candidate.url == null || !candidate.url.startsWith("{"))
                continue;
            try {
                JSONObject file = new JSONObject(candidate.url);
                if (fid.equals(file.optString("fid")) && share.equals(file.optString("sId")))
                    return candidate;
            } catch (org.json.JSONException ignored) {
            }
        }
        return null;
    }

    // Only the exact in-memory episode returned to our player can consume a receipt.
    private static final java.util.Map<Cms.Episode, PersonalNetdiskLibrary.TransferReceipt>
            transfers = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final java.util.Map<Cms.Episode, NextEpisodePreloader.PreloadedEntry>
            PENDING_PRELOADED_ENTRIES =
                    java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    static void finishCloudTransfer(MainActivity a, Cms.Episode ep, MoviePlayer player) {
        if (ep == null || player == null || !transfers.containsKey(ep)) return;
        if (!PersonalNetdiskLibrary.finishedTransfer(
                player.getCurrentPosition(), player.getDuration())) return;
        PersonalNetdiskLibrary.TransferReceipt receipt = transfers.remove(ep);
        if (receipt == null) return;
        PLAYER_RESOLVE.execute(
                () -> {
                    boolean removed = false;
                    try {
                        PersonalNetdiskLibrary library = new PersonalNetdiskLibrary(a);
                        CloudMediaProxy.AccessGuard active =
                                () ->
                                        MainActivity.activeActivity == a
                                                && !a.privateMode
                                                && !a.isFinishing();
                        if (MobileShareCopy.supported(receipt.drive)) {
                            String grant = NetdiskCookieSync.getDriveCredential(a, receipt.drive);
                            removed =
                                    library.cleanupMobileTransfer(
                                            receipt,
                                            grant,
                                            () ->
                                                    active.isCurrent()
                                                            && grant.equals(
                                                                    NetdiskCookieSync
                                                                            .getDriveCredential(
                                                                                    a,
                                                                                    receipt.drive)));
                        } else removed = library.cleanupTransfer(receipt, active);
                    } catch (Exception failure) {
                        AppLog.i(
                                "CloudPlayback",
                                "Transfer cleanup unconfirmed: "
                                        + failure.getClass().getSimpleName());
                    }
                    String text = removed ? "已删除本次转存的文件" : "未确认清理成功，请在网盘中核对";
                    a.ui.post(
                            () -> {
                                if (MainActivity.activeActivity == a
                                        && !a.privateMode
                                        && !a.isFinishing()) a.toast(text);
                            });
                });
    }

    private static boolean offerCloudTransfer(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Cms.Site resolver,
            Cms.Episode episode,
            JSONObject result,
            String drive) {
        boolean baidu = "baidu".equals(drive);
        boolean quark = "quark".equals(drive);
        boolean ali = "ali".equals(drive);
        boolean extended = MobileShareCopy.supported(drive);
        if ((ali || extended) && !PanSearchHub.isManagedSite(resolver)) return false;
        String label = NetdiskCookieSync.displayNameForDrive(drive);
        String name = result.optString(drive + "FileName");
        long size = result.optLong(drive + "FileSize");
        if (a.privateMode
                || size <= 0
                || !PersonalNetdiskLibrary.isVideoFileName(name)
                || episode == null
                || episode.url == null) return false;
        boolean nativeHub = PanSearchHub.isManagedSite(resolver) && !baidu;
        String scope = NetdiskCookieSync.siteScope(playbackConfig(a, resolver), resolver);
        String grant =
                extended
                        ? NetdiskCookieSync.getDriveCredential(a, drive)
                        : nativeHub
                                ? NetdiskStore.getCredential(a, drive)
                                : NetdiskCookieSync.authorizedSiteAccounts(a, scope).get(drive);
        if (grant == null || grant.isEmpty()) return false;
        int ticket = a.generation;
        final int initialSerial = a.playbackResolveSerial;
        String selection =
                nativeHub ? result.optString("nativeTransferSelection", episode.url) : episode.url;
        Cms.Episode active = a.activeEpisode;
        String aliOwner = ali ? NetdiskStore.getAccountId(NetdiskStore.storeFor(a), drive) : "";
        CloudMediaProxy.AccessGuard authorized =
                () ->
                        MainActivity.activeActivity == a
                                && !a.privateMode
                                && (ali
                                        ? !aliOwner.isEmpty()
                                                && aliOwner.equals(
                                                        NetdiskStore.getAccountId(
                                                                NetdiskStore.storeFor(a), drive))
                                        : grant.equals(
                                                extended
                                                        ? NetdiskCookieSync.getDriveCredential(
                                                                a, drive)
                                                        : nativeHub
                                                                ? NetdiskStore.getCredential(
                                                                        a, drive)
                                                                : NetdiskCookieSync
                                                                        .authorizedSiteAccounts(
                                                                                a, scope)
                                                                        .get(drive)));
        CloudMediaProxy.AccessGuard preOpenCurrent =
                () ->
                        authorized.isCurrent()
                                && !a.isFinishing()
                                && a.generation == ticket
                                && a.playbackResolveSerial == initialSerial
                                && a.activeEpisode == active;
        final boolean saved;
        try {
            PersonalNetdiskLibrary library = new PersonalNetdiskLibrary(a);
            JSONObject file = quark ? null : new JSONObject(selection);
            if ((extended || ali)
                    && (!episode.url.startsWith(MobileShareReader.PREFIX)
                            || !selection.equals(MobileShareReader.decode(episode.url).toString())
                            || !drive.equals(MobileShareReader.key(file.optString("share")))))
                return false;
            saved =
                    extended
                            ? library.hasMobileDestination(file, grant)
                            : ali
                                    ? library.hasAliDestination(file)
                                    : quark
                                            ? library.hasQuarkDestination(selection, size)
                                            : baidu
                                                    ? library.hasBaiduDestination(file, size)
                                                    : library.hasUcDestination(file, size);
        } catch (Exception invalid) {
            return false;
        }
        final boolean defaultCleanup =
                a.mobilePrefs().getBoolean(Prefs.CLOUD_TRANSFER_CLEANUP_DEFAULT, true);
        final boolean alreadyPrompted =
                a.mobilePrefs().getBoolean(Prefs.CLOUD_TRANSFER_PROMPTED, false);
        final boolean autoTransferRemembered =
                alreadyPrompted && a.mobilePrefs().getBoolean(Prefs.CLOUD_TRANSFER_AUTO, true);
        android.widget.Switch cleanup = new android.widget.Switch(a);
        cleanup.setText("播完后删除本次转存的文件");
        cleanup.setTextColor(MobileTheme.of(a).textPrimary);
        cleanup.setTextSize(14);
        cleanup.setMinHeight(a.dp(48));
        cleanup.setPadding(a.dp(12), a.dp(4), a.dp(12), a.dp(4));
        cleanup.setSwitchPadding(a.dp(8));
        cleanup.setBackground(MobileTheme.subtleBg(a, 15));
        cleanup.setChecked(!saved && defaultCleanup);
        Runnable open =
                () -> {
                    if (!saved && !autoTransferRemembered) {
                        android.content.SharedPreferences.Editor ed =
                                a.mobilePrefs()
                                        .edit()
                                        .putBoolean(Prefs.CLOUD_TRANSFER_PROMPTED, true)
                                        .putBoolean(
                                                Prefs.CLOUD_TRANSFER_CLEANUP_DEFAULT,
                                                cleanup.isChecked());
                        if (!alreadyPrompted) {
                            ed.putBoolean(Prefs.CLOUD_TRANSFER_AUTO, true);
                        }
                        ed.apply();
                    }
                    final boolean removeAfterPlayback =
                            !saved
                                    && (autoTransferRemembered
                                            ? defaultCleanup
                                            : cleanup.isChecked());
                    if (!preOpenCurrent.isCurrent()) return;
                    if (a.playbackLoading != null) {
                        cancelInFlightPlaybackResolve(a);
                    }
                    showPlaybackLoading(a);
                    final int transferSerial = a.playbackResolveSerial;
                    final CloudMediaProxy.AccessGuard current =
                            () ->
                                    authorized.isCurrent()
                                            && !a.isFinishing()
                                            && a.generation == ticket
                                            && a.playbackResolveSerial == transferSerial
                                            && a.activeEpisode == active;
                    String progress = saved ? "正在读取已转存的文件…" : "正在核对并转存所选文件…";
                    if (a.inlinePlayer != null && (a.current == null || !a.current.player))
                        a.inlinePlayer.showInlineLoading(progress);
                    else a.toast(progress);
                    Future<?> transferReq =
                            RequestScope.submit(
                                    PLAYER_RESOLVE,
                                    () -> {
                                        Cms.Episode ready = null;
                                        String reason = "暂未能播放，请到" + label + "核对转存结果";
                                        try {
                                            PersonalNetdiskLibrary library =
                                                    new PersonalNetdiskLibrary(a);
                                            JSONObject file =
                                                    quark ? null : new JSONObject(selection);
                                            PersonalNetdiskLibrary.ResolvedMedia media =
                                                    extended
                                                            ? library.openMobileDestination(
                                                                    file,
                                                                    drive,
                                                                    name,
                                                                    size,
                                                                    grant,
                                                                    current,
                                                                    authorized,
                                                                    !saved)
                                                            : ali
                                                                    ? library.openAliDestination(
                                                                            file, name, size, grant,
                                                                            current, !saved)
                                                                    : quark
                                                                            ? library
                                                                                    .openQuarkDestination(
                                                                                            selection,
                                                                                            name,
                                                                                            size,
                                                                                            grant,
                                                                                            current,
                                                                                            authorized,
                                                                                            !saved)
                                                                            : baidu
                                                                                    ? library
                                                                                            .openBaiduDestination(
                                                                                                    file,
                                                                                                    name,
                                                                                                    size,
                                                                                                    grant,
                                                                                                    current,
                                                                                                    !saved)
                                                                                    : library
                                                                                            .openUcDestination(
                                                                                                    file,
                                                                                                    name,
                                                                                                    size,
                                                                                                    grant,
                                                                                                    current,
                                                                                                    !saved);
                                            if (media != null) {
                                                ready = new Cms.Episode();
                                                ready.name = episode.name;
                                                ready.url = media.playUrl;
                                                ready.headers.putAll(media.headers);
                                                if (ali || "uc".equals(drive))
                                                    media.attachQualities(ready.media);
                                                if (media.proxyLease != null)
                                                    ready.media.put(
                                                            "_cloudLeaseId", media.proxyLease.id);
                                                if (quark) {
                                                    if (media.proxyLease != null
                                                            && media.proxyLease.discImageHint)
                                                        ready.media.put("_isoHint", true);
                                                    if (media.proxyLease == null)
                                                        ready.media.put(
                                                                "mimeType",
                                                                "application/x-mpegURL");
                                                }
                                                if (removeAfterPlayback
                                                        && media.newTransfer != null)
                                                    transfers.put(ready, media.newTransfer);
                                            }
                                        } catch (
                                                PersonalNetdiskLibrary.PersonalCloudException
                                                        failure) {
                                            if (failure.requiresReauth)
                                                reason = label + "网页授权已失效，请在云盘中心重新登录";
                                            else if ("resolve_failed".equals(failure.code))
                                                reason = "已转存，但网盘没有提供播放地址";
                                        } catch (Exception error) {
                                            AppLog.i(
                                                    "CloudPlayback",
                                                    label
                                                            + " transfer unavailable: "
                                                            + error.getClass().getSimpleName());
                                        }
                                        final Cms.Episode resolved = ready;
                                        final String failureMessage = reason;
                                        a.ui.post(
                                                () -> {
                                                    boolean valid = current.isCurrent();
                                                    if (transferSerial == a.playbackResolveSerial)
                                                        clearPlaybackLoading(a);
                                                    if (!valid || resolved == null) {
                                                        CloudMediaProxy.releaseLeaseByIdIfRunning(
                                                                extractEpisodeCloudLeaseId(
                                                                        resolved));
                                                        if (valid)
                                                            failInPlaceSwitch(a, failureMessage);
                                                        return;
                                                    }
                                                    if (removeAfterPlayback
                                                            && !transfers.containsKey(resolved))
                                                        a.toast("网盘未能确认新文件归属，本次转存将保留");
                                                    openPlayer(a, site, video, resolved);
                                                    if (resolved.media.has("_ucLimited")) {
                                                        String source =
                                                                resolved.media.optString(
                                                                        "_ucSourceDimensions");
                                                        a.toast(
                                                                (source.isEmpty()
                                                                                ? "UC 未提供原画"
                                                                                : "UC 原文件 "
                                                                                        + source)
                                                                        + "，当前转码 "
                                                                        + resolved.media.optString(
                                                                                "_ucLimited"));
                                                    }
                                                });
                                    });
                    trackPlaybackResolveRequest(a, transferSerial, ticket, transferReq, 30_000L);
                    a.pageRequests.add(transferReq);
                };
        if (saved || autoTransferRemembered) {
            a.ui.post(open);
            return true;
        }
        String body =
                "分享未提供直接播放地址。可转存至"
                        + label
                        + "根目录下的新 MarcoMovie 文件夹。"
                        + "\n\n"
                        + name.replace("&#39;", "'")
                        + "\n"
                        + PersonalNetdiskLibrary.formatFileSize(size)
                        + "\n\n转存会占用网盘空间。提前退出、播放失败或无法确认文件归属时会保留文件。"
                        + "\n首次确认后将自动记住此设置，后续可在「设置 → 播放与画质」中调整。";
        return MobileBottomSheet.showConfirm(
                        a, "转存到" + label + "后播放？", body, "转存并播放", false, open, cleanup)
                != null;
    }

    static void resolvePlayer(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        MobileFloatingMiniPlayer.closeIfActive(a, true);
        if (s != null
                && MobileDownloads.DOWNLOAD_SITE_KEY.equals(s.key)
                && ep != null
                && ep.url != null
                && ep.url.startsWith("file:")) {
            a.activeLine = line;
            a.activeEpisode = ep;
            if (a.current != null && a.current.player) {
                playerPage(a, s, v, ep);
            } else {
                MainActivity.Screen screen = new MainActivity.Screen(() -> a.playerPage(s, v, ep));
                screen.player = true;
                a.open(screen, true);
            }
            return;
        }
        if (a.playbackLoading != null) {
            cancelInFlightPlaybackResolve(a);
        }
        ++a.biliAuthRequest;
        resolveSelectedEpisode(a, s, v, line, ep);
    }

    private static boolean tryRaceDirectVodSiblingLines(
            final MainActivity a,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Line primaryLine,
            final Cms.Episode primaryEp,
            final String rewrittenPrimaryUrl) {
        if (a == null
                || a.isTvDevice()
                || v == null
                || v.lines == null
                || v.lines.size() <= 1
                || primaryLine == null
                || primaryEp == null) {
            return false;
        }
        if (MobileDetailScreen.wasLineExplicitlyChosenByUser(a, primaryLine)) {
            return false;
        }
        final List<Cms.Line> candLines = new java.util.ArrayList<>();
        final List<Cms.Episode> candEps = new java.util.ArrayList<>();
        final List<FastStreamRacer.Candidate> raceCands = new java.util.ArrayList<>();

        candLines.add(primaryLine);
        candEps.add(primaryEp);
        raceCands.add(new FastStreamRacer.Candidate(0, rewrittenPrimaryUrl, primaryEp.headers));

        for (Cms.Line sibling : v.lines) {
            if (sibling == null || sibling == primaryLine) continue;
            if (raceCands.size() >= FastStreamRacer.MAX_RACE_CANDIDATES) break;
            Cms.Episode match = findMatchingEpisode(sibling, primaryLine, primaryEp);
            if (match == null || match.url == null) continue;
            String rw = LocalProxy.rewrite(match.url);
            if (Cms.isDirectStreamUrl(rw) && !Cms.isNetdiskSharePage(rw) && Cms.isHttp(rw)) {
                int idx = raceCands.size();
                candLines.add(sibling);
                candEps.add(match);
                raceCands.add(new FastStreamRacer.Candidate(idx, rw, match.headers));
            }
        }
        if (raceCands.size() <= 1) {
            return false;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        boolean primaryInDeadCooldown =
                FastStreamRacer.isInDeadCooldown(rewrittenPrimaryUrl, nowElapsed);
        int cachedBest = FastStreamRacer.selectInstantBestCandidateIndex(raceCands, 0, nowElapsed);
        if (cachedBest > 0
                && cachedBest < candLines.size()
                && (primaryInDeadCooldown
                        || FastStreamRacer.peekFreshLatencyMs(
                                        raceCands.get(cachedBest).url, nowElapsed)
                                != null)) {
            Cms.Line winLine = candLines.get(cachedBest);
            Cms.Episode winEp = candEps.get(cachedBest);
            a.activeLine = winLine;
            a.activeEpisode = winEp;
            rememberEpisodeOnBackStack(a, winLine, winEp);
            MobileDetailScreen.syncActiveEpisodeHighlight(a, winLine, winEp);
            openPlayer(a, s, v, winEp);
            return true;
        }
        // Only run the blocking multi-line pre-flight race if the primary URL was recently marked
        // dead; otherwise start the player in 0ms without burning a double TLS handshake + 420ms
        // gate before byte 0.
        if (!primaryInDeadCooldown) {
            return false;
        }
        final int ticket = a.generation;
        final int serial = ++a.playbackResolveSerial;
        FastStreamRacer.executeAsync(
                () -> {
                    FastStreamRacer.ProbeResult win =
                            FastStreamRacer.raceFirstWinner(raceCands, 420L, null);
                    final int chosenIdx =
                            (win != null
                                            && win.ok
                                            && win.index >= 0
                                            && win.index < candLines.size())
                                    ? win.index
                                    : 0;
                    a.ui.post(
                            () -> {
                                if (a.isFinishing()
                                        || ticket != a.generation
                                        || serial != a.playbackResolveSerial) {
                                    return;
                                }
                                Cms.Line winLine = candLines.get(chosenIdx);
                                Cms.Episode winEp = candEps.get(chosenIdx);
                                if (chosenIdx > 0) {
                                    a.activeLine = winLine;
                                    a.activeEpisode = winEp;
                                    rememberEpisodeOnBackStack(a, winLine, winEp);
                                    MobileDetailScreen.syncActiveEpisodeHighlight(
                                            a, winLine, winEp);
                                }
                                openPlayer(a, s, v, winEp);
                            });
                });
        return true;
    }

    private static void offerBiliPlayback(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Cms.Line line,
            Cms.Episode ep,
            boolean denied) {
        final int page = a.generation;
        final MobileInlinePlayer inline = a.inlinePlayer;
        final int choice = a.biliAuthRequest;
        if (inline != null) inline.showAccountWaiting();
        Runnable resume =
                () -> {
                    if (a.isFinishing()
                            || a.generation != page
                            || choice != a.biliAuthRequest
                            || a.activeLine != line
                            || a.activeEpisode != ep
                            || a.inlinePlayer != inline) return;
                    resolveSelectedEpisode(a, site, video, line, ep);
                };
        Runnable guest =
                () -> {
                    a.biliGuestGeneration = page;
                    a.biliGuestLine = new java.lang.ref.WeakReference<>(line);
                    resume.run();
                };
        BiliPlayback.offer(
                a,
                site,
                ep,
                denied,
                resume,
                guest,
                () -> {
                    if (a.generation == page
                            && a.activeLine == line
                            && a.activeEpisode == ep
                            && inline != null
                            && a.inlinePlayer == inline) inline.showResolveFailure("可以重试本集或选择其他线路");
                });
    }

    private static void resolveSelectedEpisode(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        if (a.miniMode) {
            a.changingMiniEpisode = true;
            showEpisodeDetails(a, s, v);
        }
        a.activeLine = line;
        a.activeEpisode = ep;
        if (a.resumeAt == 0) {
            CrossSourceHistoryMerger.EpisodeResumeMatch savedMatch =
                    lookupSavedBookmarkResult(a, s, v, line, ep);
            if (savedMatch != null && savedMatch.resumePositionMs > 0) {
                a.resumeAt = savedMatch.resumePositionMs;
                if (savedMatch.fromCrossSource && savedMatch.resumePositionMs >= 5000) {
                    a.toast("已同步跨源进度 · 从 " + formatTime(savedMatch.resumePositionMs) + " 继续");
                }
            }
        }
        final Cms.Site effectivePrimarySite =
                (line != null && line.playbackSite != null) ? line.playbackSite : s;
        NextEpisodePreloader.PreloadedEntry preloadedHit =
                NextEpisodePreloader.consumeEntryIfFresh(
                        s, line, ep, SystemClock.elapsedRealtime());
        if (preloadedHit != null
                && preloadedHit.resolvedEpisode != null
                && Cms.isMedia(preloadedHit.resolvedEpisode.url)) {
            PENDING_PRELOADED_ENTRIES.put(preloadedHit.resolvedEpisode, preloadedHit);
            openPlayer(a, s, v, preloadedHit.resolvedEpisode);
            return;
        }
        if (effectivePrimarySite.supported()) {
            String rewrittenEpUrl = LocalProxy.rewrite(ep.url);
            String cleanPath =
                    rewrittenEpUrl == null
                            ? ""
                            : rewrittenEpUrl.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            boolean declaredParser =
                    ExternalParserResolver.declaredParserLine(
                            playbackConfig(a, effectivePrimarySite),
                            line != null ? line.rawName() : "");
            boolean looksLikeWebPage =
                    cleanPath.endsWith(".html")
                            || cleanPath.endsWith(".htm")
                            || cleanPath.endsWith(".shtml")
                            || cleanPath.contains("/share/")
                            || Cms.isNetdiskSharePage(rewrittenEpUrl)
                            || PanSearchSupport.isPushUrl(rewrittenEpUrl)
                            || ExternalParserResolver.isKnownVipPageUrl(rewrittenEpUrl)
                            || declaredParser;
            if ((Cms.isDirectStreamUrl(rewrittenEpUrl) && !Cms.isNetdiskSharePage(rewrittenEpUrl))
                    || (!effectivePrimarySite.requiresParser
                            && Cms.isMedia(rewrittenEpUrl)
                            && !looksLikeWebPage)) {
                MobileDetailScreen.pauseBackgroundRouteWavesForPlayback();
                if (tryRaceDirectVodSiblingLines(a, s, v, line, ep, rewrittenEpUrl)) {
                    return;
                }
                openPlayer(a, s, v, ep);
                return;
            }
            if (!PanSearchSupport.isShareOrPushTarget(rewrittenEpUrl)) {
                if (!declaredParser
                        && !BiliPlayback.matches(s, line, ep)
                        && v != null
                        && v.lines != null) {
                    for (Cms.Line sibling : v.lines) {
                        if (sibling == line) continue;
                        Cms.Episode match = findMatchingEpisode(sibling, line, ep);
                        if (match != null
                                && Cms.isDirectStreamUrl(LocalProxy.rewrite(match.url))
                                && !Cms.isNetdiskSharePage(LocalProxy.rewrite(match.url))) {
                            a.activeLine = sibling;
                            a.activeEpisode = match;
                            rememberEpisodeOnBackStack(a, sibling, match);
                            openPlayer(a, s, v, match);
                            return;
                        }
                    }
                }
                resolveCmsWithParser(a, s, v, ep, effectivePrimarySite.playUrl);
                return;
            }
        }
        if (a.playbackLoading != null) {
            cancelInFlightPlaybackResolve(a);
        }
        showPlaybackLoading(a);
        if (SourceController.isConfigOrNetdiskSite(s)) {
            PluginDialogStyler.allowInteractivePluginUi();
            PluginDialogStyler.watch(a);
        }
        final int serial = a.playbackResolveSerial, ticket = a.generation;
        final boolean explicitUserLineChoice =
                !a.historyFallbackInFlight
                        && MobileDetailScreen.wasLineExplicitlyChosenByUser(a, line);
        Future<?> request =
                RequestScope.submit(
                        PLAYER_RESOLVE,
                        () -> {
                            try {
                                Cms.Site targetSite = effectivePrimarySite;
                                Cms.Line chosenLine = line;
                                Cms.Episode chosenEp = ep;
                                int preferredEpIdx =
                                        (line != null && line.episodes != null && ep != null)
                                                ? Math.max(0, line.episodes.indexOf(ep))
                                                : 0;
                                String targetFlag = line != null ? line.rawName() : "";
                                String targetId = ep.url != null ? ep.url : "";
                                java.util.Set<String> visitedPushTargets =
                                        new java.util.LinkedHashSet<>();
                                JSONObject result = null;
                                Cms.Episode resolvedCandidate = null;
                                Exception primaryError = null;
                                try {
                                    if (PanSearchSupport.isShareOrPushTarget(targetId)) {
                                        PushPlayerAttempt pushed =
                                                resolveShareOrPushTarget(
                                                        a,
                                                        targetSite,
                                                        chosenEp,
                                                        preferredEpIdx,
                                                        targetId,
                                                        visitedPushTargets,
                                                        0);
                                        if (pushed != null) {
                                            targetSite = pushed.site;
                                            result = pushed.result;
                                            resolvedCandidate = pushed.episode;
                                        }
                                    }
                                    if (resolvedCandidate == null && !targetSite.supported()) {
                                        result =
                                                new JSONObject(
                                                        SourceController.engineForPlayback(
                                                                        a, targetSite)
                                                                .player(targetFlag, targetId));
                                        resolvedCandidate =
                                                MediaOptions.episode(targetSite, chosenEp, result);
                                        String postUrl =
                                                resolvedCandidate.url == null
                                                        ? ""
                                                        : resolvedCandidate.url.trim();
                                        if (PanSearchSupport.isShareOrPushTarget(postUrl)) {
                                            PushPlayerAttempt pushed =
                                                    resolveShareOrPushTarget(
                                                            a,
                                                            targetSite,
                                                            chosenEp,
                                                            preferredEpIdx,
                                                            postUrl,
                                                            visitedPushTargets,
                                                            0);
                                            if (pushed != null) {
                                                targetSite = pushed.site;
                                                result = pushed.result;
                                                resolvedCandidate = pushed.episode;
                                            }
                                        }
                                    }
                                } catch (Exception e) {
                                    primaryError = e;
                                }

                                String primaryCandUrl =
                                        resolvedCandidate == null || resolvedCandidate.url == null
                                                ? ""
                                                : resolvedCandidate.url.trim();
                                boolean primaryPlayable =
                                        !primaryCandUrl.isEmpty()
                                                && !Cms.isNetdiskSharePage(primaryCandUrl)
                                                && !PanSearchSupport.isPushUrl(primaryCandUrl)
                                                && (Cms.isMedia(primaryCandUrl)
                                                        || primaryCandUrl.startsWith("magnet:?")
                                                        || (result != null
                                                                && (result.optInt("parse", 0) != 0
                                                                        || result.optInt("jx", 0)
                                                                                != 0)));
                                JSONObject ucFile = null;
                                if (result != null
                                        && result.optBoolean("ucSharePlaceholder")
                                        && effectivePrimarySite == targetSite
                                        && line != null
                                        && "csp_WoGGGuard".equalsIgnoreCase(targetSite.api)
                                        && "uc"
                                                .equals(
                                                        NetdiskStore.detectDriveKeyFromLineName(
                                                                line.rawName()))) {
                                    try {
                                        ucFile = new JSONObject(targetId);
                                    } catch (org.json.JSONException ignored) {
                                    }
                                }
                                if (!primaryPlayable
                                        && v != null
                                        && v.lines != null
                                        && v.lines.size() > 1
                                        && !BiliPlayback.authError(
                                                s, line, ep, pluginMessage(result))
                                        && !(result != null
                                                && result.optInt("code", 0) == -101
                                                && BiliPlayback.matches(s, line, ep))
                                        && !(primaryError != null
                                                && BiliPlayback.authError(
                                                        s, line, ep, primaryError.getMessage()))
                                        && (ucFile != null
                                                || !looksLikeNetdiskLine(s, line, targetId)
                                                || canFailoverUnconfiguredNetdiskLine(
                                                        a,
                                                        s,
                                                        line,
                                                        targetId,
                                                        explicitUserLineChoice))) {
                                    int altAttempts = 0;
                                    for (Cms.Line altLine : v.lines) {
                                        if (Thread.currentThread().isInterrupted()
                                                || serial != a.playbackResolveSerial
                                                || ticket != a.generation) {
                                            return;
                                        }
                                        if (altLine == null
                                                || altLine == line
                                                || altLine.episodes.isEmpty()) {
                                            continue;
                                        }
                                        Cms.Episode altEp =
                                                ucFile == null
                                                        ? findMatchingEpisode(altLine, line, ep)
                                                        : matchUcShareFile(altLine, ucFile);
                                        if (altEp == null || altEp.url == null) continue;
                                        if (ucFile == null
                                                && looksLikeNetdiskLine(s, altLine, altEp.url)
                                                && !isConfiguredNetdiskAltLine(
                                                        a, s, altLine, altEp.url)) continue;
                                        if (++altAttempts > 2) break;
                                        try {
                                            Cms.Site altSite =
                                                    altLine.playbackSite != null
                                                            ? altLine.playbackSite
                                                            : s;
                                            JSONObject altRes =
                                                    new JSONObject(
                                                            SourceController.engineForPlayback(
                                                                            a, altSite)
                                                                    .player(
                                                                            altLine.rawName(),
                                                                            altEp.url));
                                            Cms.Episode altResolved =
                                                    MediaOptions.episode(altSite, altEp, altRes);
                                            String altUrl =
                                                    altResolved.url == null
                                                            ? ""
                                                            : altResolved.url.trim();
                                            if (!altUrl.isEmpty()
                                                    && !Cms.isNetdiskSharePage(altUrl)
                                                    && !PanSearchSupport.isPushUrl(altUrl)
                                                    && (Cms.isMedia(altUrl)
                                                            || altUrl.startsWith("magnet:?")
                                                            || altRes.optInt("parse", 0) != 0
                                                            || altRes.optInt("jx", 0) != 0)) {
                                                targetSite = altSite;
                                                result = altRes;
                                                resolvedCandidate = altResolved;
                                                chosenLine = altLine;
                                                chosenEp = altEp;
                                                primaryError = null;
                                                break;
                                            }
                                        } catch (Exception ignored) {
                                        }
                                    }
                                }
                                if (primaryError != null && resolvedCandidate == null) {
                                    throw primaryError;
                                }
                                final JSONObject finalResult =
                                        result != null ? result : new JSONObject();
                                final Cms.Episode resolved =
                                        resolvedCandidate != null
                                                ? resolvedCandidate
                                                : MediaOptions.episode(
                                                        targetSite, chosenEp, finalResult);
                                final Cms.Site resolverSite = targetSite;
                                final Cms.Line finalLine = chosenLine;
                                final Cms.Episode finalEp = chosenEp;
                                final boolean switchedLine =
                                        chosenLine != line && chosenLine != null;
                                a.ui.post(
                                        () -> {
                                            if (serial != a.playbackResolveSerial
                                                    || ticket != a.generation
                                                    || a.isFinishing()) {
                                                JSONObject unused =
                                                        resolved.media.optJSONObject("embySession");
                                                if (unused != null
                                                        && s != null
                                                        && s.api != null
                                                        && s.api.startsWith(
                                                                MobileEmbyLibrary.PREFIX))
                                                    try {
                                                        MobileEmbyAccounts.open(a, s.api)
                                                                .track(unused)
                                                                .stop(0);
                                                    } catch (Exception ignored) {
                                                    }
                                                return;
                                            }
                                            try {
                                                if (switchedLine) {
                                                    a.activeLine = finalLine;
                                                    a.activeEpisode = finalEp;
                                                    a.toast("当前线路响应异常，已自动切换至 " + finalLine.name);
                                                }
                                                String url =
                                                        resolved.url == null
                                                                ? ""
                                                                : resolved.url.trim();
                                                String authMessage = pluginMessage(finalResult);
                                                if (BiliPlayback.authError(
                                                                s, finalLine, finalEp, authMessage)
                                                        || (finalResult.optInt("code", 0) == -101
                                                                && BiliPlayback.matches(
                                                                        s, finalLine, finalEp))) {
                                                    clearPlaybackLoading(a);
                                                    a.changingMiniEpisode = false;
                                                    offerBiliPlayback(
                                                            a, s, v, finalLine, finalEp, true);
                                                    return;
                                                }
                                                if (PanSearchSupport.isShareOrPushTarget(url)) {
                                                    url = "";
                                                    resolved.url = "";
                                                    if (finalResult
                                                            .optString("msg", "")
                                                            .isEmpty()) {
                                                        finalResult.put(
                                                                "msg",
                                                                "该网盘分享链接暂无法解析，请确认已配置对应网盘账号或切换其他线路");
                                                    }
                                                }
                                                if (url.isEmpty() && finalEp.url != null) {
                                                    String fallbackEpUrl =
                                                            LocalProxy.rewrite(finalEp.url.trim());
                                                    if ((!Cms.isNetdiskSharePage(fallbackEpUrl)
                                                                    && !PanSearchSupport.isPushUrl(
                                                                            fallbackEpUrl)
                                                                    && Cms.isMedia(fallbackEpUrl))
                                                            || fallbackEpUrl.startsWith(
                                                                    "magnet:?")) {
                                                        url = fallbackEpUrl;
                                                        resolved.url = fallbackEpUrl;
                                                    }
                                                }
                                                int parseFlag = finalResult.optInt("parse", 0);
                                                int jxFlag = finalResult.optInt("jx", 0);
                                                Cms.Config sourceConfig =
                                                        playbackConfig(a, resolverSite);
                                                if (ExternalParserResolver.inferMissingParserFlag(
                                                        finalResult,
                                                        url,
                                                        sourceConfig,
                                                        finalLine != null
                                                                ? finalLine.rawName()
                                                                : "")) {
                                                    parseFlag = 1;
                                                }
                                                if (parseFlag != 0 || jxFlag != 0) {
                                                    String playPrefix =
                                                            Cms.optSafeString(
                                                                            finalResult,
                                                                            "playUrl",
                                                                            s.playUrl == null
                                                                                    ? ""
                                                                                    : s.playUrl)
                                                                    .trim();
                                                    List<Cms.Parse> cfgParses =
                                                            sourceConfig != null
                                                                    ? sourceConfig.parses
                                                                    : java.util.Collections
                                                                            .<Cms.Parse>emptyList();
                                                    boolean needsJsonParser =
                                                            ExternalParserResolver
                                                                    .shouldRouteThroughExternalParsers(
                                                                            parseFlag,
                                                                            jxFlag,
                                                                            playPrefix,
                                                                            resolved.url,
                                                                            cfgParses);
                                                    if (needsJsonParser) {
                                                        clearPlaybackLoading(a);
                                                        resolveCmsWithParser(
                                                                a, s, v, resolved, playPrefix);
                                                        return;
                                                    }
                                                    resolveWebPage(a, s, v, resolved, playPrefix);
                                                    return;
                                                }
                                                clearPlaybackLoading(a);
                                                if (url.isEmpty()) {
                                                    a.changingMiniEpisode = false;
                                                    if (SourceController.isConfigOrNetdiskSite(s)) {
                                                        String rawPlayJson = finalResult.toString();
                                                        if (ConfigActionDialog.tryShowFromPayload(
                                                                a, s, rawPlayJson, 0)) {
                                                            failInPlaceSwitchQuiet(
                                                                    a, "请在弹窗中完成配置后重试");
                                                            return;
                                                        }
                                                        String cfgMsg =
                                                                Cms.optSafeString(
                                                                                finalResult,
                                                                                "msg",
                                                                                Cms.optSafeString(
                                                                                        finalResult,
                                                                                        "message",
                                                                                        ""))
                                                                        .trim();
                                                        if (!cfgMsg.isEmpty()
                                                                && !SourceController
                                                                        .isInternalActionCode(
                                                                                cfgMsg,
                                                                                finalEp.url)) {
                                                            failInPlaceSwitchQuiet(a, cfgMsg);
                                                            a.notice(cfgMsg);
                                                        } else {
                                                            failInPlaceSwitchQuiet(
                                                                    a, "当前操作已完成，如需播放请重新点击");
                                                        }
                                                        if (!a.privateMode) {
                                                            NetdiskCookieSync.syncAllSourcesAsync(
                                                                    a, false, null);
                                                        }
                                                        SourceController
                                                                .refreshCurrentConfigCategory(a, s);
                                                        return;
                                                    }
                                                    if (finalResult.optBoolean(
                                                            "ucSharePlaceholder")) {
                                                        String message =
                                                                finalResult.optString("msg");
                                                        if (offerCloudTransfer(
                                                                a,
                                                                s,
                                                                v,
                                                                resolverSite,
                                                                finalEp,
                                                                finalResult,
                                                                "uc"))
                                                            failInPlaceSwitchQuiet(a, message);
                                                        else failInPlaceSwitch(a, message);
                                                        return;
                                                    }
                                                    String managedDrive =
                                                            finalResult.optString(
                                                                    "mobileCopyDrive");
                                                    if (MobileShareCopy.supported(managedDrive)
                                                            && offerCloudTransfer(
                                                                    a,
                                                                    s,
                                                                    v,
                                                                    resolverSite,
                                                                    finalEp,
                                                                    finalResult,
                                                                    managedDrive)) {
                                                        failInPlaceSwitchQuiet(
                                                                a, finalResult.optString("msg"));
                                                        return;
                                                    }
                                                    if (finalResult.has("aliFileName")
                                                            && offerCloudTransfer(
                                                                    a,
                                                                    s,
                                                                    v,
                                                                    resolverSite,
                                                                    finalEp,
                                                                    finalResult,
                                                                    "ali")) {
                                                        failInPlaceSwitchQuiet(
                                                                a, finalResult.optString("msg"));
                                                        return;
                                                    }
                                                    if (finalResult.has("quarkFileName")
                                                            && offerCloudTransfer(
                                                                    a,
                                                                    s,
                                                                    v,
                                                                    resolverSite,
                                                                    finalEp,
                                                                    finalResult,
                                                                    "quark")) {
                                                        failInPlaceSwitchQuiet(
                                                                a, finalResult.optString("msg"));
                                                        return;
                                                    }
                                                    if (finalResult.optBoolean(
                                                                    "baiduWebUnavailable")
                                                            && !a.privateMode
                                                            && finalEp != null) {
                                                        failInPlaceSwitch(
                                                                a, finalResult.optString("msg"));
                                                        return;
                                                    }
                                                    if (finalResult.has("baiduFileName")
                                                            && offerCloudTransfer(
                                                                    a,
                                                                    s,
                                                                    v,
                                                                    resolverSite,
                                                                    finalEp,
                                                                    finalResult,
                                                                    "baidu")) {
                                                        failInPlaceSwitchQuiet(
                                                                a, finalResult.optString("msg"));
                                                        return;
                                                    }
                                                    if (tryHistoryCrossSourceFailover(
                                                            a, s, a.resumeAt, "原片源未返回有效播放地址")) {
                                                        return;
                                                    }
                                                    String spiderMsg =
                                                            Cms.optSafeString(
                                                                            finalResult,
                                                                            "msg",
                                                                            Cms.optSafeString(
                                                                                    finalResult,
                                                                                    "message",
                                                                                    Cms
                                                                                            .optSafeString(
                                                                                                    finalResult,
                                                                                                    "tip",
                                                                                                    "")))
                                                                    .trim();
                                                    if (looksLikeNetdiskLine(
                                                            s, finalLine, finalEp.url)) {
                                                        logNetdiskResolve(
                                                                resolverSite, finalResult, "empty");
                                                        offerPlayerNetdiskQrRetry(
                                                                a,
                                                                s,
                                                                resolverSite,
                                                                v,
                                                                finalLine,
                                                                finalEp,
                                                                finalResult,
                                                                spiderMsg.isEmpty()
                                                                        ? "该网盘线路需要扫码授权，扫码完成后将自动同步配置中心并继续当前线路播放。"
                                                                        : spiderMsg);
                                                    } else if (!spiderMsg.isEmpty()) {
                                                        failInPlaceSwitch(a, spiderMsg);
                                                    } else {
                                                        failInPlaceSwitch(
                                                                a, "当前线路未返回有效播放地址，请点击右上角 ⇄ 切换其他线路");
                                                    }
                                                    return;
                                                }
                                                if (!Cms.isMedia(url)
                                                        && !url.startsWith("magnet:?")) {
                                                    a.changingMiniEpisode = false;
                                                    if (looksLikeNetdiskLine(s, finalLine, url)) {
                                                        logNetdiskResolve(
                                                                s, finalResult, "unsupported");
                                                        offerPlayerNetdiskQrRetry(
                                                                a,
                                                                s,
                                                                resolverSite,
                                                                v,
                                                                finalLine,
                                                                finalEp,
                                                                finalResult,
                                                                "该网盘线路需要扫码授权，扫码完成后将自动同步配置中心并继续播放。");
                                                    } else {
                                                        failInPlaceSwitch(
                                                                a, "来源返回的播放协议暂不支持，请切换其他线路");
                                                    }
                                                    return;
                                                }
                                                openPlayer(a, s, v, resolved);
                                            } catch (Exception error) {
                                                AppLog.w(
                                                        "PlaybackController",
                                                        "parse player response failed",
                                                        error);
                                                a.changingMiniEpisode = false;
                                                clearPlaybackLoading(a);
                                                failInPlaceSwitch(a, "解析失败：播放信息无法读取，请重试");
                                            }
                                        });
                            } catch (Throwable error) {
                                AppLog.w("PlaybackController", "engine.player failed", error);
                                a.ui.post(
                                        () -> {
                                            if (serial != a.playbackResolveSerial
                                                    || ticket != a.generation) return;
                                            a.changingMiniEpisode = false;
                                            clearPlaybackLoading(a);
                                            if (BiliPlayback.authError(
                                                    s, line, ep, error.getMessage())) {
                                                offerBiliPlayback(a, s, v, line, ep, true);
                                                return;
                                            }
                                            if (tryHistoryCrossSourceFailover(
                                                    a, s, a.resumeAt, "原片源解析失败")) {
                                                return;
                                            }
                                            String rawEpUrl =
                                                    ep != null && ep.url != null ? ep.url : "";
                                            if (looksLikeNetdiskLine(s, line, rawEpUrl)
                                                    && !isConfiguredNetdiskAltLine(
                                                            a, s, line, rawEpUrl)) {
                                                offerPlayerNetdiskQrRetry(
                                                        a,
                                                        s,
                                                        effectivePrimarySite,
                                                        v,
                                                        line,
                                                        ep,
                                                        new JSONObject(),
                                                        "该网盘线路需要登录授权，登录完成后将自动同步并继续播放。");
                                                return;
                                            }
                                            failInPlaceSwitch(
                                                    a,
                                                    SourceController.stageMessage("解析失败", error));
                                        });
                            }
                        });
        trackPlaybackResolveRequest(a, serial, ticket, request);
        a.pageRequests.add(request);
    }

    private static String pluginMessage(JSONObject result) {
        if (result == null) return "";
        return result.optString("msg")
                + " "
                + result.optString("message")
                + " "
                + result.optString("tip");
    }

    private static void logNetdiskResolve(Cms.Site site, JSONObject result, String stage) {
        String api =
                site != null && site.api != null && site.api.matches("csp_[A-Za-z0-9_]{1,72}")
                        ? site.api
                        : "other";
        String message = pluginMessage(result).toLowerCase(java.util.Locale.ROOT);
        AppLog.i(
                "CloudPlayback",
                "adapter="
                        + api
                        + " result="
                        + stage
                        + " code="
                        + result.optInt("code", 0)
                        + " status="
                        + result.optInt("status", 0)
                        + " urlField="
                        + result.has("url")
                        + " message="
                        + !message.trim().isEmpty()
                        + " auth="
                        + (message.contains("扫码")
                                || message.contains("登录")
                                || message.contains("cookie")
                                || message.contains("unauthorized"))
                        + " missing="
                        + (message.contains("失效")
                                || message.contains("不存在")
                                || message.contains("删除")));
    }

    private static String extractEmbeddedStreamUrl(String baseUrl, String body) {
        if (body == null || body.isEmpty()) return "";
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile(
                                "(?:const|var|let)?\\s*(?:url|main|playurl|src|vid)\\s*[:=]\\s*[\"']([^\"']+\\.(?:m3u8|mp4)(?:\\?[^\"']*)?)[\"']",
                                java.util.regex.Pattern.CASE_INSENSITIVE)
                        .matcher(body);
        if (!m.find()) {
            m =
                    java.util.regex.Pattern.compile(
                                    "[\"']((?:https?:)?//[^\"']+\\.(?:m3u8|mp4)(?:\\?[^\"']*)?|/[^\"'\\s<>]+\\.(?:m3u8|mp4)(?:\\?[^\"'\\s<>]*)?)[\"']",
                                    java.util.regex.Pattern.CASE_INSENSITIVE)
                            .matcher(body);
            if (!m.find()) return "";
        }
        String found = m.group(1).trim().replace("\\/", "/");
        if (found.isEmpty()) return "";
        try {
            if (found.startsWith("//")) return "https:" + found;
            if (Cms.isHttp(found)) return found;
            if (baseUrl != null && Cms.isHttp(baseUrl)) {
                return new java.net.URI(baseUrl).resolve(found).toString();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static boolean canFailoverUnconfiguredNetdiskLine(
            MainActivity a, Cms.Site s, Cms.Line line, String url, boolean explicitUserLineChoice) {
        if (a == null || s == null || s.isNetdiskSite()) return false;
        if (explicitUserLineChoice) return false;
        String drive = detectNetdiskDriveFromLine(s, line, url);
        if (drive.isEmpty()) return true;
        try {
            return !AccountPanel.isDriveLoggedIn(a, drive);
        } catch (Throwable ignored) {
            return !NetdiskStore.isLoggedIn(a, drive);
        }
    }

    static boolean canAutoHopToLine(
            MainActivity a, Cms.Site s, Cms.Line candLine, Cms.Episode candEp) {
        if (candLine == null || candEp == null) return false;
        String u = candEp.url == null ? "" : candEp.url;
        if (!looksLikeNetdiskLine(s, candLine, u)) return true;
        return isConfiguredNetdiskAltLine(a, s, candLine, u);
    }

    private static boolean isConfiguredNetdiskAltLine(
            MainActivity a, Cms.Site s, Cms.Line altLine, String altUrl) {
        if (a == null) return false;
        String drive = detectNetdiskDriveFromLine(s, altLine, altUrl);
        if (drive.isEmpty()) return false;
        try {
            return AccountPanel.isDriveLoggedIn(a, drive);
        } catch (Throwable ignored) {
            return NetdiskStore.isLoggedIn(a, drive);
        }
    }

    static boolean isExplicitDirectLineLabel(Cms.Line line) {
        if (line == null) return false;
        String raw =
                ((line.name == null ? "" : line.name) + " " + line.rawName())
                        .toLowerCase(java.util.Locale.ROOT);
        return raw.contains("直连")
                || raw.contains("秒播")
                || raw.contains("在线")
                || raw.contains("切片")
                || raw.contains("m3u8")
                || raw.contains("hls");
    }

    static String detectNetdiskDriveFromLine(Cms.Site s, Cms.Line line, String url) {
        String provider = NetdiskStore.detectDriveKeyFromEpisodeUrl(url);
        if (provider.isEmpty() && url != null && url.startsWith("push://"))
            provider = NetdiskStore.detectDriveKeyFromEpisodeUrl(url.substring(7));
        if (!provider.isEmpty()) return provider;
        if (NetdiskStore.hasExplicitDirectMediaUrl(line)) return "";
        if (NetdiskStore.isExtendedNetdiskLine(line)) {
            return NetdiskStore.detectExtendedLineDriveKey(line);
        }
        provider = NetdiskStore.detectLineDriveKey(line);
        if (!provider.isEmpty() || s == null) return provider;
        if (isExplicitDirectLineLabel(line)) return "";
        if (s.isNetdiskSite() || Cms.Site.looksLikeNetdiskShareId(url)) {
            return NetdiskStore.detectDriveKeyFromLineName(s.name);
        }
        return "";
    }

    static boolean netdiskLoginRequired(JSONObject result) {
        if (result == null) return false;
        String message = pluginMessage(result).toLowerCase(java.util.Locale.ROOT);
        return result.optInt("code") == 401
                || result.optInt("status") == 401
                || message.contains("未登录")
                || message.contains("请登录")
                || message.contains("重新登录")
                || message.contains("登录已过期")
                || message.contains("扫码授权")
                || message.contains("扫码超时")
                || message.contains("unauthorized")
                || message.contains("login required");
    }

    static String netdiskSourceFailure(JSONObject result, String drive) {
        String message = "";
        for (String field : new String[] {"msg", "message", "tip"}) {
            if (result != null && !result.isNull(field) && result.opt(field) instanceof String) {
                message = result.optString(field).trim();
                if (!message.isEmpty()) break;
            }
        }
        String prefix = NetdiskStore.displayName(drive) + "线路";
        if (message.isEmpty()) return prefix + "未返回可播放地址，请重试或切换线路";
        message =
                AppLog.sanitize(message)
                        .replaceAll("(?i)https?://\\S+", "…")
                        .replaceAll("[A-Za-z0-9_+/%=-]{20,}", "…")
                        .replaceAll("\\p{Cntrl}", " ")
                        .trim();
        return prefix + "提示：" + message.substring(0, Math.min(message.length(), 120));
    }

    private static void offerPlayerNetdiskQrRetry(
            final MainActivity a,
            final Cms.Site s,
            final Cms.Site resolverSite,
            final Cms.Video v,
            final Cms.Line line,
            final Cms.Episode ep,
            final JSONObject result,
            final String reason) {
        if (a == null || a.isFinishing()) return;
        if (a.isTvDevice()) {
            failInPlaceSwitch(a, reason);
            return;
        }
        final String drive =
                detectNetdiskDriveFromLine(resolverSite, line, ep != null ? ep.url : "");
        if (drive.isEmpty()) {
            failInPlaceSwitch(a, "未能识别该线路所属网盘，请在云盘中心检查来源账号。");
            return;
        }
        boolean driveLogged = false;
        try {
            driveLogged = AccountPanel.isDriveLoggedIn(a, drive);
        } catch (Throwable ignored) {
            driveLogged = NetdiskStore.isLoggedIn(a, drive);
        }
        if (driveLogged) {
            String scope =
                    NetdiskCookieSync.siteScope(playbackConfig(a, resolverSite), resolverSite);
            if (a.privateMode
                    || PanSearchHub.isManagedSite(resolverSite)
                    || !NetdiskStore.DEFAULT_ORDER.contains(drive)
                    || NetdiskCookieSync.hasPlaybackGrant(
                            NetdiskCookieSync.authorizedSiteAccounts(a, scope), drive)) {
                failInPlaceSwitch(a, netdiskSourceFailure(result, drive));
                return;
            }
            failInPlaceSwitchQuiet(a, NetdiskStore.displayName(drive) + "线路需同步凭据后重试");
            int generation = a.generation;
            MobileBottomSheet.showConfirm(
                    a,
                    NetdiskStore.displayName(drive) + "线路未能播放",
                    "本机已有此网盘账号，可将已保存的网盘凭据同步到已添加的订阅源后重试。如授权已过期，可在云盘中心重新登录。",
                    "同步并重试",
                    false,
                    () ->
                            NetdiskCookieSync.syncAllSourcesAsync(
                                    a,
                                    playbackConfig(a, resolverSite),
                                    false,
                                    true,
                                    report -> {
                                        if (a.generation != generation) return;
                                        if (report != null
                                                && report.driveCount > 0
                                                && !a.privateMode
                                                && NetdiskCookieSync.hasPlaybackGrant(
                                                        NetdiskCookieSync.authorizedSiteAccounts(
                                                                a, scope),
                                                        drive)) resolvePlayer(a, s, v, line, ep);
                                        else a.toast("同步失败，请检查云盘账号");
                                    }));
            return;
        }
        failInPlaceSwitchQuiet(a, "需要登录" + NetdiskStore.displayName(drive) + "，也可切换其他线路或点击重试");
        if (!NetdiskStore.DEFAULT_ORDER.contains(drive)) {
            MobileBottomSheet.showConfirm(
                    a,
                    "需要配置" + NetdiskStore.displayName(drive),
                    reason,
                    "前往订阅配置中心",
                    false,
                    () -> MobileRootShell.openSubscriptionConfigCenter(a, a.mobileShell));
            return;
        }
        MobileBottomSheet.showConfirm(
                a,
                "需要登录" + NetdiskStore.displayName(drive),
                reason,
                "扫码登录并续播",
                false,
                () ->
                        PersonalNetdiskBrowser.showQrLoginSheet(
                                a,
                                drive,
                                true,
                                () -> {
                                    a.toast("登录完成，正在继续原线路播放…");
                                    resolvePlayer(a, s, v, line, ep);
                                }));
    }

    static void resolveCmsWithParser(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode ep, String preferredPrefix) {
        if (a.playbackLoading != null) {
            cancelInFlightPlaybackResolve(a);
        }
        showPlaybackLoading(a);
        if (SourceController.isConfigOrNetdiskSite(s)) {
            PluginDialogStyler.allowInteractivePluginUi();
            PluginDialogStyler.watch(a);
        }
        final int serial = a.playbackResolveSerial, ticket = a.generation;
        final String lineFlag = a.activeLine != null ? a.activeLine.rawName() : "";
        Future<?> request =
                RequestScope.submit(
                        PLAYER_RESOLVE,
                        () -> {
                            Cms.Config cfg = playbackConfig(a, s);
                            List<Cms.Parse> allParses =
                                    cfg != null && cfg.parses != null
                                            ? cfg.parses
                                            : java.util.Collections.<Cms.Parse>emptyList();
                            final ExternalParserResolver.ResolutionOutcome outcome =
                                    ExternalParserResolver.executeParserChain(
                                            ep.url,
                                            lineFlag,
                                            preferredPrefix,
                                            allParses,
                                            s.headers,
                                            s.name,
                                            Cms::fetch,
                                            PlaybackController::extractEmbeddedStreamUrl);
                            if (Thread.currentThread().isInterrupted()) return;
                            a.ui.post(
                                    () -> {
                                        if (serial != a.playbackResolveSerial
                                                || ticket != a.generation
                                                || a.isFinishing()) return;
                                        if (ExternalParserResolver.ResolutionOutcome
                                                .KIND_DIRECT_EMBEDDED
                                                .equals(outcome.kind)) {
                                            Cms.Episode directEp = new Cms.Episode();
                                            directEp.name = ep.name;
                                            directEp.url = outcome.url;
                                            directEp.headers.putAll(
                                                    Cms.inheritedHeaders(
                                                            s.api, outcome.url, s.headers));
                                            if (ep.media != null) {
                                                try {
                                                    directEp.media =
                                                            new JSONObject(ep.media.toString());
                                                } catch (Exception ignored) {
                                                    directEp.media = ep.media;
                                                }
                                            }
                                            clearPlaybackLoading(a);
                                            openPlayer(a, s, v, directEp);
                                        } else if (ExternalParserResolver.ResolutionOutcome
                                                        .KIND_JSON_PARSER
                                                        .equals(outcome.kind)
                                                && outcome.rawJson != null) {
                                            try {
                                                Cms.Episode resolved =
                                                        MediaOptions.episode(
                                                                s, ep, outcome.rawJson);
                                                if (resolved.headers.isEmpty()
                                                        && !outcome.headers.isEmpty()) {
                                                    resolved.headers.putAll(outcome.headers);
                                                }
                                                clearPlaybackLoading(a);
                                                openPlayer(a, s, v, resolved);
                                            } catch (Exception parseErr) {
                                                a.changingMiniEpisode = false;
                                                clearPlaybackLoading(a);
                                                failInPlaceSwitch(a, a.message(parseErr));
                                            }
                                        } else if (ExternalParserResolver.ResolutionOutcome
                                                .KIND_WEB_SNIFF
                                                .equals(outcome.kind)) {
                                            Cms.Episode sniffEp = new Cms.Episode();
                                            sniffEp.name = ep.name;
                                            sniffEp.url = outcome.url;
                                            sniffEp.headers.putAll(ep.headers);
                                            Cms.mergeHeaders(sniffEp.headers, outcome.headers);
                                            sniffEp.media = ep.media;
                                            resolveWebPage(a, s, v, sniffEp, "");
                                        } else if (ExternalParserResolver.ResolutionOutcome
                                                .KIND_WEB_PARSER
                                                .equals(outcome.kind)) {
                                            if (!outcome.headers.isEmpty()) {
                                                Cms.mergeHeaders(ep.headers, outcome.headers);
                                            }
                                            resolveWebPage(a, s, v, ep, outcome.webPrefix);
                                        } else if (ExternalParserResolver.ResolutionOutcome
                                                .KIND_DIRECT_URL
                                                .equals(outcome.kind)) {
                                            clearPlaybackLoading(a);
                                            openPlayer(a, s, v, ep);
                                        } else {
                                            a.changingMiniEpisode = false;
                                            clearPlaybackLoading(a);
                                            failInPlaceSwitch(
                                                    a,
                                                    outcome.error.isEmpty()
                                                            ? "此剧集需要外部解析，未找到可用解析接口"
                                                            : outcome.error);
                                        }
                                    });
                        });
        trackPlaybackResolveRequest(a, serial, ticket, request);
        a.pageRequests.add(request);
    }

    static void cancelInFlightPlaybackResolve(MainActivity a) {
        if (a == null) return;
        stopWeb(a);
        if (a.playbackResolveWatchdog != null) {
            a.ui.removeCallbacks(a.playbackResolveWatchdog);
            a.playbackResolveWatchdog = null;
        }
        Future<?> prev = a.playbackResolveFuture;
        a.playbackResolveFuture = null;
        if (prev != null && !prev.isDone()) {
            prev.cancel(true);
        }
        clearPlaybackLoading(a);
    }

    private static void trackPlaybackResolveRequest(
            final MainActivity a, final int serial, final int ticket, final Future<?> request) {
        trackPlaybackResolveRequest(a, serial, ticket, request, PLAYBACK_RESOLVE_TIMEOUT_MS);
    }

    private static void trackPlaybackResolveRequest(
            final MainActivity a,
            final int serial,
            final int ticket,
            final Future<?> request,
            final long timeoutMs) {
        if (a == null || request == null) return;
        if (a.playbackResolveWatchdog != null) {
            a.ui.removeCallbacks(a.playbackResolveWatchdog);
        }
        a.playbackResolveFuture = request;
        Runnable watchdog =
                () -> {
                    if (a.isFinishing()
                            || serial != a.playbackResolveSerial
                            || ticket != a.generation
                            || a.playbackLoading == null) {
                        return;
                    }
                    if (a.appDialog != null && a.appDialog.isShowing()) {
                        return;
                    }
                    if (a.playbackResolveFuture == request && !request.isDone()) {
                        request.cancel(true);
                    }
                    a.changingMiniEpisode = false;
                    clearPlaybackLoading(a);
                    failInPlaceSwitch(a, "解析播放地址超时，请重试本集或点击 ⇄ 切换其他线路");
                };
        a.playbackResolveWatchdog = watchdog;
        a.ui.postDelayed(watchdog, Math.max(5_000L, timeoutMs));
    }

    static void showPlaybackLoading(MainActivity a) {
        boolean showOverlay = a.isTvDevice();
        a.playbackLoadingFocus = showOverlay ? a.getCurrentFocus() : null;
        if (a.markerHost != null) a.markerHost.abort();
        a.playbackLoading = new PlaybackLoading(a);
        a.syncAutoPip();
        if (showOverlay) {
            a.root.addView(a.playbackLoading, new FrameLayout.LayoutParams(-1, -1));
        }
        if (a.playerChrome != null) a.playerChrome.update();
        if (showOverlay) {
            a.playbackLoading.requestFocus();
        }
    }

    static void clearPlaybackLoading(MainActivity a) {
        a.playbackResolveSerial++;
        stopWeb(a);
        if (a.playbackResolveWatchdog != null) {
            a.ui.removeCallbacks(a.playbackResolveWatchdog);
            a.playbackResolveWatchdog = null;
        }
        Future<?> activeReq = a.playbackResolveFuture;
        a.playbackResolveFuture = null;
        if (activeReq != null && !activeReq.isDone()) {
            activeReq.cancel(true);
        }
        if (a.playbackLoading != null) {
            if (a.playbackLoading.getParent() instanceof ViewGroup)
                ((ViewGroup) a.playbackLoading.getParent()).removeView(a.playbackLoading);
            a.playbackLoading = null;
            a.syncAutoPip();
            if (a.playerChrome != null) a.playerChrome.update();
            if (a.playbackLoadingFocus != null && UiCompat.isAttached(a.playbackLoadingFocus))
                a.playbackLoadingFocus.requestFocus();
            a.playbackLoadingFocus = null;
        }
    }

    static void setPendingLiveHandoff(MainActivity a, LivePlayerHandoff next) {
        if (a == null) return;
        LivePlayerHandoff stale = a.pendingLiveHandoff;
        a.pendingLiveHandoff = next;
        if (stale != null && stale != next) {
            String nextCloud = next != null && next.cloudLeaseId != null ? next.cloudLeaseId : "";
            String nextBluray =
                    extractEpisodeBlurayLeaseId(next != null ? next.resolvedEpisode : null);
            cleanupOrphanedLiveHandoff(a, stale, nextCloud, nextBluray);
        }
    }

    static void releaseUnusedPendingLiveHandoff(MainActivity a) {
        releaseUnusedPendingLiveHandoff(a, "", "");
    }

    static void releaseUnusedPendingLiveHandoff(
            MainActivity a, String keepCloudLeaseId, String keepBlurayLeaseId) {
        if (a == null || a.pendingLiveHandoff == null) return;
        LivePlayerHandoff stale = a.pendingLiveHandoff;
        a.pendingLiveHandoff = null;
        cleanupOrphanedLiveHandoff(a, stale, keepCloudLeaseId, keepBlurayLeaseId);
    }

    static String extractEpisodeCloudLeaseId(Cms.Episode ep) {
        return ep != null && ep.media != null ? ep.media.optString("_cloudLeaseId", "").trim() : "";
    }

    static String extractEpisodeBlurayLeaseId(Cms.Episode ep) {
        return ep != null && ep.media != null
                ? ep.media.optString("_blurayLeaseId", "").trim()
                : "";
    }

    static void cleanupOrphanedLiveHandoff(
            MainActivity a,
            LivePlayerHandoff orphan,
            String keepCloudLeaseId,
            String keepBlurayLeaseId) {
        if (orphan == null) return;
        if (orphan.player != null) {
            try {
                detachAllPlayerListeners(orphan.player);
            } catch (Throwable ignored) {
            }
            try {
                orphan.player.setSurface(null);
            } catch (Throwable ignored) {
            }
            try {
                orphan.player.release();
            } catch (Throwable ignored) {
            }
        }
        if (orphan.retainedSurface != null) {
            orphan.retainedSurface.releaseIfUnconsumed();
        }
        String keepCloud = keepCloudLeaseId == null ? "" : keepCloudLeaseId.trim();
        String miniCloud = a != null ? MobileFloatingMiniPlayer.activeCloudLeaseId(a) : "";
        if (orphan.cloudLeaseId != null
                && !orphan.cloudLeaseId.isEmpty()
                && !orphan.cloudLeaseId.equals(keepCloud)
                && !orphan.cloudLeaseId.equals(miniCloud)
                && (a == null || !orphan.cloudLeaseId.equals(a.inlineReturnLeaseId))) {
            PersonalNetdiskBrowser.releaseLeaseById(orphan.cloudLeaseId);
        }
        if (a != null && a.player == null && a.inlinePlayer == null) {
            String safeKeepBluray =
                    keepBlurayLeaseId != null && !keepBlurayLeaseId.trim().isEmpty()
                            ? keepBlurayLeaseId.trim()
                            : (!readInlineReturnBlurayLeaseSafe(a).isEmpty()
                                    ? readInlineReturnBlurayLeaseSafe(a)
                                    : MobileFloatingMiniPlayer.activeBlurayLeaseId(a));
            BlurayIsoProxy.releaseInactiveLeases(a, safeKeepBluray);
        }
    }

    static void openPlayer(MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode e) {
        NextEpisodePreloader.PreloadedEntry preloadedEntry =
                e != null ? PENDING_PRELOADED_ENTRIES.remove(e) : null;
        if (a != null && a.pendingLiveHandoff == null) {
            MobileFloatingMiniPlayer.closeIfActive(a, true);
        }
        if (e.url != null) {
            e.url = e.url.trim();
            if (e.url.startsWith("//")) {
                e.url = "https:" + e.url;
            }
            e.url = MediaOptions.stripInlineHeaders(e.url, e.headers);
            if (e.url.regionMatches(true, 0, "webview://", 0, 10)) {
                releaseUnusedPendingLiveHandoff(a);
                e.url = e.url.substring(10).trim();
                resolveWebPage(a, s, v, e, "");
                return;
            }
            boolean needsProxy =
                    e.url.regionMatches(true, 0, "proxy://", 0, 8) || e.url.contains("/proxy");
            if (!needsProxy && e.media != null) {
                for (String dmCand : MediaOptions.extractDanmakuUrls(e.media)) {
                    if (dmCand.regionMatches(true, 0, "proxy://", 0, 8)
                            || dmCand.contains("/proxy")) {
                        needsProxy = true;
                        break;
                    }
                }
            }
            if (a.config != null && needsProxy) {
                try {
                    a.ensureProxy(a.config);
                } catch (Exception ignored) {
                }
            }
            e.url = LocalProxy.rewrite(e.url);
        }
        if (e.url != null && e.url.startsWith("magnet:?")) {
            releaseUnusedPendingLiveHandoff(a);
            magnetPlayer(a, s, v, e);
            return;
        }
        if (!Cms.isMedia(e.url)) {
            releaseUnusedPendingLiveHandoff(a);
            failInPlaceSwitchQuiet(a, "这条剧集需要解析或使用了特殊协议，基础版尚未支持。");
            a.notice("这条剧集需要解析或使用了特殊协议，基础版尚未支持。");
            return;
        }
        if (EditionImpl.interceptResolvedPlayback(a, s, v, e)) {
            releaseUnusedPendingLiveHandoff(a);
            return;
        }
        if (a.inlinePlayer != null) {
            a.inlinePlayer.detach();
            a.inlinePlayer = null;
        }
        if (a != null
                && a.pendingLiveHandoff == null
                && trySeamlessFullscreenHotSwitch(a, s, v, e, preloadedEntry)) {
            return;
        }
        MainActivity.Screen screen = new MainActivity.Screen(() -> playerPage(a, s, v, e));
        screen.player = true;
        a.open(screen, a.current == null || !a.current.player);
    }

    static void magnetPlayer(MainActivity a, Cms.Site site, Cms.Video video, Cms.Episode episode) {
        a.open(
                new MainActivity.Screen(
                        () -> {
                            a.renderPage(video.title, "MAGNET PLAYBACK");
                            TextView state = a.text("正在获取磁力文件列表…", 17, MainActivity.MUTED);
                            a.body.addView(state);
                            final int ticket = a.generation;
                            try {
                                a.magnetStream =
                                        MagnetStream.start(
                                                a,
                                                episode.url,
                                                new MagnetStream.Listener() {
                                                    public void progress(String message) {
                                                        if (ticket == a.generation)
                                                            state.setText(message);
                                                    }

                                                    public void files(
                                                            List<MagnetStream.MediaFile> files,
                                                            int suggested,
                                                            MagnetStream.Selection selection) {
                                                        if (ticket != a.generation) return;
                                                        String[] names = new String[files.size()];
                                                        for (int i = 0; i < names.length; i++)
                                                            names[i] = files.get(i).name;
                                                        new AppDialog.Builder(a)
                                                                .setTitle("选择要播放的视频")
                                                                .setSingleChoiceItems(
                                                                        names,
                                                                        suggested,
                                                                        (dialog, index) -> {
                                                                            dialog.dismiss();
                                                                            selection.select(index);
                                                                        })
                                                                .setNegativeButton(
                                                                        "取消",
                                                                        (dialog, index) ->
                                                                                a.onBackPressed())
                                                                .setOnCancelListener(
                                                                        dialog -> a.onBackPressed())
                                                                .show();
                                                    }

                                                    public void ready(
                                                            String url, String mime, String name) {
                                                        if (ticket != a.generation) return;
                                                        Cms.Episode resolved = new Cms.Episode();
                                                        resolved.name = name;
                                                        resolved.url = url;
                                                        resolved.headers.putAll(episode.headers);
                                                        try {
                                                            resolved.media =
                                                                    new JSONObject(
                                                                                    episode.media
                                                                                            .toString())
                                                                            .put("mimeType", mime);
                                                        } catch (Exception ignored) {
                                                        }
                                                        if (!a.back.isEmpty())
                                                            a.current = a.back.pop();
                                                        openPlayer(a, site, video, resolved);
                                                    }

                                                    public void error(String message) {
                                                        if (ticket == a.generation) {
                                                            state.setText(message);
                                                            a.addButton(
                                                                    a.body,
                                                                    a.button(
                                                                            "重试",
                                                                            "primary",
                                                                            a::refresh));
                                                        }
                                                    }
                                                });
                            } catch (Exception error) {
                                AppLog.w("PlaybackController", "MagnetStream start failed", error);
                                state.setText("磁力播放初始化失败：" + error.getClass().getSimpleName());
                            }
                        }),
                true);
    }

    static void changeEpisode(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Cms.Line line,
            Cms.Episode episode,
            int position) {
        if (episode != null && episode.media != null) {
            if (episode != a.activeEpisode) {
                clearTransientFallbackFlags(episode.media);
                episode.media.remove(MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV);
                episode.media.remove("_eofReconnectCount");
                episode.media.remove("_eofReconnectLastPosMs");
                episode.media.remove("_ioReconnectCount");
            } else {
                clearTransientFallbackFlags(episode.media);
            }
        }
        a.changingMiniEpisode = a.miniMode;
        a.resumeAt = position;
        if (a.miniMode) {
            showEpisodeDetails(a, site, video);
        } else {
            rememberEpisodeOnBackStack(a, line, episode);
            if (!a.isTvDevice()) {
                MobileDetailScreen.syncActiveEpisodeHighlight(a, line, episode);
            }
            if (a.current != null && a.current.player) {
                if (canHoldFullscreenPlayerForSeamlessSwitch(a, site, video, line, episode)) {
                    prepareSeamlessSwitchPending(a, line, episode);
                } else {
                    prepareInPlaceSwitch(a, line, episode);
                }
            }
        }
        resolvePlayer(a, site, video, line, episode);
    }

    static boolean isSeamlessMedia3SwitchEligible(
            String siteKey,
            boolean miniMode,
            boolean isCast,
            int enginePref,
            int decoderMode,
            boolean nativeDolbyVision,
            String url,
            String epName,
            String lineName,
            String videoTitle,
            String videoRemarks,
            Cms.Episode ep) {
        if (miniMode || isCast || "live".equals(siteKey)) return false;
        if (enginePref != ENGINE_MEDIA3 || decoderMode == 2) return false;
        String safeUrl = url == null ? "" : url.trim();
        if (safeUrl.startsWith("magnet:?")) return false;
        if (!safeUrl.isEmpty()
                && (BlurayIsoProxy.isIsoTarget(safeUrl, ep)
                        || requiresMpvForBlurayOrM2ts(safeUrl, null, ep))) {
            return false;
        }
        if (!nativeDolbyVision
                && isLikelyDolbyVisionMedia(safeUrl, epName, lineName, videoTitle, videoRemarks)) {
            return false;
        }
        JSONObject media = ep != null ? ep.media : null;
        if (media != null) {
            if (media.optBoolean("_mpvFallback")
                    || media.optBoolean(MEDIA_KEY_TRY_MPV_FALLBACK)
                    || media.optBoolean("_softwareFallback")
                    || media.optBoolean("_systemFallback")
                    || media.optBoolean("_isoHint")) {
                return false;
            }
        }
        return true;
    }

    private static boolean canHoldFullscreenPlayerForSeamlessSwitch(
            MainActivity a, Cms.Site site, Cms.Video video, Cms.Line line, Cms.Episode episode) {
        if (a == null
                || a.isFinishing()
                || a.current == null
                || !a.current.player
                || a.player == null
                || !a.player.isStandardMedia3Engine()
                || a.playbackControls == null
                || a.playerChrome == null
                || a.playbackLayer == null
                || a.playbackControls.surface == null) {
            return false;
        }
        int engPref = a.prefs != null ? a.prefs.getInt(Prefs.PLAYER_ENGINE, 0) : 0;
        int decMode = a.prefs != null ? a.prefs.getInt(Prefs.DECODER_MODE, 0) : 0;
        return isSeamlessMedia3SwitchEligible(
                site != null ? site.key : "",
                a.miniMode,
                a.isCast(),
                engPref,
                decMode,
                deviceSupportsNativeDolbyVision(a),
                episode != null ? episode.url : "",
                episode != null ? episode.name : "",
                line != null ? line.name : "",
                video != null ? video.title : "",
                video != null ? video.remarks : "",
                episode);
    }

    private static void prepareSeamlessSwitchPending(
            MainActivity a, Cms.Line line, Cms.Episode episode) {
        a.fullscreenPlaybackSession++;
        if (a.playbackControls != null && a.player != null) {
            finishCloudTransfer(a, a.playbackControls.resolved, a.player);
        }
        String incomingLeaseId =
                episode != null && episode.media != null
                        ? episode.media.optString("_cloudLeaseId", "")
                        : "";
        PersonalNetdiskBrowser.releaseActiveLeaseExcept(incomingLeaseId);
        PersonalNetdiskBrowser.adoptLeaseIfMatching(incomingLeaseId);
        SeekCommitGuard guard = SeekCommitGuard.forHost(a);
        guard.onSeekFailedOrCancelled();
        guard.buffering = false;
        finishSeek(a, false);
        savePlaybackHistory(a, true);
        stopWeb(a);
        stopMagnet(a);
        if (a.player != null) {
            try {
                a.player.pause();
            } catch (Throwable ignored) {
            }
        }
        String incomingBlurayLeaseId =
                episode != null && episode.media != null
                        ? episode.media.optString("_blurayLeaseId", "")
                        : "";
        BlurayIsoProxy.releaseInactiveLeases(a, incomingBlurayLeaseId);
        a.prepared = false;
        a.playing = false;
        a.syncAutoPip();
        if (a.playerChrome != null) {
            a.playerChrome.switchEpisodeSeamless(episode, line);
        }
    }

    private static void rewriteEpisodeUrlsForPlayback(Cms.Episode ep) {
        if (ep == null) return;
        ep.url = LocalProxy.rewrite(ep.url);
        if (ep.media == null) {
            ep.media = new JSONObject();
        }
        try {
            String dm = ep.media.optString("danmaku");
            if (dm != null && !dm.isEmpty()) {
                ep.media.put("danmaku", LocalProxy.rewrite(dm));
            } else {
                String recentDm = CspEngine.consumeRecentPluginDanmaku(120000L);
                if (!recentDm.isEmpty()) {
                    ep.media.put("danmaku", LocalProxy.rewrite(recentDm));
                }
            }
            JSONArray dmList = ep.media.optJSONArray("danmakuList");
            if (dmList != null && dmList.length() > 0) {
                JSONArray rewrittenList = new JSONArray();
                for (int i = 0; i < dmList.length(); i++) {
                    String item = dmList.optString(i, "").trim();
                    if (!item.isEmpty()) {
                        rewrittenList.put(LocalProxy.rewrite(item));
                    }
                }
                ep.media.put("danmakuList", rewrittenList);
            }
            JSONArray subtitles = ep.media.optJSONArray("subtitles");
            if (subtitles != null) {
                for (int i = 0; i < subtitles.length(); i++) {
                    JSONObject sub = subtitles.optJSONObject(i);
                    if (sub != null) {
                        sub.put("url", LocalProxy.rewrite(sub.optString("url")));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean trySeamlessFullscreenHotSwitch(
            final MainActivity a,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Episode ep,
            final NextEpisodePreloader.PreloadedEntry preloaded) {
        if (!canHoldFullscreenPlayerForSeamlessSwitch(a, s, v, a.activeLine, ep)) {
            return false;
        }
        final MoviePlayer livePlayer = a.player;
        final PlaybackControls controls = a.playbackControls;
        final VideoOutput surface = controls.surface;
        if (livePlayer == null || surface == null) {
            return false;
        }

        if (a.prepared) {
            finishCloudTransfer(a, controls.resolved, livePlayer);
            savePlaybackHistory(a, true);
        }
        rewriteEpisodeUrlsForPlayback(ep);

        String incomingLeaseId = ep.media != null ? ep.media.optString("_cloudLeaseId", "") : "";
        PersonalNetdiskBrowser.releaseActiveLeaseExcept(incomingLeaseId);
        PersonalNetdiskBrowser.adoptLeaseIfMatching(incomingLeaseId);
        String incomingBlurayLeaseId =
                ep.media != null ? ep.media.optString("_blurayLeaseId", "") : "";
        BlurayIsoProxy.releaseInactiveLeases(a, incomingBlurayLeaseId);
        a.fullscreenInlineReturn =
                new InlineReturn(s, v, a.activeEpisode != null ? a.activeEpisode : ep, ep);

        JSONObject embySession = ep.media != null ? ep.media.optJSONObject("embySession") : null;
        if (a.embyReporter != null && !a.embyReporter.matches(embySession)) {
            stopEmbySession(a);
        }
        if (s != null
                && s.api != null
                && s.api.startsWith(MobileEmbyLibrary.PREFIX)
                && embySession != null
                && a.embyReporter == null) {
            try {
                a.embyReporter = MobileEmbyAccounts.open(a, s.api).track(embySession);
            } catch (Exception ignored) {
            }
        }

        final Cms.Line activeLine = a.activeLine;
        final Cms.Episode rawEp = a.activeEpisode != null ? a.activeEpisode : ep;
        CrossSourceHistoryMerger.EpisodeResumeMatch savedMatch =
                lookupSavedBookmarkResult(a, s, v, activeLine, rawEp);
        WatchHistory.Entry saved = savedMatch != null ? savedMatch.bookmark : null;
        int explicitOrSaved =
                a.resumeAt > 0
                        ? a.resumeAt
                        : (a.resumeAt < 0
                                ? -1
                                : (savedMatch != null ? savedMatch.resumePositionMs : 0));
        int manualIntroSec = PlaybackControls.getVideoIntro(a, s, v);
        boolean blockCommIntro = PlaybackControls.isCommunityIntroBlocked(a, s, v);
        boolean introDbEnabled = a.mobilePrefs().getBoolean(Prefs.THEINTRODB_AUTO_SKIP, true);
        TmdbService.IntroTimestamps prefetchedTs =
                (introDbEnabled && preloaded != null) ? preloaded.prefetchedIntroDb : null;
        final int seamlessStartMs =
                IntroSkipEvaluator.computeSeamlessNextStartMs(
                        explicitOrSaved, manualIntroSec, blockCommIntro ? null : prefetchedTs);
        final boolean autoPreSkippedIntro = explicitOrSaved == 0 && seamlessStartMs > 0;
        a.resumeAt = 0;

        a.playingBookmark = null;
        String bookmarkId =
                v != null && v.id != null && !v.id.trim().isEmpty()
                        ? v.id.trim()
                        : (rawEp != null && rawEp.url != null && !rawEp.url.trim().isEmpty()
                                ? rawEp.url.trim()
                                : (v != null && v.title != null ? v.title.trim() : ""));
        if (v != null && !bookmarkId.isEmpty() && (v.id == null || v.id.trim().isEmpty())) {
            v.id = bookmarkId;
        }
        if (!a.privateMode
                && s != null
                && s.key != null
                && !"live".equals(s.key)
                && !bookmarkId.isEmpty()
                && activeLine != null
                && rawEp != null) {
            String resolvedTmdbKey = MobileDetailScreen.activeTmdbKeyForVideo(s, v);
            if (resolvedTmdbKey.isEmpty()) {
                resolvedTmdbKey = CrossSourceHistoryMerger.resolveTmdbKey(a, s, v, 0, true);
            }
            String resolvedDoubanId =
                    CrossSourceHistoryMerger.resolveDoubanId(
                            a, s, v, MobileDetailScreen.activeDoubanIdForVideo(s, v));
            String resolvedYear = MobileDetailScreen.activeMediaYearForVideo(s, v);
            if (resolvedYear.isEmpty() && v != null) {
                resolvedYear = WatchHistory.sanitizeMediaYear(v.year);
            }
            long nowMs = System.currentTimeMillis();
            a.playingBookmark =
                    WatchHistory.buildPlaybackEntry(
                            s.key,
                            bookmarkId,
                            v != null ? v.title : "",
                            v != null ? v.poster : "",
                            activeLine.rawName(),
                            activeLine.lineId(),
                            NetdiskStore.detectLineDriveKey(activeLine),
                            rawEp.name,
                            rawEp.url,
                            activeLine.episodes.indexOf(rawEp),
                            Math.max(0, seamlessStartMs),
                            saved != null ? saved.duration : 0,
                            nowMs,
                            saved,
                            resolvedTmdbKey,
                            resolvedDoubanId,
                            resolvedYear);
            WatchHistory.attachSourceContext(a.playingBookmark, s, a.config, a.configOrigin);
            a.lastBookmarkSave = nowMs;
            final WatchHistory.Entry snapshot = cloneBookmark(a.playingBookmark);
            if (a.prefs != null && snapshot != null) {
                WatchHistory.enqueueUpsert(a.historyPersistence(), snapshot);
                MobileDynamicPill.markPlaybackReturned();
            }
            CloudSyncDialog.scheduleAutoPush(a, false);
        }

        AiSubtitleTranslator.cancelActiveTranslation();
        final int ticket = a.generation;
        final int sessionId = ++a.fullscreenPlaybackSession;
        ISO_PROBE_IN_FLIGHT.remove(a);
        cancelFullscreenLiveStallWatchdog(a);
        cancelFullscreenLiveHealthyReset(a);

        SeekCommitGuard guard = SeekCommitGuard.forHost(a);
        guard.onSeekFailedOrCancelled();
        guard.buffering = true;
        guard.pendingStartPaused = false;
        finishSeek(a, false);

        a.prepared = false;
        a.playing = false;
        a.syncAutoPip();

        controls.rebindForSeamlessEpisode(s, ep);
        a.playerChrome.switchEpisodeSeamless(rawEp, activeLine);
        if (a.mobilePlayerOverlay != null) {
            a.mobilePlayerOverlay.onSeamlessEpisodeSwitch(
                    s, v, rawEp, prefetchedTs, autoPreSkippedIntro ? seamlessStartMs : 0);
        }
        if (a.foldableTabletop != null) {
            a.foldableTabletop.onSeamlessEpisodeSwitch(rawEp);
        }

        final String lineNameSnap =
                activeLine != null && activeLine.name != null ? activeLine.name : "";
        final String lineRawNameSnap = activeLine != null ? activeLine.rawName() : "";
        PLAYER_INIT.execute(
                () -> {
                    try {
                        final Map<String, String> mediaHeaders =
                                Cms.inheritedHeaders(
                                        s != null ? s.api : "",
                                        ep.url,
                                        s != null ? s.headers : java.util.Collections.emptyMap());
                        Cms.mergeHeaders(mediaHeaders, ep.headers);
                        int engPref = a.prefs.getInt(Prefs.PLAYER_ENGINE, 0);
                        final int motionInterpMode =
                                a.isTvDevice()
                                        ? 0
                                        : Prefs.clampMotionInterpolationMode(
                                                a.mobilePrefs()
                                                        .getInt(
                                                                Prefs.MOTION_INTERPOLATION_MODE,
                                                                0));
                        boolean wantMpvForDash =
                                MpvPlayer.isAvailable()
                                        && (engPref == ENGINE_MPV
                                                || motionInterpMode > 0
                                                || ep.media.optBoolean(MEDIA_KEY_TRY_MPV_FALLBACK));
                        if (BiliPlayback.maybeResolveEpisodeDashForMpv(
                                ep, mediaHeaders, wantMpvForDash)) {
                            Cms.mergeHeaders(mediaHeaders, ep.headers);
                        }
                        final String playUrl = preparePlayUrl(a, s, ep, mediaHeaders);
                        annotateLocalHlsMpvCompatibility(playUrl, ep.media);
                        annotateDashMpvCompatibility(ep.url, playUrl, ep.media);
                        boolean nativeDovi =
                                deviceSupportsNativeDolbyVision(a)
                                        && a.prefs.getInt(Prefs.DECODER_MODE, 0) != 2;
                        annotateBlurayIsoPreflight(ep.url, playUrl, ep, nativeDovi);
                        annotateDolbyVisionPreflight(
                                (ep.url != null ? ep.url : "") + " " + playUrl,
                                ep.name,
                                lineNameSnap,
                                v != null ? v.title : "",
                                v != null ? v.remarks : "",
                                ep.media,
                                nativeDovi);
                        final EnginePlan plan =
                                planEngine(
                                        engPref,
                                        ep.media,
                                        MpvPlayer.isAvailable(),
                                        motionInterpMode);
                        a.ui.post(
                                () -> {
                                    if (!isFullscreenSessionActive(a, ticket, sessionId)
                                            || a.player != livePlayer) {
                                        return;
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
                                        if (s != null) {
                                            if (s.key != null && !s.key.isEmpty()) {
                                                ep.media.put("_siteKey", s.key);
                                            }
                                            if (s.name != null && !s.name.isEmpty()) {
                                                ep.media.put("_siteName", s.name);
                                            }
                                            if (s.api != null && s.api.startsWith("csp_")) {
                                                ep.media.put("_siteApi", s.api);
                                            }
                                        }
                                        if (v != null && v.title != null && !v.title.isEmpty()) {
                                            ep.media.put("_videoTitle", v.title);
                                        }
                                    } catch (Exception ignored) {
                                    }

                                    if (plan.engine != ENGINE_MEDIA3 || plan.softwareFallback) {
                                        swapFullscreenPlayerInPlace(
                                                a, s, v, ep, Math.max(0, seamlessStartMs), false);
                                        return;
                                    }
                                    bindFullscreenRuntimeListeners(
                                            a,
                                            s,
                                            v,
                                            ep,
                                            surface,
                                            controls,
                                            livePlayer,
                                            playUrl,
                                            ticket,
                                            sessionId);
                                    boolean switched =
                                            livePlayer.hotTransitionToEpisode(
                                                    Uri.parse(playUrl),
                                                    mediaHeaders,
                                                    ep.media,
                                                    Math.max(0, seamlessStartMs));
                                    if (!switched) {
                                        swapFullscreenPlayerInPlace(
                                                a, s, v, ep, Math.max(0, seamlessStartMs), false);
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
                                    String fsDrive =
                                            activeLine != null
                                                    ? NetdiskStore.detectDriveKeyFromLineName(
                                                            activeLine.rawName())
                                                    : "";
                                    boolean fsIso =
                                            BlurayIsoProxy.isIsoTarget(ep.url, ep)
                                                    || playUrl.contains("/bluray/");
                                    long prepareTimeoutMs =
                                            resolveVodPrepareTimeoutMs(
                                                    fsDrive, "baidu".equals(fsDrive), fsIso);
                                    if (prepareTimeoutMs > 0L) {
                                        a.ui.postDelayed(
                                                () -> {
                                                    if (!isFullscreenSessionActive(
                                                                    a, ticket, sessionId)
                                                            || a.prepared
                                                            || a.player != livePlayer
                                                            || isFullscreenIsoProbeInFlight(
                                                                    a, livePlayer)) {
                                                        return;
                                                    }
                                                    if (tryAdvanceQualityOrLiveStream(
                                                            a, ticket, sessionId, s, v, ep)) {
                                                        return;
                                                    }
                                                    try {
                                                        livePlayer.release();
                                                    } catch (Exception ignored) {
                                                    }
                                                    if (a.player == livePlayer) {
                                                        a.player = null;
                                                    }
                                                    BlurayIsoProxy.releaseInactiveLeases(a);
                                                    if (a.playerChrome != null) {
                                                        a.playerChrome.setLoading(false);
                                                    }
                                                    a.playStatus.setText("线路加载超时，请点击重试或切换线路");
                                                    showControls(a, true);
                                                },
                                                prepareTimeoutMs);
                                    }
                                });
                    } catch (Exception ex) {
                        AppLog.w("PlaybackController", "seamless hot switch prepare failed", ex);
                        a.ui.post(
                                () -> {
                                    if (isFullscreenSessionActive(a, ticket, sessionId)
                                            && a.player == livePlayer) {
                                        failInPlaceSwitchQuiet(a, a.message(ex));
                                    }
                                });
                    }
                });
        return true;
    }

    static void rememberEpisodeOnBackStack(MainActivity a, Cms.Line line, Cms.Episode episode) {
        if (a.back.isEmpty() || line == null || episode == null) return;
        MainActivity.Screen prev = a.back.peek();
        if (prev == null) return;
        int epIdx = line.episodes.indexOf(episode);
        if (epIdx >= 0) {
            boolean desc = a.prefs.getBoolean(Prefs.EPISODES_DESCENDING, false);
            int page = EpisodeSelection.pageFor(epIdx, line.episodes.size(), desc);
            prev.selection.select(line.name, page, line.episodes.size());
            prev.focus = "episode:" + line.name + ":" + epIdx;
            prev.episodeFocus = epIdx;
            prev.episodeFocusLine = line.name;
        }
    }

    static void prepareInPlaceSwitch(MainActivity a, Cms.Line line, Cms.Episode episode) {
        a.fullscreenPlaybackSession++;
        if (a.playbackControls != null && a.player != null) {
            finishCloudTransfer(a, a.playbackControls.resolved, a.player);
        }
        String incomingLeaseId =
                episode != null && episode.media != null
                        ? episode.media.optString("_cloudLeaseId", "")
                        : "";
        PersonalNetdiskBrowser.releaseActiveLeaseExcept(incomingLeaseId);
        PersonalNetdiskBrowser.adoptLeaseIfMatching(incomingLeaseId);
        SeekCommitGuard guard = SeekCommitGuard.forHost(a);
        guard.onSeekFailedOrCancelled();
        guard.buffering = false;
        finishSeek(a, false);
        savePlaybackHistory(a, true);
        stopWeb(a);
        stopMagnet(a);
        if (a.player != null) {
            try {
                a.player.release();
            } catch (Exception error) {
                AppLog.w("PlaybackController", "player.release failed", error);
            }
            a.player = null;
        }
        String incomingBlurayLeaseId =
                episode != null && episode.media != null
                        ? episode.media.optString("_blurayLeaseId", "")
                        : "";
        BlurayIsoProxy.releaseInactiveLeases(a, incomingBlurayLeaseId);
        a.prepared = false;
        a.playing = false;
        a.syncAutoPip();
        if (a.playerChrome != null) {
            a.playerChrome.switchEpisode(episode, line);
        }
    }

    private static final java.util.WeakHashMap<MainActivity, Boolean> PRE_FULLSCREEN_PORTRAIT =
            new java.util.WeakHashMap<>();

    static boolean isPreFullscreenPortrait(MainActivity a) {
        return readPreFullscreenPortrait(a);
    }

    private static boolean shouldLockPortraitSafe(MainActivity a) {
        if (a == null) return false;
        try {
            return a.shouldLockPortraitOnPlayerExit();
        } catch (Throwable ignored) {
            return readPreFullscreenPortrait(a) && resolveSmallestWidthDp(a) < 600f;
        }
    }

    private static boolean readPreFullscreenPortrait(MainActivity a) {
        if (a == null) return true;
        Boolean cached = PRE_FULLSCREEN_PORTRAIT.get(a);
        if (cached != null) return cached;
        try {
            return a.preFullscreenPortrait;
        } catch (NoSuchFieldError ignored) {
            return true;
        }
    }

    static void writePreFullscreenPortrait(MainActivity a, boolean portrait) {
        if (a == null) return;
        PRE_FULLSCREEN_PORTRAIT.put(a, portrait);
        try {
            a.preFullscreenPortrait = portrait;
        } catch (NoSuchFieldError ignored) {
        }
    }

    private static void refreshWindowTrackerSafe(MainActivity a) {
        if (a == null) return;
        try {
            if (a.windowTracker != null) {
                a.ui.post(
                        () -> {
                            try {
                                if (a.windowTracker != null) a.windowTracker.refreshNow();
                            } catch (Throwable ignored) {
                            }
                        });
            }
        } catch (NoSuchFieldError ignored) {
        }
    }

    static void showEpisodeDetails(MainActivity a, Cms.Site site, Cms.Video video) {
        setShortDramaMode(a, false);
        releasePlayer(a);
        if (!a.isTvDevice()) {
            a.applyMobileSystemBars(false);
            a.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
            if (shouldSwapToPortraitOnLeave(
                    shouldLockPortraitSafe(a),
                    a.usableWidth,
                    a.usableHeight,
                    resolveSmallestWidthDp(a))) {
                int tmp = a.usableWidth;
                a.usableWidth = a.usableHeight;
                a.usableHeight = tmp;
            }
        }
        if (a.current != null && a.current.player)
            a.current =
                    a.back.isEmpty()
                            ? new MainActivity.Screen(() -> a.detail(site, video))
                            : a.back.pop();
        if (a.current != null) {
            a.detail(site, video, video);
            a.restore(a.current);
        }
    }

    static boolean shouldSwapToPortraitOnLeave(
            boolean preFullscreenPortrait,
            int usableWidth,
            int usableHeight,
            float smallestWidthDp) {
        if (usableWidth <= usableHeight || usableHeight <= 0) return false;
        if (!preFullscreenPortrait) return false;
        return smallestWidthDp < 600f;
    }

    private static float resolveSmallestWidthDp(MainActivity a) {
        if (a == null) return 360f;
        try {
            if (a.windowTracker != null) {
                MobileWindowState.WindowSnapshot snap = a.windowTracker.currentSnapshot();
                if (snap != null && snap.widthPx > 0 && snap.heightPx > 0) {
                    return Math.min(snap.widthDp(), snap.heightDp());
                }
            }
            android.util.DisplayMetrics dm =
                    a.getResources() != null ? a.getResources().getDisplayMetrics() : null;
            float d = (dm != null && dm.density > 0f) ? dm.density : 1f;
            int w = a.windowWidth();
            int h = a.windowHeight();
            if (w > 0 && h > 0) {
                return Math.min(w, h) / d;
            }
        } catch (Throwable ignored) {
        }
        return 360f;
    }

    private static LiveSession readLiveSessionSafe(MainActivity a) {
        if (a == null) return null;
        try {
            return a.liveSession;
        } catch (LinkageError ignored) {
            return null;
        }
    }

    private static String readInlineReturnBlurayLeaseSafe(MainActivity a) {
        if (a == null) return "";
        try {
            return a.inlineReturnBlurayLeaseId == null ? "" : a.inlineReturnBlurayLeaseId;
        } catch (LinkageError ignored) {
            return "";
        }
    }

    private static boolean returnToMobileLivePreview(MainActivity a) {
        if (a == null
                || a.isTvDevice()
                || a.current == null
                || !a.current.player
                || a.miniMode
                || a.playerLocked) {
            return false;
        }
        if (a.playbackControls == null
                || a.playbackControls.site == null
                || !"live".equals(a.playbackControls.site.key)) {
            return false;
        }
        if (a.back == null || a.back.isEmpty()) return false;
        MainActivity.Screen prev = a.back.peek();
        if (prev == null || !prev.home) return false;
        if (MobileRootShell.activeTab != MobileRootShell.TAB_LIVE) return false;

        LiveSession session = readLiveSessionSafe(a);
        if (session == null || session.source == null) return false;

        boolean catchupReplay =
                a.playbackControls.resolved != null
                        && a.playbackControls.resolved.media != null
                        && a.playbackControls.resolved.media.optBoolean("catchupReplay", false);
        LiveCatalog.Channel activeCh = session.activeChannel();
        int gIdx =
                session.currentGroupIndex >= 0
                        ? session.currentGroupIndex
                        : session.findGroupIndexForChannel(activeCh);
        LiveCatalog.Group grp =
                (session.catalog != null && gIdx >= 0 && gIdx < session.catalog.groups.size())
                        ? session.catalog.groups.get(gIdx)
                        : null;
        String gName =
                (grp != null && grp.name != null)
                        ? grp.name
                        : (session.currentGroupName != null ? session.currentGroupName : "");
        String stUrl = session.currentStreamUrl != null ? session.currentStreamUrl : "";
        int stIdx = Math.max(0, session.currentStreamIndex);
        LiveCatalog.Stream activeSt = null;
        if (activeCh != null && activeCh.streams != null && !activeCh.streams.isEmpty()) {
            if (!stUrl.isEmpty()) {
                for (int i = 0; i < activeCh.streams.size(); i++) {
                    LiveCatalog.Stream cand = activeCh.streams.get(i);
                    if (cand != null && stUrl.equals(cand.url)) {
                        activeSt = cand;
                        stIdx = i;
                        break;
                    }
                }
            }
            if (activeSt == null) {
                int clamped = Math.max(0, Math.min(activeCh.streams.size() - 1, stIdx));
                activeSt = activeCh.streams.get(clamped);
                stIdx = clamped;
                if (activeSt != null && activeSt.url != null) {
                    stUrl = activeSt.url;
                }
            }
        }
        if (activeCh != null) {
            MobileLivePage.saveLastChannel(
                    a, session.source, grp, Math.max(0, gIdx), activeCh, activeSt);
        }
        MobileLivePage.recordRelayoutState(
                new MobileLivePage.LiveRelayoutState(
                        session.source.url,
                        0,
                        Math.max(0, gIdx),
                        gName,
                        "",
                        0,
                        0,
                        gIdx,
                        gName,
                        activeCh != null && activeCh.name != null ? activeCh.name : "",
                        stUrl,
                        stIdx));

        MoviePlayer livePlayer = null;
        VideoOutput.RetainedSurface retainedSurface = null;
        if (!catchupReplay && canHandoffLivePlayer(a.player, a.prepared)) {
            livePlayer = a.player;
            boolean wasPlaying = livePlayer.isPlaying() || a.playing;
            int vw = 0;
            int vh = 0;
            try {
                vw = livePlayer.getVideoWidth();
                vh = livePlayer.getVideoHeight();
            } catch (Throwable ignored) {
            }
            String resolvedUrl =
                    a.playbackControls.resolved != null && a.playbackControls.resolved.url != null
                            ? a.playbackControls.resolved.url
                            : "";
            if (a.touchPlayerGesture != null) {
                a.touchPlayerGesture.onHandoffToMiniOrInline();
            }
            detachAllPlayerListeners(livePlayer);
            if (a.playbackControls.surface != null) {
                retainedSurface = a.playbackControls.surface.detachTextureForHandoff();
            }
            if (retainedSurface == null) {
                try {
                    livePlayer.setSurface(null);
                } catch (Throwable ignored) {
                }
            }
            a.player = null;
            a.prepared = false;
            a.playing = false;
            a.syncAutoPip();
            MobileLivePage.stageReturnHandoff(
                    new MobileLivePage.LiveReturnHandoff(
                            livePlayer,
                            session.source,
                            grp,
                            gIdx,
                            activeCh,
                            activeSt,
                            resolvedUrl,
                            wasPlaying,
                            vw,
                            vh,
                            retainedSurface));
        }

        a.playerLocked = false;
        setShortDramaMode(a, false);
        if (a.hideLockButton != null) {
            a.ui.removeCallbacks(a.hideLockButton);
            a.hideLockButton = null;
        }
        a.cancelPageRequests();
        a.clearPlaybackLoading();
        a.changingMiniEpisode = false;
        a.generation++;
        releasePlayer(a);

        a.applyMobileSystemBars(false);
        boolean restorePortraitPhone = shouldLockPortraitSafe(a);
        a.setRequestedOrientation(
                restorePortraitPhone
                        ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
        if (restorePortraitPhone) {
            if (a.usableWidth > a.usableHeight && a.usableHeight > 0) {
                int tmp = a.usableWidth;
                a.usableWidth = a.usableHeight;
                a.usableHeight = tmp;
            }
            a.ui.postDelayed(
                    () -> {
                        if (!a.isFinishing() && (a.current == null || !a.current.player)) {
                            a.setRequestedOrientation(
                                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
                        }
                    },
                    450L);
        }
        refreshWindowTrackerSafe(a);

        a.current = a.back.pop();
        a.renderReturn(a.current);
        a.restore(a.current);
        return true;
    }

    static void leavePlayback(MainActivity a) {
        if (MobileWebLivePlayer.closeActive(a)) {
            if (!a.isTvDevice()) {
                a.applyMobileSystemBars(false);
                a.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
                if (shouldSwapToPortraitOnLeave(
                        shouldLockPortraitSafe(a),
                        a.usableWidth,
                        a.usableHeight,
                        resolveSmallestWidthDp(a))) {
                    int tmp = a.usableWidth;
                    a.usableWidth = a.usableHeight;
                    a.usableHeight = tmp;
                }
                refreshWindowTrackerSafe(a);
            }
            if (!a.back.isEmpty()) {
                a.generation++;
                a.current = a.back.pop();
                a.renderReturn(a.current);
                a.restore(a.current);
            } else {
                MobileRootShell.openTab(a, MobileRootShell.TAB_LIVE);
            }
            return;
        }
        if (returnToMobileLivePreview(a)) {
            return;
        }
        a.playerLocked = false;
        setShortDramaMode(a, false);
        if (a.hideLockButton != null) {
            a.ui.removeCallbacks(a.hideLockButton);
            a.hideLockButton = null;
        }
        if (!a.isTvDevice()) {
            a.applyMobileSystemBars(false);
            a.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
            if (shouldSwapToPortraitOnLeave(
                    shouldLockPortraitSafe(a),
                    a.usableWidth,
                    a.usableHeight,
                    resolveSmallestWidthDp(a))) {
                int tmp = a.usableWidth;
                a.usableWidth = a.usableHeight;
                a.usableHeight = tmp;
            }
            refreshWindowTrackerSafe(a);
        }
        if (!a.back.isEmpty()) {
            a.generation++;
            releasePlayer(a);
            a.current = a.back.pop();
            a.renderReturn(a.current);
            a.restore(a.current);
        } else a.onBackPressed();
    }

    static final class InlineReturn {
        final Cms.Site site;
        final Cms.Video video;
        final Cms.Episode rawEpisode;
        final Cms.Episode resolved;

        InlineReturn(Cms.Site site, Cms.Video video, Cms.Episode resolved) {
            this(site, video, null, resolved);
        }

        InlineReturn(Cms.Site site, Cms.Video video, Cms.Episode rawEpisode, Cms.Episode resolved) {
            this.site = site;
            this.video = video;
            this.rawEpisode = rawEpisode;
            this.resolved = resolved;
        }
    }

    /**
     * One-shot live {@link MoviePlayer} transfer between {@link MobileInlinePlayer} and fullscreen
     * {@link #playerPage} so switching portrait inline ↔ landscape fullscreen rebinds the output
     * surface in place without releasing the decoder, re-resolving URLs, re-buffering, or stalling.
     */
    static final class LivePlayerHandoff {
        final MoviePlayer player;
        final Cms.Site site;
        final Cms.Video video;
        final Cms.Line line;
        final Cms.Episode rawEpisode;
        final Cms.Episode resolvedEpisode;
        final EnginePlan enginePlan;
        final boolean playing;
        final int videoWidth;
        final int videoHeight;
        final boolean hdrVideo;
        final boolean compatibleOutput;
        final String cloudLeaseId;
        final VideoOutput.RetainedSurface retainedSurface;
        final boolean hasDetailOrigin;
        final boolean introAlreadyHandled;

        LivePlayerHandoff(
                MoviePlayer player,
                Cms.Site site,
                Cms.Video video,
                Cms.Line line,
                Cms.Episode rawEpisode,
                Cms.Episode resolvedEpisode,
                EnginePlan enginePlan,
                boolean playing,
                int videoWidth,
                int videoHeight,
                boolean hdrVideo,
                boolean compatibleOutput,
                String cloudLeaseId) {
            this(
                    player,
                    site,
                    video,
                    line,
                    rawEpisode,
                    resolvedEpisode,
                    enginePlan,
                    playing,
                    videoWidth,
                    videoHeight,
                    hdrVideo,
                    compatibleOutput,
                    cloudLeaseId,
                    null,
                    true);
        }

        LivePlayerHandoff(
                MoviePlayer player,
                Cms.Site site,
                Cms.Video video,
                Cms.Line line,
                Cms.Episode rawEpisode,
                Cms.Episode resolvedEpisode,
                EnginePlan enginePlan,
                boolean playing,
                int videoWidth,
                int videoHeight,
                boolean hdrVideo,
                boolean compatibleOutput,
                String cloudLeaseId,
                VideoOutput.RetainedSurface retainedSurface) {
            this(
                    player,
                    site,
                    video,
                    line,
                    rawEpisode,
                    resolvedEpisode,
                    enginePlan,
                    playing,
                    videoWidth,
                    videoHeight,
                    hdrVideo,
                    compatibleOutput,
                    cloudLeaseId,
                    retainedSurface,
                    true);
        }

        LivePlayerHandoff(
                MoviePlayer player,
                Cms.Site site,
                Cms.Video video,
                Cms.Line line,
                Cms.Episode rawEpisode,
                Cms.Episode resolvedEpisode,
                EnginePlan enginePlan,
                boolean playing,
                int videoWidth,
                int videoHeight,
                boolean hdrVideo,
                boolean compatibleOutput,
                String cloudLeaseId,
                VideoOutput.RetainedSurface retainedSurface,
                boolean hasDetailOrigin) {
            this(
                    player,
                    site,
                    video,
                    line,
                    rawEpisode,
                    resolvedEpisode,
                    enginePlan,
                    playing,
                    videoWidth,
                    videoHeight,
                    hdrVideo,
                    compatibleOutput,
                    cloudLeaseId,
                    retainedSurface,
                    hasDetailOrigin,
                    true);
        }

        LivePlayerHandoff(
                MoviePlayer player,
                Cms.Site site,
                Cms.Video video,
                Cms.Line line,
                Cms.Episode rawEpisode,
                Cms.Episode resolvedEpisode,
                EnginePlan enginePlan,
                boolean playing,
                int videoWidth,
                int videoHeight,
                boolean hdrVideo,
                boolean compatibleOutput,
                String cloudLeaseId,
                VideoOutput.RetainedSurface retainedSurface,
                boolean hasDetailOrigin,
                boolean introAlreadyHandled) {
            this.player = player;
            this.site = site;
            this.video = video;
            this.line = line;
            this.rawEpisode = rawEpisode;
            this.resolvedEpisode = resolvedEpisode;
            this.enginePlan = enginePlan;
            this.playing = playing;
            this.videoWidth = videoWidth;
            this.videoHeight = videoHeight;
            this.hdrVideo = hdrVideo;
            this.compatibleOutput = compatibleOutput;
            this.cloudLeaseId = cloudLeaseId == null ? "" : cloudLeaseId;
            this.retainedSurface = retainedSurface;
            this.hasDetailOrigin = hasDetailOrigin;
            this.introAlreadyHandled = introAlreadyHandled;
        }
    }

    /**
     * Pure-JVM output mode policy: {@link MpvPlayer} always renders sRGB via libplacebo on Android
     * ({@code outputsHdrSurface() == false}) and destroys/re-initializes its HEVC decoder (wiping
     * Dolby Vision RPU state) whenever {@code vo="null"} is triggered by a {@link
     * android.view.SurfaceView} swap. Hosting {@link MpvPlayer} on {@link android.view.TextureView}
     * allows zero-reinit {@link android.graphics.SurfaceTexture} handoff across inline/fullscreen
     * transitions while keeping {@link android.view.SurfaceView} HDR passthrough intact for Media3.
     */
    static boolean shouldUseCompatibleVideoOutput(
            int videoOutputPref, boolean softwareVideoActive, boolean mpvSelectedOrFallback) {
        return videoOutputPref == 1 || softwareVideoActive || mpvSelectedOrFallback;
    }

    static boolean canHandoffLivePlayer(MoviePlayer mp, boolean prepared) {
        if (mp == null || !prepared) return false;
        if (mp instanceof SystemPlayer && android.os.Build.VERSION.SDK_INT < 26) {
            return false;
        }
        return true;
    }

    static void detachAllPlayerListeners(MoviePlayer mp) {
        if (mp == null) return;
        try {
            mp.setOnPreparedListener(null);
            mp.setOnCompletionListener(null);
            mp.setOnVideoSizeChangedListener(null);
            mp.setOnErrorListener(null);
            mp.setOnHdrChangedListener(null);
            mp.setOnBufferingListener(null);
            mp.setOnTextTracksChangedListener(null);
            mp.setOnAudioTracksChangedListener(null);
            mp.setSubtitleListener(null);
            mp.setCuesListener(null);
            mp.setOnSeekPositionListener(null);
        } catch (Throwable ignored) {
        }
    }

    private static LivePlayerHandoff consumeMatchingLiveHandoff(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode ep) {
        if (a == null || a.pendingLiveHandoff == null) return null;
        LivePlayerHandoff candidate = a.pendingLiveHandoff;
        a.pendingLiveHandoff = null;
        boolean sameWork =
                candidate.player != null
                        && s != null
                        && v != null
                        && ep != null
                        && candidate.site != null
                        && candidate.video != null
                        && candidate.resolvedEpisode != null
                        && java.util.Objects.equals(candidate.site.key, s.key)
                        && java.util.Objects.equals(candidate.video.id, v.id)
                        && java.util.Objects.equals(candidate.resolvedEpisode.url, ep.url);
        if (sameWork) {
            return candidate;
        }
        cleanupOrphanedLiveHandoff(
                a, candidate, extractEpisodeCloudLeaseId(ep), extractEpisodeBlurayLeaseId(ep));
        return null;
    }

    /**
     * Shrinks active fullscreen or inline playback into the global in-app floating mini-window
     * ({@link MobileFloatingMiniPlayer}) and returns to the underlying app screen so the user can
     * browse, search, pre-download, or inspect download status without interrupting playback.
     */
    static boolean shrinkToFloatingMiniPlayer(MainActivity a) {
        if (a == null || a.isTvDevice() || a.isFinishing()) return false;
        if (a.inlinePlayer != null && (a.current == null || !a.current.player)) {
            return a.inlinePlayer.shrinkToFloatingMiniPlayer();
        }
        if (a.current == null || !a.current.player || a.isCast()) {
            return false;
        }
        if (!canHandoffLivePlayer(a.player, a.prepared)) {
            return false;
        }
        InlineReturn session = a.fullscreenInlineReturn;
        if (session == null
                || session.site == null
                || session.video == null
                || session.resolved == null) {
            return false;
        }
        final MoviePlayer livePlayer = a.player;
        final boolean wasPlaying = livePlayer.isPlaying() || a.playing;
        int vw = 0;
        int vh = 0;
        boolean hdr = false;
        try {
            vw = livePlayer.getVideoWidth();
            vh = livePlayer.getVideoHeight();
            hdr = livePlayer.isHdrVideo();
        } catch (Throwable ignored) {
        }
        int eng =
                livePlayer instanceof MpvPlayer
                        ? ENGINE_MPV
                        : (livePlayer instanceof SystemPlayer ? ENGINE_SYSTEM : ENGINE_MEDIA3);
        EnginePlan livePlan =
                new EnginePlan(eng, false, 0, false, livePlayer.activeEngineShortLabel(), "");
        JSONObject media = session.resolved.media;
        String cloudLeaseId = media != null ? media.optString("_cloudLeaseId", "") : "";
        String blurayLeaseId = media != null ? media.optString("_blurayLeaseId", "") : "";

        a.playerLocked = false;
        setShortDramaMode(a, false);
        if (a.hideLockButton != null) {
            a.ui.removeCallbacks(a.hideLockButton);
            a.hideLockButton = null;
        }
        if (a.touchPlayerGesture != null) {
            a.touchPlayerGesture.onHandoffToMiniOrInline();
        }
        savePlaybackHistory(a, true);
        detachAllPlayerListeners(livePlayer);
        VideoOutput.RetainedSurface retainedSurface = null;
        if (livePlayer instanceof MpvPlayer
                && a.playbackControls != null
                && a.playbackControls.surface != null) {
            retainedSurface = a.playbackControls.surface.detachTextureForHandoff();
        }
        if (retainedSurface == null) {
            try {
                livePlayer.setSurface(null);
            } catch (Throwable ignored) {
            }
        }
        boolean detailOrigin =
                session.site != null
                        && !"live".equals(session.site.key)
                        && !"download".equals(session.site.key)
                        && !"cast".equals(session.site.key)
                        && !PersonalNetdiskLibrary.isPersonalCloudSiteKey(session.site.key)
                        && session.video != null
                        && !PersonalNetdiskLibrary.isPersonalCloudPlayId(session.video.id)
                        && a.activeLine != null
                        && a.activeEpisode != null;
        final LivePlayerHandoff handoff =
                new LivePlayerHandoff(
                        livePlayer,
                        session.site,
                        session.video,
                        a.activeLine,
                        a.activeEpisode,
                        session.resolved,
                        livePlan,
                        wasPlaying,
                        vw,
                        vh,
                        hdr,
                        true,
                        cloudLeaseId,
                        retainedSurface,
                        detailOrigin);

        // Clear MainActivity ownership BEFORE releasePlayer so livePlayer stays running.
        a.player = null;
        a.prepared = false;
        a.playing = false;
        a.syncAutoPip();

        boolean mounted = false;
        try {
            a.cancelPageRequests();
            a.clearPlaybackLoading();
            a.changingMiniEpisode = false;
            releasePlayer(a, cloudLeaseId, blurayLeaseId);

            a.applyMobileSystemBars(false);
            a.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
            if (shouldSwapToPortraitOnLeave(
                    shouldLockPortraitSafe(a),
                    a.usableWidth,
                    a.usableHeight,
                    resolveSmallestWidthDp(a))) {
                int tmp = a.usableWidth;
                a.usableWidth = a.usableHeight;
                a.usableHeight = tmp;
            }
            refreshWindowTrackerSafe(a);

            a.generation++;
            mounted = MobileFloatingMiniPlayer.show(a, handoff) != null;
            if (!mounted) {
                return false;
            }
            try {
                if (!a.back.isEmpty()) {
                    a.current = a.back.pop();
                    a.renderReturn(a.current);
                    a.restore(a.current);
                } else {
                    MainActivity.Screen homeScreen = new MainActivity.Screen(a::home);
                    homeScreen.home = true;
                    a.openScreenNow(homeScreen, false);
                }
            } catch (Throwable renderErr) {
                MobileFloatingMiniPlayer.closeIfActive(a, false);
                throw renderErr;
            }
            return true;
        } finally {
            if (!mounted) {
                try {
                    livePlayer.setSurface(null);
                } catch (Throwable ignored) {
                }
                try {
                    livePlayer.release();
                } catch (Throwable ignored) {
                }
                if (retainedSurface != null) {
                    retainedSurface.releaseIfUnconsumed();
                }
                PersonalNetdiskBrowser.releaseLeaseById(cloudLeaseId);
                BlurayIsoProxy.releaseInactiveLeases(a, "");
            }
        }
    }

    static boolean returnToPortraitInline(MainActivity a) {
        InlineReturn session = a.fullscreenInlineReturn;
        Cms.Line line = a.activeLine;
        Cms.Episode episode = a.activeEpisode;
        if (a.isTvDevice()
                || a.playerLocked
                || a.miniMode
                || a.current == null
                || !a.current.player
                || a.isLive()
                || a.isCast()
                || session == null
                || line == null
                || episode == null) return false;

        if (a.touchPlayerGesture != null) {
            a.touchPlayerGesture.onHandoffToMiniOrInline();
        }
        boolean sameReturnEpisode =
                session.rawEpisode != null
                        ? session.rawEpisode == episode
                        : session.resolved == episode;
        boolean resolvingNewEpisode =
                a.playbackLoading != null || a.webResolver != null || !sameReturnEpisode;
        int livePos =
                (a.prepared && a.player != null && !resolvingNewEpisode)
                        ? a.player.getCurrentPosition()
                        : 0;
        int bookmarkPos =
                (!resolvingNewEpisode && a.playingBookmark != null)
                        ? a.playingBookmark.position
                        : 0;
        int resume =
                resolvingNewEpisode
                        ? Math.max(0, a.resumeAt)
                        : resolveFallbackResumePosition(livePos, a.resumeAt, bookmarkPos);
        boolean paused = a.prepared && !a.playing;
        JSONObject media =
                (!resolvingNewEpisode && session.resolved != null)
                        ? session.resolved.media
                        : (episode != null ? episode.media : null);
        int epNumber = Math.max(1, line.episodes.indexOf(episode) + 1);
        a.inlineReturnLeaseId =
                resolvingNewEpisode || media == null ? "" : media.optString("_cloudLeaseId", "");
        String returningBlurayLeaseId =
                resolvingNewEpisode || media == null ? "" : media.optString("_blurayLeaseId", "");
        int returnTmdbId = media != null ? media.optInt("_tmdbId") : 0;
        boolean returnIsTv = media == null || media.optBoolean("_isTv", true);
        int returnSeasonNum = media != null ? media.optInt("_seasonNum", 1) : 1;
        if (returnTmdbId <= 0 && session.video != null) {
            String tmdbKey = MobileDetailScreen.activeTmdbKeyForVideo(session.site, session.video);
            if (tmdbKey != null && tmdbKey.startsWith("tv:")) {
                try {
                    returnTmdbId = Integer.parseInt(tmdbKey.substring(3));
                    returnIsTv = true;
                } catch (NumberFormatException ignored) {
                }
            } else if (tmdbKey != null && tmdbKey.startsWith("movie:")) {
                try {
                    returnTmdbId = Integer.parseInt(tmdbKey.substring(6));
                    returnIsTv = false;
                } catch (NumberFormatException ignored) {
                }
            }
            SeasonParser.SeasonMeta sm = SeasonParser.parseSeasonMeta(session.video.title);
            if (sm != null && sm.seasonNumber > 0) {
                returnSeasonNum = sm.seasonNumber;
            }
        }
        a.inlineReturnBlurayLeaseId = returningBlurayLeaseId;
        MoviePlayer livePlayer = null;
        EnginePlan livePlan = null;
        VideoOutput.RetainedSurface retainedSurface = null;
        if (!resolvingNewEpisode && canHandoffLivePlayer(a.player, a.prepared)) {
            livePlayer = a.player;
            paused = !livePlayer.isPlaying() && (!a.playing);
            int eng =
                    livePlayer instanceof MpvPlayer
                            ? ENGINE_MPV
                            : (livePlayer instanceof SystemPlayer ? ENGINE_SYSTEM : ENGINE_MEDIA3);
            livePlan =
                    new EnginePlan(eng, false, 0, false, livePlayer.activeEngineShortLabel(), "");
            savePlaybackHistory(a, true);
            detachAllPlayerListeners(livePlayer);
            if (livePlayer instanceof MpvPlayer
                    && a.playbackControls != null
                    && a.playbackControls.surface != null) {
                retainedSurface = a.playbackControls.surface.detachTextureForHandoff();
            }
            if (retainedSurface == null) {
                try {
                    livePlayer.setSurface(null);
                } catch (Throwable ignored) {
                }
            }
            // Clear MainActivity ownership BEFORE releasePlayer so livePlayer stays running.
            a.player = null;
            a.prepared = false;
            a.playing = false;
            a.syncAutoPip();
        }
        boolean handedOff = false;
        try {
            a.cancelPageRequests();
            a.clearPlaybackLoading();
            a.changingMiniEpisode = false;
            setShortDramaMode(a, false);
            releasePlayer(a, a.inlineReturnLeaseId, returningBlurayLeaseId);
            a.applyMobileSystemBars(false);
            a.unlockPortraitThenRestoreUserOrientation();
            MainActivity.Screen previous = a.back.peek();
            if (previous != null && previous.mobileDetail) {
                a.current = a.back.pop();
            } else {
                a.current =
                        new MainActivity.Screen(
                                () -> a.detail(session.site, session.video, session.video));
            }
            if (!MobileDetailScreen.tryResumeRetainedDetailForInlineReturn(
                    a, session.site, session.video, line, episode)) {
                a.detail(session.site, session.video, session.video);
            }
            a.restore(a.current);
            MobileInlinePlayer inline = MobileDetailScreen.obtainInlinePlayer(a);
            if (inline == null) return true;
            if (livePlayer != null) {
                inline.adoptLivePlayer(
                        livePlayer,
                        session.site,
                        session.video,
                        line,
                        episode,
                        session.resolved,
                        returnTmdbId,
                        returnIsTv,
                        returnSeasonNum,
                        epNumber,
                        paused,
                        livePlan,
                        retainedSurface);
            } else {
                a.resumeAt = resume;
                inline.startEpisode(
                        session.site,
                        session.video,
                        line,
                        episode,
                        returnTmdbId,
                        returnIsTv,
                        returnSeasonNum,
                        epNumber,
                        resolvingNewEpisode ? null : session.resolved,
                        paused);
            }
            refreshWindowTrackerSafe(a);
            handedOff = true;
            return true;
        } finally {
            if (!handedOff && livePlayer != null) {
                try {
                    livePlayer.setSurface(null);
                } catch (Throwable ignored) {
                }
                try {
                    livePlayer.release();
                } catch (Throwable ignored) {
                }
            }
            if (!handedOff && retainedSurface != null) {
                retainedSurface.releaseIfUnconsumed();
            }
            if (!handedOff && !a.inlineReturnLeaseId.isEmpty()) {
                PersonalNetdiskBrowser.releaseLeaseById(a.inlineReturnLeaseId);
            }
            a.inlineReturnLeaseId = "";
            a.inlineReturnBlurayLeaseId = "";
            if (!handedOff && !returningBlurayLeaseId.isEmpty()) {
                BlurayIsoProxy.releaseInactiveLeases(a, "");
            }
        }
    }

    static void minimizePlayback(MainActivity a) {
        if (a.playbackControls == null || a.miniMode) return;
        if (a.playerLocked) {
            setPlayerLocked(a, false);
        }
        a.miniMode = true;
        showControls(a, false);
        if (a.playerChrome != null) a.playerChrome.syncClockViews();
        a.playbackControls.subtitle.setVisibility(View.GONE);
        a.playbackControls.danmaku.setVisibility(View.GONE);
        a.miniDetails = new MiniDetails(a);
    }

    static void expandPlayback(MainActivity a) {
        if (!a.miniMode) return;
        a.miniMode = false;
        if (a.miniDetails != null) {
            a.miniDetails.remove();
            a.miniDetails = null;
        }
        UiCompat.setClipToOutline(a.playbackLayer, false);
        a.playbackLayer.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
        a.playbackControls.subtitle.setVisibility(View.VISIBLE);
        a.playbackControls.danmaku.setVisibility(View.VISIBLE);
        if (a.playerChrome != null) a.playerChrome.syncClockViews();
        a.playbackLayer.post(
                () -> {
                    if (a.playbackControls != null) {
                        a.playbackControls.resize(
                                a.playbackControls.videoWidth, a.playbackControls.videoHeight);
                        showControls(a, true);
                        a.playbackControls.timeline.requestFocus();
                    }
                });
    }

    static void playerPage(MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode ep) {
        ep.url = LocalProxy.rewrite(ep.url);
        try {
            String dm = ep.media.optString("danmaku");
            if (dm != null && !dm.isEmpty()) {
                ep.media.put("danmaku", LocalProxy.rewrite(dm));
            } else {
                String recentDm = CspEngine.consumeRecentPluginDanmaku(120000L);
                if (!recentDm.isEmpty()) {
                    ep.media.put("danmaku", LocalProxy.rewrite(recentDm));
                }
            }
            JSONArray dmList = ep.media.optJSONArray("danmakuList");
            if (dmList != null && dmList.length() > 0) {
                JSONArray rewrittenList = new JSONArray();
                for (int i = 0; i < dmList.length(); i++) {
                    String item = dmList.optString(i, "").trim();
                    if (!item.isEmpty()) {
                        rewrittenList.put(LocalProxy.rewrite(item));
                    }
                }
                ep.media.put("danmakuList", rewrittenList);
            }
            JSONArray subtitles = ep.media.optJSONArray("subtitles");
            if (subtitles != null)
                for (int i = 0; i < subtitles.length(); i++) {
                    JSONObject sub = subtitles.optJSONObject(i);
                    if (sub != null) sub.put("url", LocalProxy.rewrite(sub.optString("url")));
                }
        } catch (Exception ignored) {
        }
        final boolean keepLocked =
                !a.isTvDevice()
                        && a.current != null
                        && a.current.player
                        && !a.miniMode
                        && a.playerLocked;
        JSONObject embySession = ep.media.optJSONObject("embySession");
        MobileEmbyLibrary.Reporter retained = a.embyReporter;
        if (retained != null && retained.matches(embySession)) a.embyReporter = null;
        else retained = null;
        String incomingLeaseId = ep.media != null ? ep.media.optString("_cloudLeaseId", "") : "";
        final LivePlayerHandoff liveHandoff = consumeMatchingLiveHandoff(a, s, v, ep);
        if (liveHandoff == null) {
            MobileFloatingMiniPlayer.closeIfActive(a, true);
        }
        if (incomingLeaseId.isEmpty() && liveHandoff != null) {
            incomingLeaseId = liveHandoff.cloudLeaseId;
        }
        String incomingBlurayLeaseId =
                ep.media != null ? ep.media.optString("_blurayLeaseId", "") : "";
        if (incomingBlurayLeaseId.isEmpty()
                && liveHandoff != null
                && liveHandoff.resolvedEpisode != null
                && liveHandoff.resolvedEpisode.media != null) {
            incomingBlurayLeaseId =
                    liveHandoff.resolvedEpisode.media.optString("_blurayLeaseId", "");
        }
        releasePlayer(a, incomingLeaseId, incomingBlurayLeaseId);
        PersonalNetdiskBrowser.adoptLeaseIfMatching(incomingLeaseId);
        a.fullscreenInlineReturn =
                new InlineReturn(s, v, a.activeEpisode != null ? a.activeEpisode : ep, ep);
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager)
                            a.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            if (am != null
                    && ((android.os.Build.VERSION.SDK_INT >= 19 && am.isLowRamDevice())
                            || am.getMemoryClass() <= 128)) {
                a.images.evictAll();
                ImmersivePoster.trimMemory(
                        android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW);
            }
        } catch (Throwable ignored) {
        }
        a.embyReporter = retained;
        a.playingBookmark = null;
        if (s != null
                && s.api != null
                && s.api.startsWith(MobileEmbyLibrary.PREFIX)
                && embySession != null) {
            try {
                if (a.embyReporter == null)
                    a.embyReporter = MobileEmbyAccounts.open(a, s.api).track(embySession);
            } catch (Exception ignored) {
                // Check-in setup must not prevent an already resolved video from playing.
            }
        }
        String bookmarkId =
                v != null && v.id != null && !v.id.trim().isEmpty()
                        ? v.id.trim()
                        : (a.activeEpisode != null
                                        && a.activeEpisode.url != null
                                        && !a.activeEpisode.url.trim().isEmpty()
                                ? a.activeEpisode.url.trim()
                                : (v != null && v.title != null ? v.title.trim() : ""));
        if (v != null && !bookmarkId.isEmpty() && (v.id == null || v.id.trim().isEmpty())) {
            v.id = bookmarkId;
        }
        if (!a.privateMode
                && s.key != null
                && !s.key.equals("live")
                && !bookmarkId.isEmpty()
                && a.activeLine != null
                && a.activeEpisode != null) {
            CrossSourceHistoryMerger.EpisodeResumeMatch savedMatch =
                    lookupSavedBookmarkResult(a, s, v, a.activeLine, a.activeEpisode);
            WatchHistory.Entry saved = savedMatch != null ? savedMatch.bookmark : null;
            int initialResume =
                    a.resumeAt > 0
                            ? a.resumeAt
                            : (a.resumeAt < 0
                                    ? 0
                                    : (savedMatch != null ? savedMatch.resumePositionMs : 0));
            String resolvedTmdbKey = MobileDetailScreen.activeTmdbKeyForVideo(s, v);
            if (resolvedTmdbKey.isEmpty()) {
                resolvedTmdbKey = CrossSourceHistoryMerger.resolveTmdbKey(a, s, v, 0, true);
            }
            String resolvedDoubanId =
                    CrossSourceHistoryMerger.resolveDoubanId(
                            a, s, v, MobileDetailScreen.activeDoubanIdForVideo(s, v));
            String resolvedYear = MobileDetailScreen.activeMediaYearForVideo(s, v);
            if (resolvedYear.isEmpty()) {
                resolvedYear = WatchHistory.sanitizeMediaYear(v.year);
            }
            long nowMs = System.currentTimeMillis();
            a.playingBookmark =
                    WatchHistory.buildPlaybackEntry(
                            s.key,
                            bookmarkId,
                            v.title,
                            v.poster,
                            a.activeLine.rawName(),
                            a.activeLine.lineId(),
                            NetdiskStore.detectLineDriveKey(a.activeLine),
                            a.activeEpisode.name,
                            a.activeEpisode.url,
                            a.activeLine.episodes.indexOf(a.activeEpisode),
                            initialResume,
                            saved != null ? saved.duration : 0,
                            nowMs,
                            saved,
                            resolvedTmdbKey,
                            resolvedDoubanId,
                            resolvedYear);
            WatchHistory.attachSourceContext(a.playingBookmark, s, a.config, a.configOrigin);
            a.lastBookmarkSave = nowMs;
            final WatchHistory.Entry snapshot = cloneBookmark(a.playingBookmark);
            if (a.prefs != null && snapshot != null) {
                WatchHistory.enqueueUpsert(a.historyPersistence(), snapshot);
                MobileDynamicPill.markPlaybackReturned();
            }
            CloudSyncDialog.scheduleAutoPush(a, false);
        }
        a.generation++;
        AiSubtitleTranslator.cancelActiveTranslation();
        final int ticket = a.generation;
        final int sessionId = ++a.fullscreenPlaybackSession;
        ISO_PROBE_IN_FLIGHT.remove(a);
        cancelFullscreenLiveStallWatchdog(a);
        cancelFullscreenLiveHealthyReset(a);
        a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (!a.isTvDevice()) {
            if (a.current == null || !a.current.player) {
                writePreFullscreenPortrait(a, a.isPortrait());
            }
            a.applyMobileSystemBars(true);
            if (!keepLocked) {
                a.setRequestedOrientation(
                        isShortDramaMode(a)
                                ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                : android.content.pm.ActivityInfo
                                        .SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            } else if (android.os.Build.VERSION.SDK_INT >= 18) {
                a.setRequestedOrientation(
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED);
            }
        }
        a.root = new FrameLayout(a);
        // Disable Android API 26+ defaultFocusHighlight and attach an explicit state_focused
        // pure-black background so a.root.requestFocus() when hiding TV controls never paints a
        // full-screen translucent gray highlight over letterbox bars or the video SurfaceView.
        UiCompat.setBackground(a.root, UiCompat.createFocusSafeColorBackground(Color.BLACK));
        UiCompat.setDefaultFocusHighlightEnabled(a.root, false);
        a.root.setFocusable(true);
        a.root.setFocusableInTouchMode(true);
        a.root.setTag("player-surface");
        a.scroll = null;
        boolean softwareVideoActive =
                a.prefs.getInt(Prefs.DECODER_MODE, 0) == 2
                        || (ep.media.optBoolean("_softwareFallback")
                                && ep.media.optInt("_fallbackMode", 2) == 2);
        int initialEngPref = a.prefs.getInt(Prefs.PLAYER_ENGINE, 0);
        boolean proactiveDoviMpv =
                (initialEngPref == ENGINE_MEDIA3 || initialEngPref == ENGINE_MPV)
                        && !deviceSupportsNativeDolbyVision(a)
                        && isLikelyDolbyVisionMedia(
                                ep.url,
                                ep.name,
                                a.activeLine != null ? a.activeLine.name : "",
                                v != null ? v.title : "",
                                v != null ? v.remarks : "");
        int initialMotionInterp =
                Prefs.clampMotionInterpolationMode(
                        a.mobilePrefs().getInt(Prefs.MOTION_INTERPOLATION_MODE, 0));
        if (MpvPlayer.isAvailable()
                && (initialEngPref == ENGINE_MPV
                        || initialMotionInterp > 0
                        || ep.media.optBoolean(MEDIA_KEY_TRY_MPV_FALLBACK))) {
            String inlineDashXml = BiliPlayback.decodeInlineDashMpdXml(ep.url);
            if (!inlineDashXml.isEmpty()) {
                Map<String, String> preHeaders =
                        Cms.inheritedHeaders(s != null ? s.api : "", ep.url, s != null ? s.headers : null);
                Cms.mergeHeaders(preHeaders, ep.headers);
                String resolvedDashUrl =
                        BiliPlayback.resolveDashMpdXmlForMpv(inlineDashXml, ep.media, preHeaders);
                if (!resolvedDashUrl.isEmpty()) {
                    ep.url = resolvedDashUrl;
                    Cms.mergeHeaders(ep.headers, preHeaders);
                }
            }
        }
        boolean mpvPlanned =
                isMpvPlannedForVideoOutput(
                        initialEngPref,
                        ep.media,
                        ep.url,
                        MpvPlayer.isAvailable(),
                        proactiveDoviMpv,
                        BlurayIsoProxy.isIsoTarget(ep.url, ep)
                                || requiresMpvForBlurayOrM2ts(ep.url, null, ep),
                        initialMotionInterp);
        VideoOutput.RetainedSurface adoptedSurface =
                liveHandoff != null ? liveHandoff.retainedSurface : null;
        boolean useCompatibleOutput =
                liveHandoff != null
                        ? (liveHandoff.compatibleOutput
                                || (adoptedSurface != null && adoptedSurface.isReadyForAdoption()))
                        : shouldUseCompatibleVideoOutput(
                                a.prefs.getInt(Prefs.VIDEO_OUTPUT, 0),
                                softwareVideoActive,
                                mpvPlanned);
        VideoOutput surface = new VideoOutput(a, useCompatibleOutput, adoptedSurface);
        if (adoptedSurface != null && !adoptedSurface.isConsumed()) {
            if (liveHandoff != null && liveHandoff.player != null) {
                try {
                    liveHandoff.player.setSurface(null);
                } catch (Throwable ignored) {
                }
            }
            adoptedSurface.releaseIfUnconsumed();
        }
        VideoOutput.setWindowHdrMode(a, false);
        a.playbackLayer = new FrameLayout(a);
        UiCompat.setDefaultFocusHighlightEnabled(a.playbackLayer, false);
        a.playbackLayer.setTag("playback-layer");
        a.root.addView(a.playbackLayer, new FrameLayout.LayoutParams(-1, -1));
        a.playbackLayer.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        a.playerChrome = new PlayerChrome(a, v, ep, "live".equals(s.key), s);
        final int[] lastCutoutTopPx = new int[1];
        if (!a.isTvDevice()) {
            final PlayerChrome chrome = a.playerChrome;
            a.root.setOnApplyWindowInsetsListener(
                    (view, insets) -> {
                        int left = insets.getSystemWindowInsetLeft();
                        int top = insets.getSystemWindowInsetTop();
                        int right = insets.getSystemWindowInsetRight();
                        int bottom = insets.getSystemWindowInsetBottom();
                        int cutoutTop = 0;
                        if (android.os.Build.VERSION.SDK_INT >= 30) {
                            android.graphics.Insets safe =
                                    insets.getInsets(
                                            android.view.WindowInsets.Type.systemBars()
                                                    | android.view.WindowInsets.Type.displayCutout()
                                                    | android.view.WindowInsets.Type
                                                            .systemGestures());
                            left = safe.left;
                            top = safe.top;
                            right = safe.right;
                            cutoutTop =
                                    insets.getInsets(android.view.WindowInsets.Type.displayCutout())
                                            .top;
                            android.graphics.Insets navigation =
                                    insets.getInsetsIgnoringVisibility(
                                            android.view.WindowInsets.Type.navigationBars());
                            left = Math.max(left, navigation.left);
                            right = Math.max(right, navigation.right);
                            bottom = Math.max(safe.bottom, navigation.bottom);
                        } else if (android.os.Build.VERSION.SDK_INT >= 28
                                && insets.getDisplayCutout() != null) {
                            android.view.DisplayCutout cutout = insets.getDisplayCutout();
                            left = Math.max(left, cutout.getSafeInsetLeft());
                            top = Math.max(top, cutout.getSafeInsetTop());
                            cutoutTop = cutout.getSafeInsetTop();
                            right = Math.max(right, cutout.getSafeInsetRight());
                            bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                        }
                        lastCutoutTopPx[0] = cutoutTop;
                        chrome.cutoutTopInset = Math.max(0, cutoutTop);
                        chrome.safeInsets(left, top, right, bottom);
                        if (a.playbackControls != null && a.playbackControls.danmaku != null) {
                            a.playbackControls.danmaku.setPadding(
                                    0,
                                    computeDanmakuTopInsetPx(
                                            view.getWidth(), view.getHeight(), cutoutTop),
                                    0,
                                    0);
                        }
                        return insets;
                    });
            a.root.requestApplyInsets();
        }
        a.playbackControls =
                new PlaybackControls(
                        a, a.playerChrome.dock, a.playerChrome.progress, surface, s, v, ep);
        TouchPlayerGesture.attach(a, surface);
        if (!a.isTvDevice()) {
            if (a.mobilePlayerOverlay != null) {
                a.mobilePlayerOverlay.detach();
            }
            a.mobilePlayerOverlay = new MobilePlayerOverlay(a, s, v, ep);
            if (a.foldableTabletop != null) {
                a.foldableTabletop.detach();
            }
            a.foldableTabletop = new FoldableTabletopController(a, s, v, ep, a.playbackControls);
        }
        final PlaybackControls controls = a.playbackControls;
        a.playbackLayer.addOnLayoutChangeListener(
                (layerView, l, t, r, b, ol, ot, or, ob) -> {
                    int lw = r - l;
                    int lh = b - t;
                    int prevW = or - ol;
                    int prevH = ob - ot;
                    if (lw > 0 && lh > 0 && (lw != prevW || lh != prevH)) {
                        layerView.post(
                                () -> {
                                    if (ticket != a.generation
                                            || a.isFinishing()
                                            || a.playbackControls != controls) {
                                        return;
                                    }
                                    controls.resize(controls.videoWidth, controls.videoHeight);
                                });
                    }
                });
        a.root.addOnLayoutChangeListener(
                (view, l, t, r, b, ol, ot, or, ob) -> {
                    int w = r - l, h = b - t;
                    if (w > 0 && h > 0) {
                        if (!a.isTvDevice()
                                && a.playbackControls != null
                                && a.playbackControls.danmaku != null) {
                            a.playbackControls.danmaku.setPadding(
                                    0, computeDanmakuTopInsetPx(w, h, lastCutoutTopPx[0]), 0, 0);
                        }
                        int prevW = or - ol;
                        int prevH = ob - ot;
                        boolean inPip = a.isInPipModeSafe();
                        boolean deferDims = inPip || !a.foreground || a.isStalePostPipBounds(w, h);
                        boolean viewBoundsChanged = w != prevW || h != prevH;
                        boolean usableChanged =
                                !deferDims && (w != a.usableWidth || h != a.usableHeight);
                        if (usableChanged) {
                            a.usableWidth = w;
                            a.usableHeight = h;
                        }
                        if ((viewBoundsChanged || usableChanged) && (a.foreground || inPip)) {
                            view.requestApplyInsets();
                            view.post(
                                    () -> {
                                        if (ticket != a.generation || a.isFinishing()) return;
                                        if (a.playerChrome != null) a.playerChrome.relayout();
                                        if (a.playbackControls != null) {
                                            a.playbackControls.resize(
                                                    a.playbackControls.videoWidth,
                                                    a.playbackControls.videoHeight);
                                        }
                                    });
                        }
                    }
                });
        a.setContentView(a.root);
        if (!a.isTvDevice()) a.root.requestApplyInsets();
        if (liveHandoff != null && liveHandoff.player != null) {
            adoptLiveHandoffInFullscreen(
                    a, s, v, ep, surface, controls, liveHandoff, ticket, sessionId);
        } else {
            attachFullscreenSurfaceAndInit(a, s, v, ep, surface, controls, ticket, sessionId);
        }
        if (keepLocked) {
            a.playerLocked = true;
            a.controlsVisible = false;
            if (a.playbackControls != null) a.playbackControls.visible(false);
            if (a.playerOverlay != null) {
                a.playerOverlay.animate().cancel();
                a.playerOverlay.setAlpha(0f);
                a.playerOverlay.setVisibility(View.GONE);
            }
            if (a.hideControls != null) a.ui.removeCallbacks(a.hideControls);
            setUnlockButtonVisible(a, false, false);
            a.root.requestFocus();
        } else {
            a.playbackControls.timeline.requestFocus();
            if ("live".equals(s.key)) showControls(a, false);
        }
    }

    /**
     * Swaps ONLY the fullscreen {@link MoviePlayer} engine and its index-0 {@link VideoOutput}
     * surface in place while keeping {@code a.root}, {@link PlayerChrome} (including the drama
     * title), {@link PlaybackControls}, danmaku, and overlays steadily mounted so switching player
     * kernels never flashes or rebuilds the HUD title.
     */
    static boolean swapFullscreenPlayerInPlace(
            final MainActivity a,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Episode ep,
            int resumePosMs,
            boolean clearManualSwitchFlags) {
        if (a == null
                || a.isFinishing()
                || a.current == null
                || !a.current.player
                || a.miniMode
                || a.isCast()
                || a.playbackLayer == null
                || a.playerChrome == null
                || a.playbackControls == null
                || s == null
                || v == null
                || ep == null
                || ep.url == null
                || ep.url.trim().isEmpty()) {
            return false;
        }
        if (ep.media == null) {
            ep.media = new JSONObject();
        }
        if (clearManualSwitchFlags) {
            clearAllManualSwitchFlags(ep.media);
            if (a.activeEpisode != null && a.activeEpisode.media != null) {
                clearAllManualSwitchFlags(a.activeEpisode.media);
            }
        }
        boolean wasPlaying = a.prepared ? a.playing : true;
        SeekCommitGuard guard = SeekCommitGuard.forHost(a);
        guard.onSeekFailedOrCancelled();
        guard.buffering = false;
        guard.pendingStartPaused = !wasPlaying;
        finishSeek(a, false);
        savePlaybackHistory(a, true);

        final int ticket = a.generation;
        final int sessionId = ++a.fullscreenPlaybackSession;
        ISO_PROBE_IN_FLIGHT.remove(a);
        cancelFullscreenLiveStallWatchdog(a);
        cancelFullscreenLiveHealthyReset(a);
        AiSubtitleTranslator.cancelActiveTranslation();
        a.playbackControls.clearLiveAiSubtitles();
        if (a.playbackControls.subtitle != null) {
            a.playbackControls.subtitle.setLiveOverrideText(null);
            a.playbackControls.subtitle.setCues(Collections.emptyList());
        }

        if (a.player != null) {
            MoviePlayer outgoing = a.player;
            a.player = null;
            detachAllPlayerListeners(outgoing);
            try {
                outgoing.setSurface(null);
            } catch (Throwable ignored) {
            }
            try {
                outgoing.release();
            } catch (Exception error) {
                AppLog.w("PlaybackController", "in-place player.release failed", error);
            }
        }
        a.prepared = false;
        a.playing = false;
        a.syncAutoPip();
        a.resumeAt = Math.max(0, resumePosMs);
        VideoOutput.setWindowHdrMode(a, false);
        a.playerChrome.setHdrSurfaceActive(false);

        boolean softwareVideoActive =
                a.prefs.getInt(Prefs.DECODER_MODE, 0) == 2
                        || (ep.media.optBoolean("_softwareFallback")
                                && ep.media.optInt("_fallbackMode", 2) == 2);
        int swapEngPref = a.prefs.getInt(Prefs.PLAYER_ENGINE, 0);
        boolean proactiveDoviMpv =
                (swapEngPref == ENGINE_MEDIA3 || swapEngPref == ENGINE_MPV)
                        && !deviceSupportsNativeDolbyVision(a)
                        && isLikelyDolbyVisionMedia(
                                ep.url,
                                ep.name,
                                a.activeLine != null ? a.activeLine.name : "",
                                v != null ? v.title : "",
                                v != null ? v.remarks : "");
        int swapMotionInterp =
                Prefs.clampMotionInterpolationMode(
                        a.mobilePrefs().getInt(Prefs.MOTION_INTERPOLATION_MODE, 0));
        boolean mpvPlanned =
                isMpvPlannedForVideoOutput(
                        swapEngPref,
                        ep.media,
                        ep.url,
                        MpvPlayer.isAvailable(),
                        proactiveDoviMpv,
                        BlurayIsoProxy.isIsoTarget(ep.url, ep)
                                || requiresMpvForBlurayOrM2ts(ep.url, null, ep),
                        swapMotionInterp);
        boolean useCompatibleOutput =
                shouldUseCompatibleVideoOutput(
                        a.prefs.getInt(Prefs.VIDEO_OUTPUT, 0), softwareVideoActive, mpvPlanned);

        final PlaybackControls controls = a.playbackControls;
        VideoOutput oldSurface = controls.surface;
        if (oldSurface != null) {
            oldSurface.listen(null);
            if (oldSurface.getParent() == a.playbackLayer) {
                a.playbackLayer.removeView(oldSurface);
            }
            oldSurface.release();
        }
        VideoOutput freshSurface = new VideoOutput(a, useCompatibleOutput);
        a.playbackLayer.addView(
                freshSurface, 0, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        controls.replaceSurface(freshSurface);
        TouchPlayerGesture.attach(a, freshSurface);
        controls.updateLabels();
        if (a.playStatus != null) {
            a.playStatus.setText("正在切换播放器内核…");
        }
        attachFullscreenSurfaceAndInit(a, s, v, ep, freshSurface, controls, ticket, sessionId);
        return true;
    }

    private static void adoptLiveHandoffInFullscreen(
            final MainActivity a,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Episode ep,
            final VideoOutput surface,
            final PlaybackControls controls,
            final LivePlayerHandoff handoff,
            final int ticket,
            final int sessionId) {
        final MoviePlayer ready = handoff.player;
        a.player = ready;
        a.prepared = true;
        a.playing = handoff.playing;
        controls.updateLabels();
        String playUrl = ep != null && ep.url != null ? ep.url : "";
        bindFullscreenRuntimeListeners(
                a, s, v, ep, surface, controls, ready, playUrl, ticket, sessionId);

        if (ready instanceof MpvPlayer) {
            ((MpvPlayer) ready).armSurfaceReattachOnResize();
        }
        surface.listen(
                new VideoOutput.Listener() {
                    public void available(Surface value) {
                        if (!isFullscreenSessionActive(a, ticket, sessionId) || a.player != ready)
                            return;
                        ready.setSurface(value);
                        if (surface.getWidth() > 0 && surface.getHeight() > 0) {
                            ready.setSurfaceSize(surface.getWidth(), surface.getHeight());
                        }
                    }

                    public void resized(int width, int height) {
                        if (isFullscreenSessionActive(a, ticket, sessionId) && a.player == ready) {
                            ready.setSurfaceSize(width, height);
                        }
                    }

                    public void framePresented() {
                        if (isFullscreenSessionActive(a, ticket, sessionId) && a.player == ready) {
                            ready.onSurfaceFramePresented();
                        }
                    }

                    public void visibilityChanged(boolean visible) {
                        if (isFullscreenSessionActive(a, ticket, sessionId) && a.player == ready) {
                            ready.onSurfaceVisibilityChanged(visible);
                        }
                    }

                    public void destroyed() {
                        if (isFullscreenSessionActive(a, ticket, sessionId) && a.player == ready) {
                            ready.setSurface(null);
                        }
                    }
                });

        boolean hdr = handoff.hdrVideo || ready.isHdrVideo();
        boolean hdrSurface = hdr && surface.usesSurfaceView() && ready.outputsHdrSurface();
        surface.setHdrContent(hdr);
        VideoOutput.setWindowHdrMode(a, hdrSurface);
        if (a.playerChrome != null) {
            a.playerChrome.setHdrSurfaceActive(hdrSurface);
            a.playerChrome.setLoading(false);
        }
        SeekCommitGuard guard = SeekCommitGuard.forHost(a);
        guard.pendingStartPaused = false;
        boolean handedOffBuffering = false;
        try {
            handedOffBuffering = ready.isBuffering();
        } catch (Throwable ignored) {
        }
        guard.buffering = handedOffBuffering;
        guard.reset(Math.max(0, ready.getCurrentPosition()));

        boolean shouldPlay = a.foreground && handoff.playing;
        a.playing = shouldPlay;
        if (shouldPlay && !ready.isPlaying()) {
            try {
                ready.start();
            } catch (Exception ignored) {
            }
        } else if (!shouldPlay && ready.isPlaying()) {
            try {
                ready.pause();
            } catch (Exception ignored) {
            }
        }
        if ("live".equals(s.key) && shouldPlay) {
            if (handedOffBuffering) {
                armFullscreenLiveStallWatchdog(a, ticket, sessionId, s, v, ep, ready, false);
            } else {
                scheduleFullscreenLiveHealthyReset(a, ticket, sessionId, ready, ep);
            }
        }
        if (handoff.introAlreadyHandled) {
            controls.prepared(true);
        } else {
            controls.prepared(false);
        }
        int vw = handoff.videoWidth > 0 ? handoff.videoWidth : ready.getVideoWidth();
        int vh = handoff.videoHeight > 0 ? handoff.videoHeight : ready.getVideoHeight();
        if (vw > 0 && vh > 0) {
            controls.resize(vw, vh);
        }
        savePlaybackHistoryOnPrepared(a);
        if (a.playStatus != null) {
            a.playStatus.setText(
                    shouldPlay
                            ? (a.isTvDevice()
                                    ? "正在播放 · 确认暂停 · 上下键显示工具条"
                                    : "正在播放 · 双击暂停 · 左右滑快进 · 上下滑调亮度音量")
                            : (a.isTvDevice() ? "已暂停 · 按确认继续" : "已暂停 · 双击继续"));
        }
        clock(a, ticket, sessionId);
        if (a.foreground) {
            if (a.playerLocked) {
                showControls(a, false);
            } else {
                scheduleHide(a);
            }
        }
    }

    private static void attachFullscreenSurfaceAndInit(
            final MainActivity a,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Episode ep,
            final VideoOutput surface,
            final PlaybackControls controls,
            final int ticket,
            final int sessionId) {
        final boolean useSystemBackend =
                ep.media.optBoolean("_systemFallback")
                        || a.prefs.getInt(Prefs.PLAYER_ENGINE, 0) == 1;
        final VideoOutput[] currentSurface = {surface};
        final Surface[] activeSurface = new Surface[1];
        final boolean[] initDispatched = new boolean[1];
        final VideoOutput.Listener[] surfaceListenerRef = {null};
        final Runnable launchPlayerInit =
                () -> {
                    if (initDispatched[0] || !isFullscreenSessionActive(a, ticket, sessionId))
                        return;
                    initDispatched[0] = true;
                    final Cms.Line lineSnap = a.activeLine;
                    final String lineNameSnap =
                            lineSnap != null && lineSnap.name != null ? lineSnap.name : "";
                    final String lineRawNameSnap = lineSnap != null ? lineSnap.rawName() : "";
                    PLAYER_INIT.execute(
                            () -> {
                                try {
                                    final Map<String, String> mediaHeaders =
                                            Cms.inheritedHeaders(s.api, ep.url, s.headers);
                                    Cms.mergeHeaders(mediaHeaders, ep.headers);
                                    int engPref = a.prefs.getInt(Prefs.PLAYER_ENGINE, 0);
                                    final int motionInterpMode =
                                            a.isTvDevice()
                                                    ? 0
                                                    : Prefs.clampMotionInterpolationMode(
                                                            a.mobilePrefs()
                                                                    .getInt(
                                                                            Prefs
                                                                                    .MOTION_INTERPOLATION_MODE,
                                                                            0));
                                    boolean wantMpvForDash =
                                            MpvPlayer.isAvailable()
                                                    && (engPref == ENGINE_MPV
                                                            || motionInterpMode > 0
                                                            || ep.media.optBoolean(
                                                                    MEDIA_KEY_TRY_MPV_FALLBACK));
                                    if (BiliPlayback.maybeResolveEpisodeDashForMpv(
                                            ep, mediaHeaders, wantMpvForDash)) {
                                        Cms.mergeHeaders(mediaHeaders, ep.headers);
                                    }
                                    final String playUrl = preparePlayUrl(a, s, ep, mediaHeaders);
                                    annotateLocalHlsMpvCompatibility(playUrl, ep.media);
                                    annotateDashMpvCompatibility(ep.url, playUrl, ep.media);
                                    boolean nativeDovi =
                                            deviceSupportsNativeDolbyVision(a)
                                                    && a.prefs.getInt(Prefs.DECODER_MODE, 0) != 2;
                                    annotateBlurayIsoPreflight(ep.url, playUrl, ep, nativeDovi);
                                    annotateDolbyVisionPreflight(
                                            (ep.url != null ? ep.url : "") + " " + playUrl,
                                            ep.name,
                                            lineNameSnap,
                                            v != null ? v.title : "",
                                            v != null ? v.remarks : "",
                                            ep.media,
                                            nativeDovi);
                                    final EnginePlan plan =
                                            planEngine(
                                                    engPref,
                                                    ep.media,
                                                    MpvPlayer.isAvailable(),
                                                    motionInterpMode);
                                    commitPreparedLaunchOnMain(
                                            a.ui::post,
                                            () -> isFullscreenSessionActive(a, ticket, sessionId),
                                            () -> {
                                                if (useSystemBackend
                                                        && (activeSurface[0] == null
                                                                || !activeSurface[0].isValid())) {
                                                    initDispatched[0] = false;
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
                                                        ep.media.put(
                                                                "_lineRawName", lineRawNameSnap);
                                                    }
                                                    if (s != null) {
                                                        if (s.key != null && !s.key.isEmpty()) {
                                                            ep.media.put("_siteKey", s.key);
                                                        }
                                                        if (s.name != null && !s.name.isEmpty()) {
                                                            ep.media.put("_siteName", s.name);
                                                        }
                                                        if (s.api != null
                                                                && s.api.startsWith("csp_")) {
                                                            ep.media.put("_siteApi", s.api);
                                                        }
                                                    }
                                                    if (v != null
                                                            && v.title != null
                                                            && !v.title.isEmpty()) {
                                                        ep.media.put("_videoTitle", v.title);
                                                    }
                                                    if (v != null
                                                            && v.remarks != null
                                                            && !v.remarks.isEmpty()) {
                                                        ep.media.put("_videoRemarks", v.remarks);
                                                    }
                                                    String vKey =
                                                            VideoSkipStore.videoKeyFrom(
                                                                    v, a.activeEpisode);
                                                    if (!vKey.isEmpty()) {
                                                        ep.media.put("_videoKey", vKey);
                                                    }
                                                } catch (Exception ignored) {
                                                }
                                                MoviePlayer[] created = new MoviePlayer[1];
                                                EnginePlan actualPlan =
                                                        createPlayerWithPlan(a, ep, plan, created);
                                                final MoviePlayer ready = created[0];
                                                try {
                                                    if (engPref == ENGINE_MPV
                                                            && actualPlan.engine == ENGINE_MEDIA3) {
                                                        ep.media.put(
                                                                MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV,
                                                                true);
                                                    } else {
                                                        ep.media.remove(
                                                                MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV);
                                                    }
                                                } catch (Exception ignored) {
                                                }
                                                try {
                                                    if (!actualPlan.fallbackReason.isEmpty()) {
                                                        AppLog.i(
                                                                "PlaybackController",
                                                                "Engine fallback ("
                                                                        + actualPlan.engineLabel
                                                                        + "): "
                                                                        + actualPlan
                                                                                .fallbackReason);
                                                        if (a.isTvDevice())
                                                            a.toast(actualPlan.fallbackReason);
                                                    }
                                                    ready.configureDefaultAudio();
                                                    ready.setDataSource(
                                                            a, Uri.parse(playUrl), mediaHeaders);
                                                    ready.setOptions(ep.media);
                                                } catch (Throwable setupErr) {
                                                    try {
                                                        ready.release();
                                                    } catch (Exception ignored) {
                                                    }
                                                    throw setupErr;
                                                }
                                                try {
                                                    a.player = ready;
                                                    if (ready instanceof MpvPlayer
                                                            && currentSurface[0] != null
                                                            && currentSurface[0].usesSurfaceView()
                                                            && a.playbackLayer != null) {
                                                        VideoOutput oldVo = currentSurface[0];
                                                        oldVo.listen(null);
                                                        if (oldVo.getParent() == a.playbackLayer) {
                                                            a.playbackLayer.removeView(oldVo);
                                                        }
                                                        oldVo.release();
                                                        activeSurface[0] = null;
                                                        VideoOutput freshVo =
                                                                new VideoOutput(a, true);
                                                        currentSurface[0] = freshVo;
                                                        a.playbackLayer.addView(
                                                                freshVo,
                                                                0,
                                                                new FrameLayout.LayoutParams(
                                                                        -1, -1, Gravity.CENTER));
                                                        controls.replaceSurface(freshVo);
                                                        TouchPlayerGesture.attach(a, freshVo);
                                                        if (surfaceListenerRef[0] != null) {
                                                            freshVo.listen(surfaceListenerRef[0]);
                                                        }
                                                    }
                                                    controls.updateLabels();
                                                    VideoOutput boundVo = currentSurface[0];
                                                    if (activeSurface[0] != null
                                                            && activeSurface[0].isValid()) {
                                                        ready.setSurface(activeSurface[0]);
                                                        if (boundVo != null
                                                                && boundVo.getWidth() > 0
                                                                && boundVo.getHeight() > 0) {
                                                            ready.setSurfaceSize(
                                                                    boundVo.getWidth(),
                                                                    boundVo.getHeight());
                                                        }
                                                    }
                                                    bindFullscreenRuntimeListeners(
                                                            a, s, v, ep, boundVo, controls, ready,
                                                            playUrl, ticket, sessionId);
                                                    a.playStatus.setText("正在加载播放…");
                                                    ready.prepareAsync();
                                                } catch (Throwable prepErr) {
                                                    detachAllPlayerListeners(ready);
                                                    try {
                                                        ready.setSurface(null);
                                                    } catch (Throwable ignored) {
                                                    }
                                                    try {
                                                        ready.release();
                                                    } catch (Throwable ignored) {
                                                    }
                                                    if (a.player == ready) {
                                                        a.player = null;
                                                    }
                                                    throw prepErr;
                                                }
                                                if ("live".equals(s.key)) {
                                                    armFullscreenLiveStallWatchdog(
                                                            a, ticket, sessionId, s, v, ep, ready,
                                                            true);
                                                } else {
                                                    String fsDrive =
                                                            a.activeLine != null
                                                                    ? NetdiskStore
                                                                            .detectDriveKeyFromLineName(
                                                                                    a.activeLine
                                                                                            .rawName())
                                                                    : "";
                                                    boolean fsIso =
                                                            BlurayIsoProxy.isIsoTarget(ep.url, ep)
                                                                    || playUrl.contains("/bluray/");
                                                    long prepareTimeoutMs =
                                                            resolveVodPrepareTimeoutMs(
                                                                    fsDrive,
                                                                    "baidu".equals(fsDrive),
                                                                    fsIso);
                                                    if (prepareTimeoutMs > 0L) {
                                                        a.ui.postDelayed(
                                                                () -> {
                                                                    if (!isFullscreenSessionActive(
                                                                                    a, ticket,
                                                                                    sessionId)
                                                                            || a.prepared
                                                                            || a.player != ready
                                                                            || isFullscreenIsoProbeInFlight(
                                                                                    a, ready)) {
                                                                        return;
                                                                    }
                                                                    if (tryAdvanceQualityOrLiveStream(
                                                                            a, ticket, sessionId, s,
                                                                            v, ep)) {
                                                                        return;
                                                                    }
                                                                    try {
                                                                        ready.release();
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    if (a.player == ready) {
                                                                        a.player = null;
                                                                    }
                                                                    BlurayIsoProxy
                                                                            .releaseInactiveLeases(
                                                                                    a);
                                                                    if (a.playerChrome != null) {
                                                                        a.playerChrome.setLoading(
                                                                                false);
                                                                    }
                                                                    a.playStatus.setText(
                                                                            "线路加载超时，请点击重试或切换线路");
                                                                    showControls(a, true);
                                                                },
                                                                prepareTimeoutMs);
                                                    }
                                                }
                                                return ready;
                                            },
                                            ex -> {
                                                AppLog.w(
                                                        "PlaybackController",
                                                        "player init failed",
                                                        ex);
                                                if (a.playerChrome != null) {
                                                    a.playerChrome.setLoading(false);
                                                }
                                                a.playStatus.setText(a.message(ex));
                                                showControls(a, true);
                                            });
                                } catch (Exception ex) {
                                    AppLog.w("PlaybackController", "player prepare failed", ex);
                                    a.ui.post(
                                            () -> {
                                                if (isFullscreenSessionActive(
                                                        a, ticket, sessionId)) {
                                                    if (a.playerChrome != null)
                                                        a.playerChrome.setLoading(false);
                                                    a.playStatus.setText(a.message(ex));
                                                    showControls(a, true);
                                                }
                                            });
                                }
                            });
                };
        VideoOutput.Listener surfaceListener =
                new VideoOutput.Listener() {
                    public void available(Surface value) {
                        activeSurface[0] = value;
                        if (!isFullscreenSessionActive(a, ticket, sessionId)) return;
                        if (a.player != null) {
                            a.player.setSurface(value);
                            VideoOutput vo = currentSurface[0];
                            if (vo != null && vo.getWidth() > 0 && vo.getHeight() > 0) {
                                a.player.setSurfaceSize(vo.getWidth(), vo.getHeight());
                            }
                            return;
                        }
                        launchPlayerInit.run();
                    }

                    public void resized(int width, int height) {
                        if (isFullscreenSessionActive(a, ticket, sessionId) && a.player != null) {
                            a.player.setSurfaceSize(width, height);
                        }
                    }

                    public void framePresented() {
                        if (isFullscreenSessionActive(a, ticket, sessionId) && a.player != null) {
                            a.player.onSurfaceFramePresented();
                        }
                    }

                    public void visibilityChanged(boolean visible) {
                        if (isFullscreenSessionActive(a, ticket, sessionId) && a.player != null) {
                            a.player.onSurfaceVisibilityChanged(visible);
                        }
                    }

                    public void destroyed() {
                        activeSurface[0] = null;
                        if (isFullscreenSessionActive(a, ticket, sessionId) && a.player != null) {
                            a.player.setSurface(null);
                        }
                    }
                };
        surfaceListenerRef[0] = surfaceListener;
        surface.listen(surfaceListener);
        if (!useSystemBackend) {
            launchPlayerInit.run();
        }
    }

    private static void bindFullscreenRuntimeListeners(
            final MainActivity a,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Episode ep,
            final VideoOutput surface,
            final PlaybackControls controls,
            final MoviePlayer ready,
            final String playUrl,
            final int ticket,
            final int sessionId) {
        ready.bindSubtitles(
                controls.subtitle,
                text -> {
                    if (ticket == a.generation) {
                        controls.lastSubtitle = String.valueOf(text);
                    }
                });
        ready.setOnTextTracksChangedListener(
                () -> {
                    if (ticket == a.generation
                            && a.player == ready
                            && a.playbackControls == controls) {
                        controls.onPlayerTextTracksChanged();
                    }
                });
        ready.setOnAudioTracksChangedListener(
                () -> {
                    if (ticket == a.generation
                            && a.player == ready
                            && a.playbackControls == controls) {
                        controls.onPlayerAudioTracksChanged();
                    }
                });
        ready.setOnHdrChangedListener(
                hdr -> {
                    if (ticket != a.generation || a.player != ready || a.isFinishing()) return;
                    boolean hdrSurface =
                            hdr && surface.usesSurfaceView() && ready.outputsHdrSurface();
                    surface.setHdrContent(hdr);
                    VideoOutput.setWindowHdrMode(a, hdrSurface);
                    if (a.playerChrome != null) {
                        a.playerChrome.setHdrSurfaceActive(hdrSurface);
                    }
                });
        ready.setOnBufferingListener(
                buf -> {
                    if (isFullscreenSessionActive(a, ticket, sessionId) && a.player == ready) {
                        SeekCommitGuard.forHost(a).buffering = buf;
                        NextEpisodePreloader.noteBufferingState(
                                buf, SystemClock.elapsedRealtime(), ready);
                        if ("live".equals(s.key)) {
                            if (buf) {
                                cancelFullscreenLiveHealthyReset(a);
                                if (a.prepared && a.playing) {
                                    armFullscreenLiveStallWatchdog(
                                            a, ticket, sessionId, s, v, ep, ready, false);
                                }
                            } else if (a.prepared) {
                                cancelFullscreenLiveStallWatchdog(a);
                                if (a.playing) {
                                    scheduleFullscreenLiveHealthyReset(
                                            a, ticket, sessionId, ready, ep);
                                }
                            }
                        }
                    }
                });
        ready.setOnPreparedListener(
                mp -> {
                    if (!isFullscreenSessionActive(a, ticket, sessionId) || a.player != ready)
                        return;
                    cancelFullscreenLiveStallWatchdog(a);
                    if ("live".equals(s.key)) {
                        scheduleFullscreenLiveHealthyReset(a, ticket, sessionId, ready, ep);
                    }
                    a.prepared = true;
                    a.historyFallbackInFlight = false;
                    a.historyFallbackBookmark = null;
                    if (a.migratingHistoryOldKey != null) {
                        String oldKey = a.migratingHistoryOldKey;
                        a.migratingHistoryOldKey = null;
                        if (a.playingBookmark == null || !oldKey.equals(a.playingBookmark.key())) {
                            CloudSyncDialog.removeHistoryWithTombstone(a, oldKey, null);
                        }
                    }
                    boolean hdr = mp.isHdrVideo();
                    boolean hdrSurface = hdr && surface.usesSurfaceView() && mp.outputsHdrSurface();
                    surface.setHdrContent(hdr);
                    VideoOutput.setWindowHdrMode(a, hdrSurface);
                    if (!hdrSurface && !a.isTvDevice()) {
                        boolean sdrToHdr =
                                !hdr && a.mobilePrefs().getBoolean(Prefs.SDR_TO_HDR_ENABLED, false);
                        VideoOutput.setWindowWideColorGamutMode(a, sdrToHdr);
                        if (!(mp instanceof MpvPlayer) && surface.supportsPicture()) {
                            PlaybackEffects.picture(
                                    surface, a.prefs.getInt(Prefs.PICTURE_EFFECT, 0), sdrToHdr);
                        }
                    }
                    if (a.playerChrome != null) {
                        a.playerChrome.setHdrSurfaceActive(hdrSurface);
                        a.playerChrome.setLoading(false);
                    }
                    SeekCommitGuard guard = SeekCommitGuard.forHost(a);
                    boolean startPaused = guard.pendingStartPaused;
                    guard.pendingStartPaused = false;
                    boolean shouldPlay = a.foreground && !startPaused;
                    a.playing = shouldPlay;
                    guard.buffering = false;
                    guard.reset(Math.max(0, mp.getCurrentPosition()));
                    if (shouldPlay) mp.start();
                    else mp.pause();
                    controls.prepared();
                    if (!"live".equals(s.key)
                            && a.foreground
                            && !ep.media.optBoolean("_dvColorWarned")) {
                        String rawEpOnly =
                                ep.media.optString("_episodeName", ep.name != null ? ep.name : "");
                        String dvLineName =
                                ep.media.optString(
                                        "_lineName",
                                        a.activeLine != null && a.activeLine.name != null
                                                ? a.activeLine.name
                                                : "");
                        boolean explicitSdrLine =
                                MpvPlayer.lineExplicitlyIndicatesStandardSdr(
                                        rawEpOnly + " " + dvLineName);
                        String dvEpName =
                                explicitSdrLine
                                        ? rawEpOnly.trim()
                                        : (rawEpOnly
                                                        + " "
                                                        + (v != null && v.title != null
                                                                ? v.title
                                                                : "")
                                                        + " "
                                                        + (v != null && v.remarks != null
                                                                ? v.remarks
                                                                : ""))
                                                .trim();
                        if (!explicitSdrLine
                                && MoviePlayer.looksLikeTranscodedDolbyVisionColorRisk(
                                        dvEpName, dvLineName, mp.activeVideoMimeType())) {
                            try {
                                ep.media.put("_dvColorWarned", true);
                            } catch (Exception ignored) {
                            }
                            boolean autoFixOn =
                                    !a.isTvDevice()
                                            && a.mobilePrefs()
                                                    .getBoolean(
                                                            Prefs.DOLBY_TRANSCODE_COLOR_FIX, true);
                            if (autoFixOn && mp instanceof MpvPlayer) {
                                a.toast("检测到杜比视界云转码流，已自动启用 IPT 色彩修复");
                            } else if (autoFixOn
                                    && MpvPlayer.isAvailable()
                                    && !ep.media.optBoolean("_mpvFallback")
                                    && !ep.media.optBoolean(MEDIA_KEY_TRY_MPV_FALLBACK)) {
                                try {
                                    ep.media.put(MEDIA_KEY_TRY_MPV_FALLBACK, true);
                                } catch (Exception ignored) {
                                }
                                int resumeNow = Math.max(0, mp.getCurrentPosition());
                                a.toast("检测到杜比视界云转码偏色，正在切换 MPV 修复色彩…");
                                swapFullscreenPlayerInPlace(a, s, v, ep, resumeNow, false);
                                return;
                            } else {
                                a.toast("纯杜比视界片源经转码易偏色，可在「更多工具 → 画面与音轨」开启杜比偏色修复");
                            }
                        }
                    }
                    savePlaybackHistoryOnPrepared(a);
                    a.playStatus.setText(
                            a.foreground
                                    ? ("live".equals(s.key)
                                            ? (a.isTvDevice()
                                                    ? "正在直播 · 上下换台 · 菜单键工具条"
                                                    : "正在直播 · 单击显示选台工具栏")
                                            : (a.isTvDevice()
                                                    ? "正在播放 · 确认暂停 · 上下键显示工具条"
                                                    : "正在播放 · 双击暂停 · 左右滑快进 · 上下滑调亮度音量"))
                                    : (a.isTvDevice() ? "已暂停 · 按确认继续" : "已暂停 · 双击继续"));
                    clock(a, ticket, sessionId);
                    if (a.changingMiniEpisode) {
                        a.changingMiniEpisode = false;
                        minimizePlayback(a);
                    } else if (a.foreground) {
                        if (a.playerLocked) {
                            showControls(a, false);
                        } else if ("live".equals(s.key)) {
                            showControls(a, false);
                            a.toast(
                                    "频道 "
                                            + (a.liveSession == null
                                                    ? ""
                                                    : (a.liveSession.index + 1) + " · ")
                                            + v.title);
                        } else scheduleHide(a);
                    }
                });
        ready.setOnVideoSizeChangedListener(
                (mp, w, h) -> {
                    if (ticket == a.generation && a.player == ready) {
                        if (w > 0 && h > 0 && mp.isHdrVideo()) {
                            boolean hdrSurface =
                                    surface.usesSurfaceView() && mp.outputsHdrSurface();
                            surface.setHdrContent(true);
                            VideoOutput.setWindowHdrMode(a, hdrSurface);
                            if (a.playerChrome != null) {
                                a.playerChrome.setHdrSurfaceActive(hdrSurface);
                            }
                        }
                        controls.resize(w, h);
                        if ("live".equals(s.key) && w > 0 && h > 0 && a.prefs != null) {
                            String updated =
                                    LiveQualityPolicy.recordStreamSuccess(
                                            a.prefs.getString(Prefs.LIVE_STREAM_METRICS, ""),
                                            ep.url,
                                            w,
                                            h,
                                            (int) mp.getFirstFrameMs(),
                                            System.currentTimeMillis());
                            a.prefs.edit().putString(Prefs.LIVE_STREAM_METRICS, updated).apply();
                        }
                    }
                });
        ready.setOnCompletionListener(
                mp -> {
                    if (ticket != a.generation
                            || sessionId != a.fullscreenPlaybackSession
                            || a.player != ready) return;
                    cancelFullscreenLiveStallWatchdog(a);
                    cancelFullscreenLiveHealthyReset(a);
                    if ("live".equals(s.key)
                            && tryAdvanceQualityOrLiveStream(a, ticket, sessionId, s, v, ep)) {
                        return;
                    }
                    if (a.markerHost != null) a.markerHost.abort();
                    finishCloudTransfer(a, ep, ready);
                    int curPos = ready.getCurrentPosition();
                    int liveDur = ready.getDuration();
                    int curDur = liveDur;
                    if (curDur <= 0
                            && a.playingBookmark != null
                            && a.playingBookmark.duration > 0) {
                        curDur = a.playingBookmark.duration;
                    }
                    int eofRetries =
                            Math.max(
                                    ep.media.optInt("_eofReconnectCount", 0),
                                    a.activeEpisode != null && a.activeEpisode.media != null
                                            ? a.activeEpisode.media.optInt("_eofReconnectCount", 0)
                                            : 0);
                    int lastRetryPos =
                            Math.max(
                                    ep.media.optInt("_eofReconnectLastPosMs", 0),
                                    a.activeEpisode != null && a.activeEpisode.media != null
                                            ? a.activeEpisode.media.optInt(
                                                    "_eofReconnectLastPosMs", 0)
                                            : 0);
                    if (shouldRetryPrematureEnd(
                                    "live".equals(s.key),
                                    MobileDownloads.DOWNLOAD_SITE_KEY.equals(s.key),
                                    isHlsStreamTarget(playUrl, ep),
                                    curPos,
                                    liveDur,
                                    eofRetries,
                                    lastRetryPos)
                            && a.activeLine != null
                            && a.activeEpisode != null) {
                        try {
                            ep.media.put("_eofReconnectCount", eofRetries + 1);
                            ep.media.put("_eofReconnectLastPosMs", curPos);
                            if (a.activeEpisode.media == null) {
                                a.activeEpisode.media = new JSONObject();
                            }
                            a.activeEpisode.media.put("_eofReconnectCount", eofRetries + 1);
                            a.activeEpisode.media.put("_eofReconnectLastPosMs", curPos);
                        } catch (Exception ignored) {
                        }
                        a.resumeAt = curPos;
                        if (a.isTvDevice()) a.toast("网络波动，正在断点续连…");
                        a.playStatus.setText("网络中断，正在断点续连…");
                        final Cms.Line retryLine = a.activeLine;
                        final Cms.Episode retryEp = a.activeEpisode;
                        a.ui.postDelayed(
                                () -> {
                                    if (isFullscreenRetrySessionActive(
                                            a, ticket, sessionId, retryLine, retryEp)) {
                                        resolvePlayer(a, s, v, retryLine, retryEp);
                                    }
                                },
                                450L);
                        return;
                    }
                    completeFullscreenVodEpisode(a, controls, curDur);
                });
        ready.setOnErrorListener(
                (mp, what, extra) -> {
                    if (ticket != a.generation
                            || sessionId != a.fullscreenPlaybackSession
                            || a.player != ready
                            || isFullscreenIsoProbeInFlight(a, ready)) return true;
                    cancelFullscreenLiveStallWatchdog(a);
                    cancelFullscreenLiveHealthyReset(a);
                    if (a.markerHost != null) a.markerHost.abort();
                    final int currentPos = mp.getCurrentPosition();
                    final int currentDur = mp.getDuration();
                    AppLog.w(
                            "PlaybackController",
                            "playerPage error what="
                                    + what
                                    + " extra="
                                    + extra
                                    + " engine="
                                    + mp.getClass().getSimpleName(),
                            null);
                    final Runnable continueErrorHandling =
                            () -> {
                                if (ticket != a.generation
                                        || sessionId != a.fullscreenPlaybackSession
                                        || a.player != ready) {
                                    return;
                                }
                                int effPos =
                                        currentPos > 0
                                                ? currentPos
                                                : (a.playingBookmark != null
                                                        ? Math.max(0, a.playingBookmark.position)
                                                        : 0);
                                int effDur =
                                        currentDur > 0
                                                ? currentDur
                                                : (a.playingBookmark != null
                                                        ? Math.max(0, a.playingBookmark.duration)
                                                        : 0);
                                if (shouldTreatErrorAsNaturalCompletion(
                                        "live".equals(s.key),
                                        a.prepared,
                                        ready instanceof MpvPlayer,
                                        what,
                                        effPos,
                                        effDur)) {
                                    finishCloudTransfer(a, ep, ready);
                                    completeFullscreenVodEpisode(a, controls, effDur);
                                    return;
                                }
                                if (!"live".equals(s.key)
                                        && !MobileDownloads.DOWNLOAD_SITE_KEY.equals(s.key)
                                        && ((what >= 2000 && what < 3000)
                                                || (ready instanceof MpvPlayer && what == -1))
                                        && (currentPos > 0
                                                || (a.activeLine != null
                                                        && !NetdiskStore.detectLineDriveKey(
                                                                        a.activeLine)
                                                                .isEmpty()))
                                        && a.activeLine != null
                                        && a.activeEpisode != null) {
                                    int ioRetries =
                                            Math.max(
                                                    ep.media.optInt("_ioReconnectCount", 0),
                                                    a.activeEpisode.media != null
                                                            ? a.activeEpisode.media.optInt(
                                                                    "_ioReconnectCount", 0)
                                                            : 0);
                                    if (ioRetries < 2) {
                                        try {
                                            ep.media.put("_ioReconnectCount", ioRetries + 1);
                                            if (a.activeEpisode.media != null) {
                                                a.activeEpisode.media.put(
                                                        "_ioReconnectCount", ioRetries + 1);
                                            }
                                        } catch (Exception ignored) {
                                        }
                                        a.resumeAt = currentPos;
                                        if (a.isTvDevice()) a.toast("连接波动，正在刷新播放链接并续播…");
                                        a.playStatus.setText("连接波动，正在刷新播放链接…");
                                        final Cms.Line retryLine = a.activeLine;
                                        final Cms.Episode retryEp = a.activeEpisode;
                                        a.ui.postDelayed(
                                                () -> {
                                                    if (isFullscreenRetrySessionActive(
                                                            a, ticket, sessionId, retryLine,
                                                            retryEp)) {
                                                        resolvePlayer(a, s, v, retryLine, retryEp);
                                                    }
                                                },
                                                500L);
                                        return;
                                    }
                                }
                                boolean autoSwitchKernel = shouldAutoSwitchKernel(a);
                                if (autoSwitchKernel
                                        && what != MpvPlayer.ERROR_WHAT_VIDEO_FREEZE
                                        && what != MpvPlayer.ERROR_WHAT_FD_LEAK
                                        && !"live".equals(s.key)
                                        && wasLoopbackCacheOrHlsUrl(playUrl)
                                        && ep.media != null
                                        && !ep.media.optBoolean(MEDIA_KEY_DIRECT_URL_FALLBACK)
                                        && a.activeLine != null
                                        && a.activeEpisode != null) {
                                    try {
                                        ep.media.put(MEDIA_KEY_DIRECT_URL_FALLBACK, true);
                                        clearTransientFallbackFlags(ep.media);
                                    } catch (Exception ignored) {
                                    }
                                    a.resumeAt =
                                            resolveFallbackResumePosition(
                                                    currentPos,
                                                    a.playingBookmark != null
                                                            ? a.playingBookmark.position
                                                            : 0,
                                                    a.resumeAt);
                                    if (a.isTvDevice()) a.toast("本地代理异常，已切换直连播放");
                                    a.playStatus.setText("本地代理异常，正在切换直连播放…");
                                    final Cms.Line retryLine = a.activeLine;
                                    final Cms.Episode retryEp = a.activeEpisode;
                                    final int retryPos = a.resumeAt;
                                    a.ui.post(
                                            () -> {
                                                if (isFullscreenRetrySessionActive(
                                                        a, ticket, sessionId, retryLine, retryEp)) {
                                                    if (!swapFullscreenPlayerInPlace(
                                                            a, s, v, ep, retryPos, false)) {
                                                        playerPage(a, s, v, ep);
                                                    }
                                                }
                                            });
                                    return;
                                }
                                int bookmarkPos =
                                        a.playingBookmark != null ? a.playingBookmark.position : 0;
                                if (mp instanceof MpvPlayer && what == -2) {
                                    try {
                                        ep.media.put(
                                                MEDIA_KEY_MPV_FREEZE_FROM_HWDEC,
                                                ((MpvPlayer) mp).currentHwdecForFreezeRetry());
                                    } catch (Exception ignored) {
                                    }
                                }
                                FullscreenFallbackAction kernelAction =
                                        decideFullscreenKernelFallback(
                                                mp instanceof MpvPlayer,
                                                what,
                                                a.prefs.getInt(Prefs.DECODER_MODE, 0),
                                                a.prefs.getInt(Prefs.PLAYER_ENGINE, 0),
                                                ep.media,
                                                mp.isUnsupportedDolbyVisionProfile5(),
                                                mp.softFallbackMode(),
                                                currentPos,
                                                bookmarkPos,
                                                a.resumeAt,
                                                autoSwitchKernel,
                                                MpvPlayer.isAvailable());
                                if (kernelAction.action != FullscreenFallbackAction.ACTION_NONE) {
                                    a.resumeAt = kernelAction.resumeAtMs;
                                    a.playStatus.setText(kernelAction.statusText);
                                    final Cms.Line retryLine = a.activeLine;
                                    final Cms.Episode retryEp = a.activeEpisode;
                                    final int retryPos = kernelAction.resumeAtMs;
                                    Runnable runFallback =
                                            () -> {
                                                if (isFullscreenRetrySessionActive(
                                                        a, ticket, sessionId, retryLine, retryEp)) {
                                                    if (!swapFullscreenPlayerInPlace(
                                                            a, s, v, ep, retryPos, false)) {
                                                        playerPage(a, s, v, ep);
                                                    }
                                                }
                                            };
                                    if (kernelAction.delayMs > 0L) {
                                        a.ui.postDelayed(runFallback, kernelAction.delayMs);
                                    } else {
                                        a.ui.post(runFallback);
                                    }
                                    return;
                                }
                                if (tryAdvanceQualityOrLiveStream(a, ticket, sessionId, s, v, ep)) {
                                    return;
                                }
                                if (v != null
                                        && v.lines != null
                                        && v.lines.size() > 1
                                        && a.activeLine != null) {
                                    int curLineIdx = v.lines.indexOf(a.activeLine);
                                    int hopCount = ep.media.optInt("_lineHopCount", 0);
                                    if (curLineIdx >= 0
                                            && hopCount < Math.min(3, v.lines.size() - 1)) {
                                        Cms.Line chosenHopLine = null;
                                        Cms.Episode chosenHopEp = null;
                                        Cms.Episode refEp =
                                                a.activeEpisode != null ? a.activeEpisode : ep;
                                        for (int off = 1; off < v.lines.size(); off++) {
                                            Cms.Line candLine =
                                                    v.lines.get(
                                                            (curLineIdx + off) % v.lines.size());
                                            if (candLine == null || candLine == a.activeLine)
                                                continue;
                                            Cms.Episode candEp =
                                                    findMatchingEpisode(
                                                            candLine, a.activeLine, refEp);
                                            if (candEp != null
                                                    && canAutoHopToLine(a, s, candLine, candEp)) {
                                                chosenHopLine = candLine;
                                                chosenHopEp = candEp;
                                                break;
                                            }
                                        }
                                        final Cms.Line nextLine = chosenHopLine;
                                        final Cms.Episode nextEp = chosenHopEp;
                                        if (nextLine != null && nextEp != null) {
                                            try {
                                                nextEp.media.put("_lineHopCount", hopCount + 1);
                                            } catch (Exception ignored) {
                                            }
                                            a.resumeAt = mp.getCurrentPosition();
                                            a.playStatus.setText(
                                                    "当前线路异常，正在切换至 " + nextLine.name + "…");
                                            final Cms.Line origLine = a.activeLine;
                                            final Cms.Episode origEp = a.activeEpisode;
                                            a.ui.post(
                                                    () -> {
                                                        if (isFullscreenRetrySessionActive(
                                                                a, ticket, sessionId, origLine,
                                                                origEp)) {
                                                            rememberEpisodeOnBackStack(
                                                                    a, nextLine, nextEp);
                                                            resolvePlayer(
                                                                    a, s, v, nextLine, nextEp);
                                                        }
                                                    });
                                            return;
                                        }
                                    }
                                }
                                if (tryHistoryCrossSourceFailover(
                                        a, s, Math.max(0, mp.getCurrentPosition()), "原片源播放失败")) {
                                    return;
                                }
                                stopEmbySession(a);
                                String failMessage =
                                        mp.getFailureMessage(what)
                                                + (autoSwitchKernel ? "" : "（自动切核已关闭）")
                                                + "（"
                                                + what
                                                + "）";
                                if (a.player == ready) {
                                    a.player = null;
                                }
                                detachAllPlayerListeners(ready);
                                try {
                                    ready.setSurface(null);
                                } catch (Throwable ignored) {
                                }
                                try {
                                    ready.release();
                                } catch (Throwable ignored) {
                                }
                                a.prepared = false;
                                a.playing = false;
                                a.syncAutoPip();
                                if (a.playerChrome != null) a.playerChrome.setLoading(false);
                                a.playStatus.setText(failMessage);
                                showControls(a, true);
                            };

                    if (shouldProbeIsoOnPlaybackError(
                            "live".equals(s.key), mp instanceof MpvPlayer, what, a.prepared, ep)) {
                        try {
                            if (ep.media != null) {
                                ep.media.put(MEDIA_KEY_ISO_PROBE_ATTEMPTED, true);
                            }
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
                                Cms.inheritedHeaders(s.api, ep.url, s.headers);
                        Cms.mergeHeaders(probeHeaders, ep.headers);
                        final Cms.Line retryLine = a.activeLine;
                        final Cms.Episode retryEp = a.activeEpisode;
                        final int retryPos =
                                resolveFallbackResumePosition(
                                        currentPos,
                                        a.playingBookmark != null ? a.playingBookmark.position : 0,
                                        a.resumeAt);
                        if (a.playStatus != null) {
                            a.playStatus.setText("正在识别媒体格式…");
                        }
                        ISO_PROBE_IN_FLIGHT.put(a, ready);
                        PLAYER_RESOLVE.execute(
                                () -> {
                                    boolean detectedIso = false;
                                    try {
                                        detectedIso =
                                                BlurayIsoProxy.probeIsIsoStream(
                                                        probeTarget, probeHeaders);
                                    } catch (Throwable ignored) {
                                    }
                                    final boolean detectedIsoResult = detectedIso;
                                    a.ui.post(
                                            () -> {
                                                if (ISO_PROBE_IN_FLIGHT.get(a) == ready) {
                                                    ISO_PROBE_IN_FLIGHT.remove(a);
                                                }
                                                if (!isFullscreenRetrySessionActive(
                                                                a, ticket, sessionId, retryLine,
                                                                retryEp)
                                                        || a.player != ready) {
                                                    return;
                                                }
                                                if (detectedIsoResult) {
                                                    try {
                                                        if (ep.media != null) {
                                                            ep.media.put("_isoHint", true);
                                                            ep.media.remove(
                                                                    MEDIA_KEY_DIRECT_URL_FALLBACK);
                                                            clearTransientFallbackFlags(ep.media);
                                                        }
                                                    } catch (Exception ignored) {
                                                    }
                                                    a.resumeAt = retryPos;
                                                    if (a.playStatus != null) {
                                                        a.playStatus.setText(
                                                                "检测到蓝光/DVD 原盘镜像，正在挂载正片流…");
                                                    }
                                                    if (!swapFullscreenPlayerInPlace(
                                                            a, s, v, ep, retryPos, false)) {
                                                        playerPage(a, s, v, ep);
                                                    }
                                                } else {
                                                    continueErrorHandling.run();
                                                }
                                            });
                                });
                        return true;
                    }
                    continueErrorHandling.run();
                    return true;
                });
    }

    static boolean isPlayerLocked(MainActivity a) {
        return a != null && !a.isTvDevice() && a.playerLocked;
    }

    static void setPlayerLocked(MainActivity a, boolean locked) {
        if (a == null || a.isTvDevice() || a.playerLocked == locked) return;
        if (locked) {
            finishSeek(a, false);
            if (a.touchPlayerGesture != null) {
                a.touchPlayerGesture.cancelActiveGesture();
            }
            if (a.playbackControls != null) {
                a.playbackControls.sliderSeeking = false;
                a.playbackControls.touchSeeking = false;
                if (a.playbackControls.activeDialog != null) {
                    a.playbackControls.activeDialog.dismiss();
                    a.playbackControls.activeDialog = null;
                    a.playbackControls.dialogOpen = false;
                }
            }
            showControls(a, false);
            a.playerLocked = true;
            if (android.os.Build.VERSION.SDK_INT >= 18) {
                a.setRequestedOrientation(
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED);
            }
            setUnlockButtonVisible(a, true, true);
            if (a.touchPlayerGesture != null) {
                a.touchPlayerGesture.showBriefNotice("已锁定播放界面 · 防误触开启");
            }
        } else {
            a.playerLocked = false;
            a.setRequestedOrientation(
                    a.isPortrait()
                            ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            setUnlockButtonVisible(a, false, false);
            showControls(a, true);
            if (a.touchPlayerGesture != null) {
                a.touchPlayerGesture.showBriefNotice("已解锁播放界面");
            }
        }
    }

    static void setUnlockButtonVisible(MainActivity a, boolean visible, boolean autoHide) {
        if (a == null) return;
        if (a.hideLockButton != null) {
            a.ui.removeCallbacks(a.hideLockButton);
        }
        if (a.playerChrome != null && a.playerChrome.unlockPill != null) {
            View pill = a.playerChrome.unlockPill;
            boolean show = visible && a.playerLocked;
            a.playerChrome.unlockPillShown = show;
            if (!a.isTvDevice() && UiCompat.isAttached(pill)) {
                MobileMotion.crossfadeVisibility(
                        pill,
                        show,
                        0f,
                        0.94f,
                        show ? MotionTokens.DURATION_STANDARD_MS : MotionTokens.DURATION_FAST_MS,
                        true);
            } else {
                pill.animate().cancel();
                pill.setAlpha(1f);
                pill.setScaleX(1f);
                pill.setScaleY(1f);
                pill.setVisibility(show ? View.VISIBLE : View.GONE);
            }
        }
        if (visible && autoHide && a.playerLocked) {
            a.hideLockButton =
                    () -> {
                        if (a.playerLocked) {
                            setUnlockButtonVisible(a, false, false);
                        }
                    };
            a.ui.postDelayed(a.hideLockButton, 3500L);
        }
    }

    static void toggleUnlockButton(MainActivity a) {
        if (a == null || !a.playerLocked) return;
        boolean currentlyVisible =
                a.playerChrome != null
                        && a.playerChrome.unlockPill != null
                        && (!a.isTvDevice()
                                ? a.playerChrome.unlockPillShown
                                : a.playerChrome.unlockPill.getVisibility() == View.VISIBLE);
        setUnlockButtonVisible(a, !currentlyVisible, !currentlyVisible);
    }

    static void revealLockedHint(MainActivity a) {
        if (a == null || !a.playerLocked) return;
        setUnlockButtonVisible(a, true, true);
        if (a.touchPlayerGesture != null) {
            a.touchPlayerGesture.showBriefNotice("屏幕已锁定 · 点击解锁恢复操作");
        }
    }

    static void showControls(MainActivity a, boolean visible) {
        showControls(a, visible, false);
    }

    static void showControls(MainActivity a, boolean visible, boolean progressOnly) {
        if (!visible) finishSeek(a, false);
        if (visible && a.playerChrome != null) a.playerChrome.cancelEpisodeHoldSwitch();
        if (a.miniMode && visible) return;
        if (a.playerLocked && visible) {
            setUnlockButtonVisible(a, true, true);
            return;
        }
        if (a.foldableTabletop != null && a.foldableTabletop.isTabletopActive()) {
            a.controlsVisible = false;
            if (a.playerOverlay != null) {
                a.playerOverlay.animate().cancel();
                a.playerOverlay.setAlpha(0f);
                a.playerOverlay.setVisibility(View.GONE);
            }
            if (a.hideControls != null) a.ui.removeCallbacks(a.hideControls);
            return;
        }
        boolean changed = a.controlsVisible != visible;
        a.controlsVisible = visible;
        if (visible && a.playClock != null && a.player != null && a.prepared) {
            try {
                int rawPos = a.player.getCurrentPosition();
                int displayPos =
                        a.playbackControls != null
                                ? a.playbackControls.displayPosition(rawPos)
                                : rawPos;
                int dur = a.player.getDuration();
                if (dur <= 0 && a.playingBookmark != null && a.playingBookmark.duration > 0) {
                    dur = a.playingBookmark.duration;
                }
                String clockText =
                        formatTime(displayPos)
                                + " / "
                                + (dur > 0 ? formatTime(dur) : (a.isLive() ? "直播" : "--:--"));
                if (!clockText.contentEquals(a.playClock.getText())) {
                    a.playClock.setText(clockText);
                }
            } catch (Exception ignored) {
            }
        }
        boolean wasProgressOnly = a.playerChrome != null && a.playerChrome.progressOnlyMode;
        if (a.playerChrome != null) {
            if (visible || a.isTvDevice()) {
                a.playerChrome.setProgressOnlyMode(visible && progressOnly);
            }
        }
        if (a.playbackControls != null) a.playbackControls.visible(visible);
        if (a.playerChrome != null) a.playerChrome.update();
        if (a.playerOverlay != null) {
            if (!a.isTvDevice() && a.playerChrome != null) {
                a.playerChrome.animateMobileControlsVisibility(
                        visible, visible && progressOnly, changed, wasProgressOnly);
                if (!visible && a.root != null) {
                    a.root.requestFocus();
                }
            } else {
                a.playerOverlay.animate().cancel();
                if (visible) {
                    a.playerOverlay.setAlpha(1f);
                    a.playerOverlay.setTranslationY(0f);
                    a.playerOverlay.setVisibility(View.VISIBLE);
                } else {
                    a.playerOverlay.setAlpha(0f);
                    a.playerOverlay.setVisibility(View.GONE);
                    if (a.root != null) {
                        a.root.requestFocus();
                    }
                }
            }
        }
        if (visible) {
            if (changed && a.playbackControls != null && a.isTvDevice()) {
                a.playbackControls.timeline.requestFocus();
            }
            scheduleHide(a);
        } else if (a.hideControls != null) a.ui.removeCallbacks(a.hideControls);
    }

    static void scheduleHide(MainActivity a) {
        if (a.hideControls != null) a.ui.removeCallbacks(a.hideControls);
        a.hideControls =
                () -> {
                    if (a.prepared
                            && a.playing
                            && (a.playbackControls == null || !a.playbackControls.dialogOpen))
                        showControls(a, false);
                };
        a.ui.postDelayed(a.hideControls, 5000);
    }

    static void clock(MainActivity a, int ticket) {
        clock(a, ticket, a != null ? a.fullscreenPlaybackSession : 0);
    }

    static void clock(MainActivity a, int ticket, int sessionId) {
        if (ticket != a.generation
                || sessionId != a.fullscreenPlaybackSession
                || a.player == null
                || !a.prepared) return;
        a.syncAutoPip();
        updateInMemoryBookmark(a);
        savePlaybackHistory(a, false);
        try {
            if (a.embyReporter != null)
                a.embyReporter.update(a.player.getCurrentPosition(), !a.player.isPlaying());
            if (a.seekGesture.active) previewSeek(a);
            else if (a.playbackControls == null || !a.playbackControls.isUserSeeking()) {
                int rawPos = a.player.getCurrentPosition();
                int displayPos =
                        a.playbackControls != null
                                ? a.playbackControls.displayPosition(rawPos)
                                : rawPos;
                int dur = a.player.getDuration();
                if (dur <= 0 && a.playingBookmark != null && a.playingBookmark.duration > 0) {
                    dur = a.playingBookmark.duration;
                }
                if (a.playerChrome != null) {
                    a.playerChrome.updatePlaybackHud(displayPos, dur, a.isLive());
                }
                if (a.controlsVisible && a.playClock != null) {
                    String clockText =
                            formatTime(displayPos)
                                    + " / "
                                    + (dur > 0 ? formatTime(dur) : (a.isLive() ? "直播" : "--:--"));
                    if (!clockText.contentEquals(a.playClock.getText())) {
                        a.playClock.setText(clockText);
                    }
                }
                if (a.playbackControls != null) a.playbackControls.tick();
                a.player.checkVideoStallOnTick(a.foreground);
                if (a.playbackControls != null) {
                    NextEpisodePreloader.maybeScheduleOnTick(
                            a,
                            ticket,
                            sessionId,
                            a.playbackControls.site,
                            a.playbackControls.video,
                            a.activeLine,
                            a.activeEpisode,
                            a.player,
                            rawPos,
                            dur);
                }
            }
            if (a.playerChrome != null) a.playerChrome.update();
            if (a.foldableTabletop != null) a.foldableTabletop.onPlaybackTick();
        } catch (Exception ignored) {
        }
        a.ui.postDelayed(() -> clock(a, ticket, sessionId), 1000);
    }

    static void togglePlayback(MainActivity a) {
        if (a.player == null || !a.prepared) return;
        if (a.embyReporter == null
                && a.playbackControls != null
                && a.playbackControls.site != null
                && a.playbackControls.site.api != null
                && a.playbackControls.site.api.startsWith(MobileEmbyLibrary.PREFIX)) {
            a.resumeAt = -1;
            resolvePlayer(
                    a,
                    a.playbackControls.site,
                    a.playbackControls.video,
                    a.activeLine,
                    a.activeEpisode);
            return;
        }
        try {
            if (a.player.isPlaying()) {
                a.player.pause();
                a.playing = false;
                cancelFullscreenLiveStallWatchdog(a);
                cancelFullscreenLiveHealthyReset(a);
                savePlaybackHistory(a, true);
                a.playStatus.setText(a.isTvDevice() ? "已暂停 · 按确认继续" : "已暂停 · 双击继续");
            } else {
                if (a.player.getDuration() > 0
                        && a.player.getCurrentPosition() >= a.player.getDuration() - 300)
                    a.player.seekTo(0);
                a.player.start();
                a.playing = true;
                if (a.playbackControls != null
                        && a.playbackControls.site != null
                        && "live".equals(a.playbackControls.site.key)
                        && a.playbackControls.resolved != null) {
                    boolean nowBuffering = SeekCommitGuard.forHost(a).buffering;
                    try {
                        nowBuffering = nowBuffering || a.player.isBuffering();
                    } catch (Throwable ignored) {
                    }
                    if (nowBuffering) {
                        SeekCommitGuard.forHost(a).buffering = true;
                        armFullscreenLiveStallWatchdog(
                                a,
                                a.generation,
                                a.fullscreenPlaybackSession,
                                a.playbackControls.site,
                                a.playbackControls.video,
                                a.playbackControls.resolved,
                                a.player,
                                false);
                    } else {
                        scheduleFullscreenLiveHealthyReset(
                                a,
                                a.generation,
                                a.fullscreenPlaybackSession,
                                a.player,
                                a.playbackControls.resolved);
                    }
                }
                a.playStatus.setText(
                        a.isTvDevice()
                                ? "正在播放 · 确认暂停 · 上下键显示工具条"
                                : "正在播放 · 双击暂停 · 左右滑快进 · 上下滑调亮度音量");
            }
            a.syncAutoPip();
            if (a.playerChrome != null) a.playerChrome.update();
            if (a.foldableTabletop != null) a.foldableTabletop.syncDynamicStates();
            if (a.embyReporter != null)
                a.embyReporter.update(a.player.getCurrentPosition(), !a.playing);
        } catch (Exception error) {
            AppLog.w("PlaybackController", "togglePlayback failed", error);
        }
    }

    static void beginSeek(MainActivity a, int direction) {
        if (a.player == null || !a.prepared || a.player.getDuration() <= 0) return;
        int position = a.seekGesture.active ? a.seekGesture.target : a.player.getCurrentPosition();
        if (!a.seekGesture.active) a.seekStatus = a.playStatus.getText().toString();
        a.seekGesture.begin(
                direction, position, a.player.getDuration(), SystemClock.uptimeMillis());
        showControls(a, true, a.isTvDevice());
        if (a.playbackControls != null && a.isTvDevice()) {
            a.playbackControls.timeline.requestFocus();
        }
        previewSeek(a);
        a.ui.removeCallbacks(a.seekPulse);
        a.ui.postDelayed(a.seekPulse, 100);
    }

    static void previewSeek(MainActivity a) {
        if (!a.seekGesture.active || a.playbackControls == null) return;
        a.playbackControls.timeline.setProgress(a.seekGesture.target);
        a.playClock.setText(
                formatTime(a.seekGesture.target) + " / " + formatTime(a.seekGesture.duration));
        long now = SystemClock.uptimeMillis();
        int seekSpeed = a.seekGesture.speed(now);
        boolean accel = a.seekGesture.accelerated(now);
        String msg =
                (a.seekGesture.direction > 0 ? "快进" : "快退")
                        + (seekSpeed > 0
                                ? (accel ? " · 加速 " : " · ") + seekSpeed + " 秒/秒"
                                : " · 15 秒")
                        + " · 松开跳转";
        if (a.playStatus != null) a.playStatus.setText(msg);
        if (a.playerChrome != null && a.playerChrome.seekHint != null) {
            a.playerChrome.seekHint.setText(msg);
        }
    }

    static void finishSeek(MainActivity a, boolean commit) {
        if (!a.seekGesture.active) return;
        a.seekGesture.advance(SystemClock.uptimeMillis());
        int target = a.seekGesture.target;
        a.seekGesture.cancel();
        a.ui.removeCallbacks(a.seekPulse);
        if (commit && a.player != null && a.prepared) {
            SeekCommitGuard.forHost(a).beginSeek(target);
            a.player.seekTo(target);
            if (a.playbackControls != null) {
                a.playbackControls.recordUserSeek(target);
            }
            // Do NOT persist unconfirmed target to WatchHistory before playback reaches & advances
            // at the destination; SeekCommitGuard commits it once confirmed.
        }
        if (a.playStatus != null) a.playStatus.setText(a.seekStatus);
        if (a.playerChrome != null && a.playerChrome.seekHint != null) {
            a.playerChrome.seekHint.setText("");
        }
        if (a.player != null && a.prepared && a.playbackControls != null) {
            int position = commit ? target : a.player.getCurrentPosition();
            int dur = a.player.getDuration();
            a.playbackControls.timeline.setProgress(position);
            a.playClock.setText(formatTime(position) + " / " + formatTime(dur));
            if (a.playerChrome != null) {
                a.playerChrome.updatePlaybackHud(
                        a.playbackControls.displayPosition(position), dur, a.isLive());
            }
        }
        if (commit) scheduleHide(a);
    }

    static boolean tryAdvanceQualityOrLiveStream(
            MainActivity a, int ticket, Cms.Site s, Cms.Video v, Cms.Episode ep) {
        return tryAdvanceQualityOrLiveStream(
                a, ticket, a != null ? a.fullscreenPlaybackSession : 0, s, v, ep);
    }

    static boolean tryAdvanceQualityOrLiveStream(
            MainActivity a, int ticket, int sessionId, Cms.Site s, Cms.Video v, Cms.Episode ep) {
        if ("live".equals(s.key) && a.prefs != null && ep.url != null && !ep.url.isEmpty()) {
            String failedMetrics =
                    LiveQualityPolicy.recordStreamFailure(
                            a.prefs.getString(Prefs.LIVE_STREAM_METRICS, ""),
                            ep.url,
                            System.currentTimeMillis());
            a.prefs.edit().putString(Prefs.LIVE_STREAM_METRICS, failedMetrics).apply();
        }
        JSONArray qualities = ep.media.optJSONArray("qualities");
        int qIdx = ep.media.optInt("_qualityIdx", 0);
        if (qualities == null || qualities.length() <= 1) return false;
        int nextIdx;
        int nextTried = ep.media.optInt("_liveFailoverTried", 0);
        if ("live".equals(s.key)) {
            nextIdx = -1;
            int probeIdx = qIdx;
            int probeTried = nextTried;
            while (probeTried < qualities.length() - 1) {
                int candIdx =
                        LiveQualityPolicy.nextFailoverStreamIndex(
                                probeIdx, qualities.length(), probeTried);
                if (candIdx < 0) break;
                probeTried++;
                JSONObject candQ = qualities.optJSONObject(candIdx);
                String candUrl = candQ != null ? candQ.optString("url", "") : "";
                if (!candUrl.isEmpty()) {
                    nextIdx = candIdx;
                    nextTried = probeTried;
                    break;
                }
                probeIdx = candIdx;
            }
            if (nextIdx < 0) return false;
        } else {
            if (qIdx + 1 >= qualities.length()) return false;
            nextIdx = qIdx + 1;
        }
        JSONObject nextQ = qualities.optJSONObject(nextIdx);
        String nextUrl = nextQ != null ? nextQ.optString("url", "") : "";
        if (nextUrl.isEmpty()) return false;
        cancelFullscreenLiveStallWatchdog(a);
        cancelFullscreenLiveHealthyReset(a);
        try {
            ep.media.put("_qualityIdx", nextIdx);
            if ("live".equals(s.key)) {
                ep.media.put("_liveFailoverTried", nextTried);
            }
            clearTransientFallbackFlags(ep.media);
            ep.media.remove(MEDIA_KEY_DIRECT_URL_FALLBACK);
            ep.media.remove(MEDIA_KEY_MPV_INCOMPATIBLE_DASH);
            ep.media.remove(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS);
        } catch (Exception ignored) {
        }
        applyCandidateHeaders(s, ep, nextQ);
        final Cms.Line retryLine = a.activeLine;
        final Cms.Episode retryEp = a.activeEpisode;
        final boolean onPlayerScreen = a.current != null && a.current.player;
        if (LiveQualityPolicy.isEmbyLiveUrl(nextUrl)) {
            if ("live".equals(s.key)) {
                syncLiveSessionStream(a, nextUrl, nextUrl);
            }
            if (onPlayerScreen) {
                ++a.fullscreenPlaybackSession;
                if (a.player != null) {
                    MoviePlayer outgoing = a.player;
                    a.player = null;
                    a.prepared = false;
                    a.playing = false;
                    detachAllPlayerListeners(outgoing);
                    try {
                        outgoing.setSurface(null);
                    } catch (Throwable ignored) {
                    }
                    try {
                        outgoing.release();
                    } catch (Throwable ignored) {
                    }
                    a.syncAutoPip();
                }
                final int embySessionId = a.fullscreenPlaybackSession;
                a.ui.post(
                        () -> {
                            if (isFullscreenRetrySessionActive(
                                    a, ticket, embySessionId, retryLine, retryEp)) {
                                LiveController.playEmbyLiveAsync(a, s, v, ep, nextUrl);
                            }
                        });
            } else {
                a.ui.post(
                        () -> {
                            if (!a.isFinishing() && !a.isDestroyed() && a.generation == ticket) {
                                LiveController.playEmbyLiveAsync(a, s, v, ep, nextUrl);
                            }
                        });
            }
            return true;
        }
        ep.url = LocalProxy.rewrite(nextUrl);
        if ("live".equals(s.key)) {
            syncLiveSessionStream(a, nextUrl, ep.url);
        }
        String qName = nextQ.optString("name", "备用线路");
        if (a.playStatus != null) {
            a.playStatus.setText("正在切换至 " + qName + "…");
        }
        if (a.playerChrome != null) {
            a.playerChrome.setLoadingStatus("正在切换至 " + qName + "…", null);
        }
        a.ui.post(
                () -> {
                    if (onPlayerScreen) {
                        if (isFullscreenRetrySessionActive(
                                a, ticket, sessionId, retryLine, retryEp)) {
                            playerPage(a, s, v, ep);
                        }
                    } else if (!a.isFinishing() && !a.isDestroyed() && a.generation == ticket) {
                        LiveController.openLivePlayerScreen(a, s, v, ep);
                    }
                });
        return true;
    }

    static void syncLiveSessionStream(MainActivity a, String nextUrl, String resolvedUrl) {
        if (a == null) return;
        LiveSession session = readLiveSessionSafe(a);
        if (session == null || session.source == null) return;
        LiveCatalog.Channel activeCh = session.activeChannel();
        if (activeCh == null || activeCh.streams == null || activeCh.streams.isEmpty()) return;
        String udpxy = a.prefs != null ? a.prefs.getString(Prefs.LIVE_UDPXY_URL, "") : "";
        String normNext = nextUrl == null ? "" : nextUrl.trim();
        String normResolved = resolvedUrl == null ? "" : resolvedUrl.trim();
        LiveCatalog.Stream matchedSt = null;
        int matchedIdx = -1;
        for (int i = 0; i < activeCh.streams.size(); i++) {
            LiveCatalog.Stream cand = activeCh.streams.get(i);
            if (cand == null || cand.url == null) continue;
            String rawCand = cand.url.trim();
            String rewrittenCand = LocalProxy.rewrite(rawCand);
            String multicastRewritten = LiveQualityPolicy.rewriteMulticastUrl(rawCand, udpxy);
            String proxyMulticast = LocalProxy.rewrite(multicastRewritten);
            if ((!normNext.isEmpty()
                            && (normNext.equals(rawCand)
                                    || normNext.equals(rewrittenCand)
                                    || normNext.equals(multicastRewritten)
                                    || normNext.equals(proxyMulticast)))
                    || (!normResolved.isEmpty()
                            && (normResolved.equals(rawCand)
                                    || normResolved.equals(rewrittenCand)
                                    || normResolved.equals(multicastRewritten)
                                    || normResolved.equals(proxyMulticast)))) {
                matchedSt = cand;
                matchedIdx = i;
                break;
            }
        }
        if (matchedSt != null) {
            session.currentStreamUrl = matchedSt.url;
            session.currentStreamIndex = matchedIdx;
            int gIdx =
                    session.currentGroupIndex >= 0
                            ? session.currentGroupIndex
                            : session.findGroupIndexForChannel(activeCh);
            LiveCatalog.Group grp =
                    (session.catalog != null && gIdx >= 0 && gIdx < session.catalog.groups.size())
                            ? session.catalog.groups.get(gIdx)
                            : null;
            MobileLivePage.saveLastChannel(
                    a, session.source, grp, Math.max(0, gIdx), activeCh, matchedSt);
        }
    }

    static void applyCandidateHeaders(Cms.Site s, Cms.Episode ep, JSONObject qObj) {
        if (ep == null || qObj == null) return;
        ep.headers.clear();
        if (s != null && !"live".equals(s.key)) {
            ep.headers.putAll(s.headers);
        }
        if ((s == null || !"live".equals(s.key)) && ep.media != null) {
            for (String hKey : new String[] {"header", "headers"}) {
                Object value = ep.media.opt(hKey);
                if (value instanceof String) {
                    try {
                        value = new JSONObject((String) value);
                    } catch (org.json.JSONException ignored) {
                    }
                }
                if (value instanceof JSONObject) {
                    MediaOptions.headers(ep.headers, (JSONObject) value);
                }
            }
            for (String key : new String[] {"User-Agent", "UA", "ua"}) {
                String val = ep.media.optString(key, "");
                if (!val.isEmpty()) MediaOptions.put(ep.headers, "User-Agent", val);
            }
            for (String key : new String[] {"Referer", "referer"}) {
                String val = ep.media.optString(key, "");
                if (!val.isEmpty()) MediaOptions.put(ep.headers, "Referer", val);
            }
        }
        JSONObject hs = qObj.optJSONObject("headers");
        if (hs != null) {
            java.util.Iterator<String> keys = hs.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String val = hs.optString(k, "");
                if (!val.isEmpty()) MediaOptions.put(ep.headers, k, val);
            }
        }
        if (s != null && "live".equals(s.key)) {
            s.headers.clear();
            s.headers.putAll(ep.headers);
            if (!LiveQualityPolicy.isEmbyLiveUrl(qObj.optString("url", ""))) {
                ep.media.remove("embySession");
                s.api = qObj.optString("url", "");
            }
        }
        String mime = qObj.optString("mimeType", "").trim();
        if (ep.media != null) {
            JSONObject qExtra = qObj.optJSONObject("extra");
            if (qExtra != null) {
                try {
                    ep.media.put("extra", new JSONObject(qExtra.toString()));
                } catch (Exception ignored) {
                }
            }
        }
        JSONObject drm = qObj.optJSONObject("drm");
        try {
            if (ep.media != null) {
                if (!mime.isEmpty()) ep.media.put("mimeType", mime);
                else ep.media.remove("mimeType");
                if (drm != null) ep.media.put("drm", new JSONObject(drm.toString()));
                else ep.media.remove("drm");
                String prevBlurayLease = ep.media.optString("_blurayLeaseId", "").trim();
                clearTransientFallbackFlags(ep.media);
                ep.media.remove(MEDIA_KEY_DIRECT_URL_FALLBACK);
                ep.media.remove(MEDIA_KEY_MPV_INCOMPATIBLE_DASH);
                ep.media.remove(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS);
                ep.media.remove(MEDIA_KEY_PROACTIVE_DOVI_MPV);
                ep.media.remove(MEDIA_KEY_FORCE_MPV_SOFTWARE_DOVI);
                ep.media.remove("_blurayLeaseId");
                ep.media.remove("_isoHint");
                ep.media.remove(MEDIA_KEY_ISO_PROBE_ATTEMPTED);
                ep.media.remove(MEDIA_KEY_PROACTIVE_BLURAY_MPV);
                ep.media.remove(MEDIA_KEY_BLURAY_HARDWARE_DOVI);
                if (!prevBlurayLease.isEmpty()) {
                    BlurayIsoProxy.releaseLeaseIfActive(prevBlurayLease);
                }
            }
        } catch (Exception ignored) {
        }
    }

    static void savePlaybackHistoryOnPrepared(MainActivity a) {
        if (a.privateMode) return;
        if (a.player == null || !a.prepared || a.playingBookmark == null) return;
        updateInMemoryBookmark(a);
        a.lastBookmarkSave = a.playingBookmark.updated;
        final WatchHistory.Entry snapshot = cloneBookmark(a.playingBookmark);
        if (a.prefs != null && snapshot != null) {
            WatchHistory.enqueueUpsert(a.historyPersistence(), snapshot);
            MobileDynamicPill.markPlaybackReturned();
        }
        CloudSyncDialog.scheduleAutoPush(a, false);
    }

    static void savePlaybackHistory(MainActivity a, boolean force) {
        if (a.privateMode) return;
        if (a.player == null || !a.prepared || a.playingBookmark == null) return;
        updateInMemoryBookmark(a);
        if (a.playingBookmark.position < 1000 && a.playingBookmark.position == 0) return;
        long now = System.currentTimeMillis();
        if (!force && now - a.lastBookmarkSave < DISK_SAVE_INTERVAL_MS) return;
        a.lastBookmarkSave = now;
        final WatchHistory.Entry snapshot = cloneBookmark(a.playingBookmark);
        if (a.prefs != null && snapshot != null) {
            WatchHistory.enqueueUpsert(a.historyPersistence(), snapshot);
            MobileDynamicPill.markPlaybackReturned();
        }
        CloudSyncDialog.scheduleAutoPush(a, force);
    }

    static void stopEmbySession(MainActivity a) {
        if (a.embyReporter == null) return;
        int position = 0;
        try {
            if (a.player != null && a.prepared) position = a.player.getCurrentPosition();
        } catch (Exception ignored) {
        }
        a.embyReporter.stop(position);
        a.embyReporter = null;
    }

    static final int ENGINE_MEDIA3 = 0;
    static final int ENGINE_SYSTEM = 1;
    static final int ENGINE_IJK = 2;
    static final int ENGINE_MPV = 3;
    static final String MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS = "_mpvIncompatibleLocalHls";
    static final String MEDIA_KEY_MPV_INCOMPATIBLE_DASH = "_mpvIncompatibleDash";
    static final String MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV = "_singlePlayFallbackFromMpv";
    static final String MEDIA_KEY_DIRECT_URL_FALLBACK = "_directUrlFallback";
    static final String MEDIA_KEY_TRY_MPV_FALLBACK = "_tryMpvFallback";
    static final String MEDIA_KEY_FORCE_MPV_SOFTWARE_DOVI = "_mpvSoftwareDovi";
    static final String MEDIA_KEY_PROACTIVE_DOVI_MPV = "_proactiveDoviMpv";
    static final String MEDIA_KEY_PROACTIVE_BLURAY_MPV = "_proactiveBlurayMpv";
    static final String MEDIA_KEY_BLURAY_HARDWARE_DOVI = "_blurayHardwareDovi";
    static final String MEDIA_KEY_ISO_PROBE_ATTEMPTED = "_isoProbeAttempted";
    static final String MEDIA_KEY_MPV_FREEZE_RETRY = "_mpvFreezeRetry";
    static final String MEDIA_KEY_MPV_FREEZE_FROM_HWDEC = "_mpvFreezeFromHwdec";
    static final String MEDIA_KEY_MPV_FD_RETRY = "_mpvFdRetry";
    private static final java.util.regex.Pattern DOLBY_VISION_TOKEN_PATTERN =
            java.util.regex.Pattern.compile(
                    "(?:杜比视界|Dolby[\\s._\\-]*Vision|(?:^|[^a-z0-9])(?:DoVi|dvhe|dvh1)(?:$|[^a-z0-9])|"
                            + "(?:4K|2160p|HDR)[\\s._\\-]*杜比(?!全景|音效|音频)|杜比[\\s._\\-]*(?:4K|2160p|HDR)|"
                            + "(?:^|[\\s._\\-\\[\\(【（])DV(?=$|[\\s._\\-\\]\\)】）]))",
                    java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final int LOCAL_HLS_INSPECT_MAX_CHILDREN = 32;

    /**
     * Proactive pre-open Dolby Vision metadata matcher (Android Mobile parity with iOS {@code
     * IosMpvProfile.isLikelyDolbyVisionMedia}). Routes Dolby Vision sources directly to {@link
     * MpvPlayer} ({@code hwdec=no + vo=gpu-next}) before opening on devices lacking native DV
     * hardware decoding, eliminating Media3 false starts and mid-stream decoder restarts.
     */
    static boolean isLikelyDolbyVisionMedia(
            String url,
            String episodeName,
            String lineName,
            String videoTitle,
            String videoRemarks) {
        StringBuilder combined = new StringBuilder();
        if (episodeName != null && !episodeName.isEmpty()) combined.append(episodeName).append(' ');
        if (lineName != null && !lineName.isEmpty()) combined.append(lineName).append(' ');
        if (videoTitle != null && !videoTitle.isEmpty()) combined.append(videoTitle).append(' ');
        if (videoRemarks != null && !videoRemarks.isEmpty()) {
            combined.append(videoRemarks).append(' ');
        }
        if (url != null && !url.isEmpty()) combined.append(url);
        return combined.length() > 0 && DOLBY_VISION_TOKEN_PATTERN.matcher(combined).find();
    }

    static boolean deviceSupportsNativeDolbyVision(android.content.Context context) {
        if (context == null) return false;
        return DecoderRenderersFactory.hasDisplayDolbyVisionSupport(context)
                && DecoderRenderersFactory.hasNativeDolbyVisionDecoder();
    }

    static boolean shouldProbeIsoOnPlaybackError(
            boolean isLive, boolean isMpv, int errorWhat, boolean prepared, Cms.Episode ep) {
        if (isLive || ep == null || ep.url == null || ep.url.trim().isEmpty()) return false;
        if (ep.media != null) {
            if (ep.media.optBoolean("_isoHint", false)
                    || ep.media.optBoolean(MEDIA_KEY_ISO_PROBE_ATTEMPTED, false)
                    || !ep.media.optString("_blurayLeaseId", "").isEmpty()) {
                return false;
            }
        }
        if (isMpv) {
            return !prepared && errorWhat == -1;
        }
        return errorWhat == 3002 || errorWhat == 3001;
    }

    static boolean requiresMpvForBlurayOrM2ts(String rawUrl, String preparedUrl, Cms.Episode ep) {
        String target =
                preparedUrl != null && !preparedUrl.trim().isEmpty()
                        ? preparedUrl.trim()
                        : (rawUrl == null ? "" : rawUrl.trim());
        if (target.isEmpty()) return false;
        String lowerNoQuery = target.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        if (lowerNoQuery.contains("/bluray/")) {
            return lowerNoQuery.endsWith(".m2ts")
                    || lowerNoQuery.endsWith(".vob")
                    || lowerNoQuery.endsWith(".mpg")
                    || lowerNoQuery.endsWith(".mpeg")
                    || lowerNoQuery.endsWith(".iso");
        }
        if (lowerNoQuery.endsWith(".m2ts")
                || lowerNoQuery.endsWith(".vob")
                || lowerNoQuery.endsWith(".mpg")
                || lowerNoQuery.endsWith(".mpeg")
                || lowerNoQuery.endsWith(".iso")) {
            return true;
        }
        if (ep != null && ep.media != null && !ep.media.optString("_blurayLeaseId", "").isEmpty()) {
            return lowerNoQuery.endsWith(".m2ts")
                    || lowerNoQuery.endsWith(".vob")
                    || lowerNoQuery.endsWith(".mpg")
                    || lowerNoQuery.endsWith(".mpeg");
        }
        return ep != null && ep.media != null && ep.media.optBoolean("_isoHint", false);
    }

    static boolean annotateBlurayIsoPreflight(String rawUrl, String preparedUrl, Cms.Episode ep) {
        return annotateBlurayIsoPreflight(rawUrl, preparedUrl, ep, false);
    }

    static boolean annotateBlurayIsoPreflight(
            String rawUrl, String preparedUrl, Cms.Episode ep, boolean nativeDolbyVisionSupported) {
        boolean blurayHardwareDovi =
                nativeDolbyVisionSupported
                        && BlurayIsoProxy.resolveLeaseHasDolbyVision(preparedUrl);
        boolean proactive =
                !blurayHardwareDovi && requiresMpvForBlurayOrM2ts(rawUrl, preparedUrl, ep);
        if (ep != null && ep.media != null) {
            try {
                if (blurayHardwareDovi) {
                    ep.media.put(MEDIA_KEY_BLURAY_HARDWARE_DOVI, true);
                } else {
                    ep.media.remove(MEDIA_KEY_BLURAY_HARDWARE_DOVI);
                }
                if (proactive) {
                    ep.media.put(MEDIA_KEY_PROACTIVE_BLURAY_MPV, true);
                } else {
                    ep.media.remove(MEDIA_KEY_PROACTIVE_BLURAY_MPV);
                }
            } catch (Exception ignored) {
            }
        }
        return proactive;
    }

    static boolean annotateDolbyVisionPreflight(
            String playUrl,
            String episodeName,
            String lineName,
            String videoTitle,
            String videoRemarks,
            JSONObject media,
            boolean nativeDolbyVisionSupported) {
        boolean proactive =
                !nativeDolbyVisionSupported
                        && isLikelyDolbyVisionMedia(
                                playUrl, episodeName, lineName, videoTitle, videoRemarks);
        if (media != null) {
            try {
                if (proactive) {
                    media.put(MEDIA_KEY_PROACTIVE_DOVI_MPV, true);
                    media.put(MEDIA_KEY_FORCE_MPV_SOFTWARE_DOVI, true);
                } else {
                    if (media.optBoolean(MEDIA_KEY_PROACTIVE_DOVI_MPV)) {
                        media.remove(MEDIA_KEY_FORCE_MPV_SOFTWARE_DOVI);
                    }
                    media.remove(MEDIA_KEY_PROACTIVE_DOVI_MPV);
                }
            } catch (Exception ignored) {
            }
        }
        return proactive;
    }

    /** Deterministic engine selection plan shared by both fullscreen and mobile inline players. */
    static final class EnginePlan {
        final int engine;
        final boolean softwareFallback;
        final int fallbackMode;
        final boolean preferIjk;
        final String engineLabel;
        final String fallbackReason;

        EnginePlan(
                int engine,
                boolean softwareFallback,
                int fallbackMode,
                boolean preferIjk,
                String engineLabel,
                String fallbackReason) {
            this.engine = engine;
            this.softwareFallback = softwareFallback;
            this.fallbackMode = fallbackMode;
            this.preferIjk = preferIjk;
            this.engineLabel = engineLabel;
            this.fallbackReason = fallbackReason == null ? "" : fallbackReason;
        }
    }

    private static final class LocalHlsScanResult {
        boolean isM3u;
        boolean incompatibleFmp4;
        final java.util.List<String> childPlaylists = new java.util.ArrayList<>();
    }

    /**
     * Inspects a local offline HLS playlist (strictly local files, zero network I/O) by streaming
     * line by line without prefix byte truncation, short-circuiting immediately once an
     * MPV-incompatible fMP4 multi-{@code #EXT-X-MAP} or fMP4 {@code #EXT-X-DISCONTINUITY} layout is
     * encountered. Shipped {@code libmpv} ({@code libavformat/mov.c}) skips subsequent {@code moov}
     * atoms with {@code "Found duplicated MOOV Atom. Skipped it"} and fails on zero-reset fMP4
     * discontinuity timestamps, causing video freeze and audio drop after the boundary. Ordinary
     * MP4, MPEG-TS HLS, and single-MAP fMP4 HLS without discontinuities return {@code false} and
     * stay on MPV.
     */
    static boolean annotateLocalHlsMpvCompatibility(String playUrl, JSONObject media) {
        boolean incompatible = requiresMedia3ForMpvIncompatibleLocalHls(playUrl);
        if (media != null) {
            try {
                if (incompatible) {
                    media.put(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS, true);
                } else {
                    media.remove(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS);
                }
            } catch (Exception ignored) {
            }
        }
        return incompatible;
    }

    static boolean requiresMedia3ForMpvIncompatibleLocalHls(String playUrl) {
        java.io.File rootFile = resolveLocalM3u8File(playUrl);
        if (rootFile == null || !rootFile.isFile()) return false;
        LocalHlsScanResult rootScan = scanLocalHlsFile(rootFile, true);
        if (rootScan == null || !rootScan.isM3u) return false;
        if (rootScan.incompatibleFmp4) return true;
        if (rootScan.childPlaylists.isEmpty()) return false;

        java.io.File parentDir = rootFile.getParentFile();
        if (parentDir == null) return false;
        String canonicalParent;
        try {
            canonicalParent = parentDir.getCanonicalPath();
        } catch (Exception ignored) {
            return false;
        }
        java.util.Set<String> visited = new java.util.LinkedHashSet<>();
        int checked = 0;
        for (String rel : rootScan.childPlaylists) {
            if (checked >= LOCAL_HLS_INSPECT_MAX_CHILDREN) break;
            if (rel == null || rel.isEmpty()) continue;
            String lower = rel.toLowerCase(Locale.ROOT);
            if (lower.startsWith("http://")
                    || lower.startsWith("https://")
                    || lower.startsWith("file:")
                    || rel.startsWith("/")
                    || rel.startsWith("\\")) {
                continue;
            }
            String cleanRel = rel.split("[?#]", 2)[0];
            if (!isM3uPath(cleanRel)) continue;
            java.io.File child = new java.io.File(parentDir, cleanRel);
            String canonicalChild;
            try {
                canonicalChild = child.getCanonicalPath();
            } catch (Exception ignored) {
                continue;
            }
            if (!canonicalChild.startsWith(canonicalParent + java.io.File.separator)) {
                continue;
            }
            if (!visited.add(canonicalChild) || !child.isFile()) continue;
            checked++;
            LocalHlsScanResult childScan = scanLocalHlsFile(child, false);
            if (childScan != null && childScan.isM3u && childScan.incompatibleFmp4) {
                return true;
            }
        }
        return false;
    }

    static boolean mediaPlaylistHasMpvIncompatibleFmp4Layout(String playlistText) {
        if (playlistText == null || playlistText.isEmpty()) return false;
        try (java.io.BufferedReader reader =
                new java.io.BufferedReader(new java.io.StringReader(playlistText))) {
            return scanHlsReader(reader, false, false).incompatibleFmp4;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static LocalHlsScanResult scanLocalHlsFile(java.io.File file, boolean collectChildren) {
        try (java.io.BufferedReader reader =
                new java.io.BufferedReader(
                        new java.io.InputStreamReader(
                                new java.io.FileInputStream(file),
                                java.nio.charset.StandardCharsets.UTF_8),
                        8192)) {
            return scanHlsReader(reader, true, collectChildren);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static LocalHlsScanResult scanHlsReader(
            java.io.BufferedReader reader, boolean requireExtM3uHeader, boolean collectChildren)
            throws java.io.IOException {
        LocalHlsScanResult res = new LocalHlsScanResult();
        boolean seenHeader = !requireExtM3uHeader;
        boolean hasDiscontinuity = false;
        String firstMapKey = null;
        boolean nextIsStreamPlaylist = false;
        String raw;
        while ((raw = reader.readLine()) != null) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (!seenHeader) {
                if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
                    line = line.substring(1).trim();
                }
                if (!line.startsWith("#EXTM3U")) {
                    res.isM3u = false;
                    return res;
                }
                seenHeader = true;
                res.isM3u = true;
                continue;
            }
            if ("#EXT-X-DISCONTINUITY".equals(line)) {
                hasDiscontinuity = true;
                if (firstMapKey != null) {
                    res.incompatibleFmp4 = true;
                    return res;
                }
            } else if (line.startsWith("#EXT-X-MAP:")) {
                String uri = DownloadManager.attribute(line, "URI");
                if (uri != null && !uri.trim().isEmpty()) {
                    String byteRange = DownloadManager.attribute(line, "BYTERANGE");
                    String mapKey =
                            uri.trim()
                                    + (byteRange != null && !byteRange.trim().isEmpty()
                                            ? ("@" + byteRange.trim())
                                            : "");
                    if (firstMapKey == null) {
                        firstMapKey = mapKey;
                        if (hasDiscontinuity) {
                            res.incompatibleFmp4 = true;
                            return res;
                        }
                    } else if (!firstMapKey.equals(mapKey)) {
                        res.incompatibleFmp4 = true;
                        return res;
                    }
                }
            } else if (collectChildren) {
                if (line.startsWith("#EXT-X-MEDIA:")) {
                    String uri = DownloadManager.attribute(line, "URI");
                    if (uri != null && !uri.trim().isEmpty()) {
                        res.childPlaylists.add(uri.trim());
                    }
                } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    nextIsStreamPlaylist = true;
                } else if (!line.startsWith("#")) {
                    if (nextIsStreamPlaylist) {
                        res.childPlaylists.add(line);
                        nextIsStreamPlaylist = false;
                    }
                }
            }
        }
        res.isM3u = seenHeader;
        return res;
    }

    private static java.io.File resolveLocalM3u8File(String playUrl) {
        if (playUrl == null) return null;
        String trimmed = playUrl.trim();
        if (trimmed.isEmpty()) return null;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://")
                || lower.startsWith("https://")
                || lower.startsWith("rtsp://")
                || lower.startsWith("rtmp://")
                || lower.startsWith("content://")) {
            return null;
        }
        java.io.File file = null;
        if (lower.startsWith("file:")) {
            try {
                java.net.URI parsed = new java.net.URI(trimmed);
                if ("file".equalsIgnoreCase(parsed.getScheme()) && parsed.getPath() != null) {
                    file = new java.io.File(parsed);
                }
            } catch (Exception ignored) {
                int prefixLen = lower.startsWith("file://") ? "file://".length() : "file:".length();
                String rawPath = trimmed.substring(prefixLen).split("[?#]", 2)[0];
                file = new java.io.File(decodePercentUtf8(rawPath));
            }
        } else {
            String rawPath = trimmed.split("[?#]", 2)[0];
            file = new java.io.File(rawPath);
        }
        if (file == null || !isM3uPath(file.getName())) return null;
        return file;
    }

    private static boolean isM3uPath(String name) {
        if (name == null || name.isEmpty()) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".m3u8") || lower.endsWith(".m3u");
    }

    private static String decodePercentUtf8(String input) {
        if (input == null || input.indexOf('%') < 0) return input == null ? "" : input;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '%' && i + 2 < input.length()) {
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] utf8 = String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.write(utf8, 0, utf8.length);
        }
        return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    static boolean requiresMedia3ForMpvIncompatibleDash(String playUrl, JSONObject media) {
        String declared = media == null ? null : MediaOptions.mime(media);
        if (declared != null && declared.toLowerCase(Locale.ROOT).contains("dash")) {
            return true;
        }
        if (playUrl == null || playUrl.trim().isEmpty()) return false;
        String trimmed = playUrl.trim();
        if (trimmed.regionMatches(true, 0, "data:application/dash+xml", 0, 25)) {
            return true;
        }
        String lowerFull = trimmed.toLowerCase(Locale.ROOT);
        String clean = lowerFull.split("[?#]", 2)[0];
        if (clean.endsWith(".mpd")) return true;
        int q = lowerFull.indexOf('?');
        if (q >= 0) {
            String query = lowerFull.substring(q + 1);
            if (query.contains("type=mpd")
                    || query.contains("format=mpd")
                    || query.contains("type=dash")
                    || query.contains("format=dash")
                    || query.contains("application/dash+xml")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Marks DASH manifests ({@code .mpd} / {@code application/dash+xml}, e.g. Bilibili HDR/4K DASH)
     * as Media3-routed because bundled Android {@code libmpv.so} is built without {@code libxml2} /
     * {@code ff_dash_demuxer}. Routing directly to Media3 eliminates a wasted MPV failure roundtrip
     * and preserves hardware HDR10 {@code SurfaceView} passthrough instead of trapping fallback
     * playback on an 8-bit SDR {@code TextureView}.
     */
    static void probeLoopbackScriptProxyMimeIfNeeded(String effectiveUrl, JSONObject media) {
        if (effectiveUrl == null || media == null) return;
        String declared = MediaOptions.mime(media);
        if (declared != null && !declared.isEmpty()) return;
        String lower = effectiveUrl.trim().toLowerCase(Locale.ROOT);
        if (!lower.contains("/proxy") || MoviePlayer.isBinaryNetdiskLoopbackProxy(lower)) {
            return;
        }
        try {
            java.net.URI u = new java.net.URI(effectiveUrl.trim());
            if (!ProxyAddress.isLoopbackHost(u.getHost())) return;
            Map<String, String> probeHeaders =
                    java.util.Collections.singletonMap("X-Marco-Chunked-Client", "1");
            String probed =
                    MediaContentProbe.probe(
                            new java.net.URL(effectiveUrl.trim()),
                            probeHeaders,
                            "MarcoMovie",
                            null);
            if (MediaContentProbe.DASH.equals(probed) || MediaContentProbe.HLS.equals(probed)) {
                media.put("mimeType", probed);
            }
        } catch (Exception ignored) {
        }
    }

    static boolean annotateDashMpvCompatibility(
            String rawUrl, String effectiveUrl, JSONObject media) {
        probeLoopbackScriptProxyMimeIfNeeded(effectiveUrl, media);
        boolean incompatible =
                requiresMedia3ForMpvIncompatibleDash(rawUrl, media)
                        || requiresMedia3ForMpvIncompatibleDash(effectiveUrl, media);
        if (media != null) {
            try {
                if (incompatible) {
                    media.put(MEDIA_KEY_MPV_INCOMPATIBLE_DASH, true);
                } else {
                    media.remove(MEDIA_KEY_MPV_INCOMPATIBLE_DASH);
                }
            } catch (Exception ignored) {
            }
        }
        return incompatible;
    }

    static boolean annotateDashMpvCompatibility(String playUrl, JSONObject media) {
        return annotateDashMpvCompatibility(playUrl, null, media);
    }

    /**
     * Pure-JVM policy deciding whether the upcoming playback session will actually instantiate
     * {@link MpvPlayer} (which requires {@code TextureView}) versus {@code Media3} / system player
     * (which should keep {@code SurfaceView} for hardware HDR10 passthrough when user selects
     * fidelity output). Matches {@link #planEngine(int, JSONObject, boolean)} precedence: hard MPV
     * disqualifiers first, then {@code MEDIA_KEY_TRY_MPV_FALLBACK}, then {@code _systemFallback} /
     * {@code _softwareFallback}, then engine preference.
     */
    static boolean isMpvPlannedForVideoOutput(
            int engPref,
            JSONObject media,
            String rawUrl,
            boolean mpvAvailable,
            boolean proactiveDoviMpv,
            boolean isoTarget) {
        return isMpvPlannedForVideoOutput(
                engPref, media, rawUrl, mpvAvailable, proactiveDoviMpv, isoTarget, 0);
    }

    static boolean isMpvPlannedForVideoOutput(
            int engPref,
            JSONObject media,
            String rawUrl,
            boolean mpvAvailable,
            boolean proactiveDoviMpv,
            boolean isoTarget,
            int motionInterpolationMode) {
        if (!mpvAvailable) return false;
        JSONObject m = media == null ? new JSONObject() : media;
        if (requiresMedia3ForMpvIncompatibleDash(rawUrl, m)) {
            return false;
        }
        if (m.optBoolean("_mpvFallback")
                || m.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS)
                || m.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_DASH)
                || m.optBoolean(MEDIA_KEY_BLURAY_HARDWARE_DOVI)) {
            return false;
        }
        JSONObject drmObj = m.optJSONObject("drm");
        String drmScheme =
                drmObj == null
                        ? m.optString("drmScheme", "")
                        : drmObj.optString("scheme", drmObj.optString("type", ""));
        if (!drmScheme.isEmpty()) return false;
        if (m.optBoolean(MEDIA_KEY_TRY_MPV_FALLBACK)) return true;
        if (m.optBoolean("_systemFallback") || m.optBoolean("_softwareFallback")) {
            return false;
        }
        if (engPref == ENGINE_MPV) return true;
        if (engPref == ENGINE_MEDIA3) {
            return m.optBoolean(MEDIA_KEY_PROACTIVE_DOVI_MPV)
                    || m.optBoolean(MEDIA_KEY_PROACTIVE_BLURAY_MPV)
                    || proactiveDoviMpv
                    || isoTarget
                    || Prefs.clampMotionInterpolationMode(motionInterpolationMode) > 0;
        }
        return false;
    }

    static EnginePlan planEngine(int engPref, JSONObject media, boolean mpvAvailable) {
        return planEngine(engPref, media, mpvAvailable, 0);
    }

    static EnginePlan planEngine(
            int engPref, JSONObject media, boolean mpvAvailable, int motionInterpolationMode) {
        JSONObject m = media == null ? new JSONObject() : media;
        JSONObject drmObj = m.optJSONObject("drm");
        String drmScheme =
                drmObj == null
                        ? m.optString("drmScheme", "")
                        : drmObj.optString("scheme", drmObj.optString("type", ""));
        boolean sysFallback = m.optBoolean("_systemFallback");
        boolean swFallback = m.optBoolean("_softwareFallback");
        boolean mpvFallback = m.optBoolean("_mpvFallback");

        if (m.optBoolean(MEDIA_KEY_TRY_MPV_FALLBACK)
                && !mpvFallback
                && mpvAvailable
                && drmScheme.isEmpty()
                && !m.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS)
                && !m.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_DASH)) {
            return new EnginePlan(
                    ENGINE_MPV, false, 0, false, "MPV", "Media3 / 系统播放器异常，已切换 MPV 兼容内核");
        }
        if (sysFallback) {
            return new EnginePlan(
                    ENGINE_SYSTEM, false, 0, false, "Android 系统播放器", "已回退至 Android 系统播放器");
        }
        if (engPref == ENGINE_SYSTEM) {
            return new EnginePlan(ENGINE_SYSTEM, false, 0, false, "Android 系统播放器", "");
        }
        if (engPref == ENGINE_MPV) {
            if (!drmScheme.isEmpty()) {
                return new EnginePlan(
                        ENGINE_MEDIA3,
                        swFallback,
                        swFallback ? m.optInt("_fallbackMode", 2) : 0,
                        false,
                        swFallback ? "Media3 (软解)" : "Media3",
                        "DRM 内容不支持 MPV，已回退 Media3");
            }
            if (!mpvAvailable) {
                return new EnginePlan(
                        ENGINE_MEDIA3,
                        swFallback,
                        swFallback ? m.optInt("_fallbackMode", 2) : 0,
                        false,
                        swFallback ? "Media3 (软解)" : "Media3",
                        "当前设备不支持 MPV，已回退 Media3");
            }
            if (m.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS)) {
                return new EnginePlan(
                        ENGINE_MEDIA3,
                        swFallback,
                        swFallback ? m.optInt("_fallbackMode", 2) : 0,
                        false,
                        swFallback ? "Media3 (软解)" : "Media3",
                        "离线多段 fMP4 HLS 不兼容 MPV，本次已回退 Media3（全局仍为 MPV）");
            }
            if (m.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_DASH)) {
                return new EnginePlan(
                        ENGINE_MEDIA3,
                        swFallback,
                        swFallback ? m.optInt("_fallbackMode", 2) : 0,
                        false,
                        swFallback ? "Media3 (软解)" : "Media3",
                        "DASH 流媒体需使用 Media3 解析，本次已自动使用 Media3（全局仍为 MPV）");
            }
            if (m.optBoolean(MEDIA_KEY_BLURAY_HARDWARE_DOVI) && !swFallback) {
                return new EnginePlan(
                        ENGINE_MEDIA3,
                        false,
                        0,
                        false,
                        "Media3",
                        "原盘双层杜比视界已自动启用 Media3 硬件杜比直通（全局仍为 MPV）");
            }
            if (!mpvFallback && !swFallback) {
                return new EnginePlan(ENGINE_MPV, false, 0, false, "MPV", "");
            }
            return new EnginePlan(
                    ENGINE_MEDIA3,
                    swFallback,
                    swFallback ? m.optInt("_fallbackMode", 2) : 0,
                    false,
                    swFallback ? "Media3 (软解)" : "Media3",
                    swFallback ? "MPV 与硬解失败，已回退 Media3 软解" : "MPV 播放失败，已回退 Media3");
        }
        boolean preferIjk =
                engPref == ENGINE_IJK
                        || (engPref == ENGINE_MEDIA3
                                && (m.optBoolean("live") || m.optInt("playerType", 0) == 2));
        if (swFallback) {
            return new EnginePlan(
                    preferIjk ? ENGINE_IJK : ENGINE_MEDIA3,
                    true,
                    m.optInt("_fallbackMode", 2),
                    preferIjk,
                    preferIjk ? "IJK (软解)" : "Media3 (软解)",
                    "硬件解码异常，已回退软件解码");
        }
        if (engPref == ENGINE_MEDIA3
                && !mpvFallback
                && !swFallback
                && mpvAvailable
                && drmScheme.isEmpty()
                && !m.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS)
                && !m.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_DASH)
                && (m.optBoolean(MEDIA_KEY_PROACTIVE_DOVI_MPV)
                        || m.optBoolean(MEDIA_KEY_PROACTIVE_BLURAY_MPV)
                        || Prefs.clampMotionInterpolationMode(motionInterpolationMode) > 0)) {
            return new EnginePlan(ENGINE_MPV, false, 0, false, "MPV", "");
        }
        if (preferIjk) {
            return new EnginePlan(ENGINE_IJK, false, 0, true, "IJK 兼容模式", "");
        }
        return new EnginePlan(ENGINE_MEDIA3, false, 0, false, "Media3", "");
    }

    interface SessionOwnership {
        boolean isCurrentOwner();
    }

    interface MainThreadDispatcher {
        void post(Runnable action);
    }

    interface PlayerFactory<P> {
        P createAndAttach() throws Throwable;
    }

    interface LaunchErrorHandler {
        void onError(Throwable error);
    }

    /**
     * Authoritative fullscreen playback ownership check verified on the main thread before creating
     * or starting a fullscreen player. Prevents a delayed offline/network prepare task from
     * creating or starting playback after the user leaves fullscreen (including returning to cached
     * {@link MobileRootShell}) or launches a newer playback session.
     */
    static boolean isFullscreenSessionActive(MainActivity a, int ticket, int sessionId) {
        return a != null
                && !a.isFinishing()
                && !a.isDestroyed()
                && a.generation == ticket
                && a.fullscreenPlaybackSession == sessionId
                && a.current != null
                && a.current.player;
    }

    /**
     * Authoritative guard for delayed/posted fullscreen retry callbacks (network reconnect, EOF
     * reconnect, kernel fallback, line hop, and live quality failover). Requires both the playback
     * session ID and the target line/episode to remain unchanged so an expired retry from episode A
     * can never overwrite {@code a.activeEpisode} or hijack playback after switching to episode B.
     */
    static boolean isFullscreenRetrySessionActive(
            MainActivity a,
            int ticket,
            int sessionId,
            Cms.Line expectedLine,
            Cms.Episode expectedEpisode) {
        if (a == null
                || a.isFinishing()
                || a.isDestroyed()
                || a.generation != ticket
                || a.fullscreenPlaybackSession != sessionId) {
            return false;
        }
        if (a.current != null && !a.current.player) {
            return false;
        }
        if (expectedLine != null && a.activeLine != expectedLine) {
            return false;
        }
        if (expectedEpisode != null && a.activeEpisode != expectedEpisode) {
            return false;
        }
        return true;
    }

    /**
     * Runs player instantiation and attachment on the main thread ONLY when {@code ownership} still
     * holds at commit time. This guarantees a stale background prepare task can never construct a
     * process-singleton player (such as {@link MpvPlayer}) and release a newer active session.
     */
    static <P> void commitPreparedLaunchOnMain(
            MainThreadDispatcher mainThread,
            final SessionOwnership ownership,
            final PlayerFactory<P> createAndAttach,
            final LaunchErrorHandler onError) {
        mainThread.post(
                () -> {
                    if (!ownership.isCurrentOwner()) {
                        return;
                    }
                    try {
                        createAndAttach.createAndAttach();
                    } catch (Throwable err) {
                        if (onError != null && ownership.isCurrentOwner()) {
                            onError.onError(err);
                        }
                    }
                });
    }

    static EnginePlan createPlayerWithPlan(
            MainActivity a, Cms.Episode ep, EnginePlan plan, MoviePlayer[] outPlayer) {
        MoviePlayer candidate;
        EnginePlan actual = plan;
        if (plan.engine == ENGINE_SYSTEM) {
            candidate = new SystemPlayer(a);
        } else if (plan.engine == ENGINE_MPV) {
            try {
                candidate = new MpvPlayer(a);
            } catch (Throwable mpvInitErr) {
                if (!shouldAutoSwitchKernel(a)) {
                    AppLog.w(
                            "PlaybackController",
                            "MPV init failed with auto-switch kernel disabled",
                            mpvInitErr);
                    outPlayer[0] = null;
                    throw new IllegalStateException(
                            "MPV 初始化失败（已关闭自动切核），请手动切换内核或开启自动切核", mpvInitErr);
                }
                AppLog.w(
                        "PlaybackController",
                        "MPV init failed, falling back to Media3",
                        mpvInitErr);
                candidate = new MoviePlayer(a);
                actual =
                        new EnginePlan(
                                ENGINE_MEDIA3, false, 0, false, "Media3", "MPV 初始化失败，已回退 Media3");
            }
        } else if (plan.softwareFallback) {
            candidate = new MoviePlayer(a, plan.fallbackMode, plan.preferIjk);
        } else if (plan.preferIjk) {
            candidate = MoviePlayer.createIjk(a);
        } else {
            candidate = new MoviePlayer(a);
        }
        outPlayer[0] = candidate;
        return actual;
    }

    static boolean shouldAutoSwitchKernel(MainActivity a) {
        return a == null
                || a.isTvDevice()
                || a.mobilePrefs().getBoolean(Prefs.AUTO_SWITCH_KERNEL, true);
    }

    static int resolveFallbackResumePosition(
            int currentPosMs, int fallbackSavedPosMs, int existingResumeAtMs) {
        if (currentPosMs > 0) return currentPosMs;
        if (fallbackSavedPosMs > 0) return fallbackSavedPosMs;
        return Math.max(0, existingResumeAtMs);
    }

    static final class FullscreenFallbackAction {
        static final int ACTION_NONE = 0;
        static final int ACTION_MPV_TO_MEDIA3 = 1;
        static final int ACTION_HW_RETRY = 2;
        static final int ACTION_SOFTWARE_FALLBACK = 3;
        static final int ACTION_SYSTEM_FALLBACK = 4;
        static final int ACTION_MEDIA3_TO_MPV = 5;

        final int action;
        final int resumeAtMs;
        final long delayMs;
        final String statusText;

        FullscreenFallbackAction(int action, int resumeAtMs, long delayMs, String statusText) {
            this.action = action;
            this.resumeAtMs = Math.max(0, resumeAtMs);
            this.delayMs = Math.max(0L, delayMs);
            this.statusText = statusText == null ? "" : statusText;
        }

        static final FullscreenFallbackAction NONE =
                new FullscreenFallbackAction(ACTION_NONE, 0, 0L, "");
    }

    static FullscreenFallbackAction decideFullscreenKernelFallback(
            boolean isMpv,
            int errorWhat,
            int decoderMode,
            int enginePref,
            JSONObject media,
            boolean unsupportedDv5,
            int softFallbackMode,
            int currentPosMs,
            int bookmarkPosMs,
            int existingResumeAtMs,
            boolean autoSwitchKernel) {
        return decideFullscreenKernelFallback(
                isMpv,
                errorWhat,
                decoderMode,
                enginePref,
                media,
                unsupportedDv5,
                softFallbackMode,
                currentPosMs,
                bookmarkPosMs,
                existingResumeAtMs,
                autoSwitchKernel,
                false);
    }

    /**
     * Unified fullscreen kernel-fallback decision enforcing {@link Prefs#AUTO_SWITCH_KERNEL} and
     * preserving the playback position across kernel switches.
     */
    static FullscreenFallbackAction decideFullscreenKernelFallback(
            boolean isMpv,
            int errorWhat,
            int decoderMode,
            int enginePref,
            JSONObject media,
            boolean unsupportedDv5,
            int softFallbackMode,
            int currentPosMs,
            int bookmarkPosMs,
            int existingResumeAtMs,
            boolean autoSwitchKernel,
            boolean mpvAvailable) {
        if (media == null) return FullscreenFallbackAction.NONE;
        int resumePos =
                resolveFallbackResumePosition(currentPosMs, bookmarkPosMs, existingResumeAtMs);
        if (isMpv && !media.optBoolean("_mpvFallback")) {
            if (!autoSwitchKernel) {
                if (errorWhat == MpvPlayer.ERROR_WHAT_FD_LEAK
                        && !media.optBoolean(MEDIA_KEY_MPV_FD_RETRY)) {
                    try {
                        media.put(MEDIA_KEY_MPV_FD_RETRY, true);
                    } catch (Exception ignored) {
                    }
                    return new FullscreenFallbackAction(
                            FullscreenFallbackAction.ACTION_HW_RETRY,
                            resumePos,
                            0L,
                            "检测到播放器渲染句柄异常，正在自动恢复 MPV…");
                }
                if (errorWhat == -2 && !media.optBoolean(MEDIA_KEY_MPV_FREEZE_RETRY)) {
                    try {
                        media.put(MEDIA_KEY_MPV_FREEZE_RETRY, true);
                    } catch (Exception ignored) {
                    }
                    return new FullscreenFallbackAction(
                            FullscreenFallbackAction.ACTION_HW_RETRY,
                            resumePos,
                            0L,
                            "检测到画面卡住，正在恢复 MPV 解码管线…");
                }
                return FullscreenFallbackAction.NONE;
            }
            try {
                media.put("_mpvFallback", true);
            } catch (Exception ignored) {
            }
            return new FullscreenFallbackAction(
                    FullscreenFallbackAction.ACTION_MPV_TO_MEDIA3,
                    resumePos,
                    0L,
                    errorWhat == MpvPlayer.ERROR_WHAT_FD_LEAK
                            ? "MPV 渲染句柄异常，已自动切换 Media3 续播…"
                            : (errorWhat == -2
                                    ? "MPV 画面卡住，已自动切换 Media3 续播…"
                                    : "MPV 播放异常，正在切换 Media3 内核…"));
        }
        if (PlaybackFailure.decoderFallback(errorWhat) && decoderMode == 0) {
            if (!autoSwitchKernel) {
                return FullscreenFallbackAction.NONE;
            }
            if (currentPosMs >= 5000
                    && !media.optBoolean("_hwRetry")
                    && !media.optBoolean("_softwareFallback")
                    && !media.optBoolean("_systemFallback")
                    && !unsupportedDv5) {
                try {
                    media.put("_hwRetry", true);
                } catch (Exception ignored) {
                }
                return new FullscreenFallbackAction(
                        FullscreenFallbackAction.ACTION_HW_RETRY,
                        resumePos,
                        250L,
                        "解码器波动，正在重新初始化硬件解码…");
            }
            if (!media.optBoolean("_softwareFallback") && !unsupportedDv5) {
                try {
                    media.put("_softwareFallback", true);
                    media.put("_fallbackMode", softFallbackMode);
                } catch (Exception ignored) {
                }
                return new FullscreenFallbackAction(
                        FullscreenFallbackAction.ACTION_SOFTWARE_FALLBACK,
                        resumePos,
                        0L,
                        "正在尝试内置软解码…");
            }
            if (!media.optBoolean("_systemFallback")
                    && enginePref != ENGINE_SYSTEM
                    && !unsupportedDv5) {
                try {
                    media.put("_systemFallback", true);
                } catch (Exception ignored) {
                }
                return new FullscreenFallbackAction(
                        FullscreenFallbackAction.ACTION_SYSTEM_FALLBACK,
                        resumePos,
                        0L,
                        "正在切换至系统硬件播放器…");
            }
        }
        JSONObject drmObj = media.optJSONObject("drm");
        String drmScheme =
                drmObj == null
                        ? media.optString("drmScheme", "")
                        : drmObj.optString("scheme", drmObj.optString("type", ""));
        if (autoSwitchKernel
                && mpvAvailable
                && !isMpv
                && enginePref != ENGINE_MPV
                && drmScheme.isEmpty()
                && !media.optBoolean("_mpvFallback")
                && !media.optBoolean(MEDIA_KEY_TRY_MPV_FALLBACK)
                && !media.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS)
                && !media.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_DASH)) {
            try {
                media.put(MEDIA_KEY_TRY_MPV_FALLBACK, true);
                if (unsupportedDv5) {
                    media.put(MEDIA_KEY_FORCE_MPV_SOFTWARE_DOVI, true);
                }
            } catch (Exception ignored) {
            }
            return new FullscreenFallbackAction(
                    FullscreenFallbackAction.ACTION_MEDIA3_TO_MPV,
                    resumePos,
                    0L,
                    unsupportedDv5 ? "检测到杜比视界 Profile 5，正在切换 MPV 色彩映射内核…" : "正在尝试 MPV 兼容内核…");
        }
        return FullscreenFallbackAction.NONE;
    }

    static String advanceFallbackPlan(
            JSONObject media, int activeEngine, boolean softwareActive, boolean autoSwitchKernel) {
        return advanceFallbackPlan(
                media, activeEngine, softwareActive, autoSwitchKernel, false, false, false);
    }

    static String advanceFallbackPlan(
            JSONObject media,
            int activeEngine,
            boolean softwareActive,
            boolean autoSwitchKernel,
            boolean mpvAvailable,
            boolean wasProxiedLoopback) {
        return advanceFallbackPlan(
                media,
                activeEngine,
                softwareActive,
                autoSwitchKernel,
                mpvAvailable,
                wasProxiedLoopback,
                false);
    }

    /**
     * Advances the shared engine fallback ladder ({@code Proxy->Direct -> MPV -> Media3 -> Media3
     * SW -> System -> MPV}) when {@code autoSwitchKernel} is enabled. For Dolby Vision Profile 5 on
     * devices lacking native DV hardware codecs, skips Media3 SW and Android {@code MediaPlayer}
     * (which produces purple/green IPT-PQ-C2 corruption) and escalates directly to MPV.
     */
    static String advanceFallbackPlan(
            JSONObject media,
            int activeEngine,
            boolean softwareActive,
            boolean autoSwitchKernel,
            boolean mpvAvailable,
            boolean wasProxiedLoopback,
            boolean unsupportedDv5) {
        if (!autoSwitchKernel || media == null) return null;
        try {
            if (wasProxiedLoopback && !media.optBoolean(MEDIA_KEY_DIRECT_URL_FALLBACK)) {
                media.put(MEDIA_KEY_DIRECT_URL_FALLBACK, true);
                clearTransientFallbackFlags(media);
                return "本地代理异常，已自动切换直连播放";
            }
            if (activeEngine == ENGINE_MPV && !media.optBoolean("_mpvFallback")) {
                media.put("_mpvFallback", true);
                return "MPV 播放异常，已自动回退 Media3";
            }
            if (!unsupportedDv5
                    && (activeEngine == ENGINE_MEDIA3 || activeEngine == ENGINE_IJK)
                    && !softwareActive
                    && !media.optBoolean("_softwareFallback")) {
                media.put("_softwareFallback", true);
                media.put("_fallbackMode", 2);
                return "硬解异常，已自动切换软件解码";
            }
            if (!unsupportedDv5
                    && activeEngine != ENGINE_SYSTEM
                    && activeEngine != ENGINE_MPV
                    && !media.optBoolean("_systemFallback")) {
                media.put("_systemFallback", true);
                return "已自动切换 Android 系统播放器";
            }
            JSONObject drmObj = media.optJSONObject("drm");
            String drmScheme =
                    drmObj == null
                            ? media.optString("drmScheme", "")
                            : drmObj.optString("scheme", drmObj.optString("type", ""));
            if (mpvAvailable
                    && activeEngine != ENGINE_MPV
                    && drmScheme.isEmpty()
                    && !media.optBoolean("_mpvFallback")
                    && !media.optBoolean(MEDIA_KEY_TRY_MPV_FALLBACK)
                    && !media.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_LOCAL_HLS)
                    && !media.optBoolean(MEDIA_KEY_MPV_INCOMPATIBLE_DASH)) {
                media.put(MEDIA_KEY_TRY_MPV_FALLBACK, true);
                if (unsupportedDv5) {
                    media.put(MEDIA_KEY_FORCE_MPV_SOFTWARE_DOVI, true);
                }
                return unsupportedDv5 ? "检测到杜比视界 Profile 5，已自动切换 MPV 色彩映射内核" : "已自动切换 MPV 兼容内核";
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    static int computeDanmakuTopInsetPx(int rootWidth, int rootHeight, int displayCutoutTopPx) {
        if (rootWidth <= 0 || rootHeight <= 0 || rootWidth >= rootHeight) {
            return 0;
        }
        return Math.max(0, displayCutoutTopPx);
    }

    static boolean wasLoopbackCacheOrHlsUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            java.net.URI uri = java.net.URI.create(url.trim());
            if (!ProxyAddress.isLoopbackHost(uri.getHost())) return false;
            String path = uri.getPath();
            return path != null && (path.startsWith("/kcache/") || path.startsWith("/hls"));
        } catch (Exception ignored) {
            return false;
        }
    }

    static void clearTransientFallbackFlags(JSONObject media) {
        if (media == null) return;
        media.remove("_hwRetry");
        media.remove("_softwareFallback");
        media.remove("_fallbackMode");
        media.remove("_systemFallback");
        media.remove("_tryMpvFallback");
        media.remove("_mpvFallback");
        media.remove("_mpvToMedia3Fallback");
        media.remove(MEDIA_KEY_MPV_FREEZE_RETRY);
        media.remove(MEDIA_KEY_MPV_FREEZE_FROM_HWDEC);
        media.remove(MEDIA_KEY_MPV_FD_RETRY);
    }

    static void clearAllManualSwitchFlags(JSONObject media) {
        if (media == null) return;
        clearTransientFallbackFlags(media);
        media.remove(MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV);
        media.remove(MEDIA_KEY_DIRECT_URL_FALLBACK);
        media.remove("_eofReconnectCount");
        media.remove("_eofReconnectLastPosMs");
        media.remove("_ioReconnectCount");
    }

    static boolean isHlsStreamTarget(String playUrl, Cms.Episode ep) {
        if (ep != null && ep.media != null) {
            String mime = ep.media.optString("mimeType", "").toLowerCase(java.util.Locale.ROOT);
            if (mime.contains("mpegurl") || mime.contains("m3u8")) return true;
        }
        String u = playUrl == null ? "" : playUrl.trim().toLowerCase(java.util.Locale.ROOT);
        if (u.isEmpty() && ep != null && ep.url != null) {
            u = ep.url.trim().toLowerCase(java.util.Locale.ROOT);
        }
        if (u.isEmpty()) return false;
        String path = u.split("[?#]", 2)[0];
        return path.endsWith(".m3u8")
                || path.endsWith("/hls.m3u8")
                || path.contains("/hls/")
                || u.contains(".m3u8?")
                || u.contains("format=m3u8");
    }

    static boolean shouldRetryPrematureEnd(
            boolean live,
            boolean localDownload,
            boolean isHls,
            int curPosMs,
            int liveDurationMs,
            int eofRetries,
            int lastRetryPosMs) {
        if (live || localDownload || isHls || eofRetries >= 3) return false;
        if (eofRetries > 0 && lastRetryPosMs > 0 && curPosMs <= lastRetryPosMs + 3_000) {
            return false;
        }
        return MoviePlayer.isPrematureProgressiveEnd(false, curPosMs, liveDurationMs);
    }

    static boolean shouldTreatErrorAsNaturalCompletion(
            boolean live,
            boolean prepared,
            boolean isMpv,
            int errorWhat,
            int currentPosMs,
            int durationMs) {
        if (live || !prepared || durationMs < 15_000 || currentPosMs <= 0) return false;
        int remainingMs = durationMs - currentPosMs;
        if (remainingMs > 3_500) return false;
        return (isMpv && errorWhat == -1) || (errorWhat >= 2000 && errorWhat < 4000);
    }

    private static void completeFullscreenVodEpisode(
            MainActivity a, PlaybackControls controls, int curDur) {
        if (a.playingBookmark != null) {
            if (curDur > 0) {
                a.playingBookmark.duration = curDur;
                a.playingBookmark.position = Math.max(a.playingBookmark.position, curDur);
            } else if (a.playingBookmark.position <= 0) {
                a.playingBookmark.position = 1000;
            }
        }
        savePlaybackHistory(a, true);
        a.playing = false;
        a.syncAutoPip();
        stopEmbySession(a);
        if (a.playStatus != null) a.playStatus.setText("播放结束");
        controls.completed();
    }

    static void launchExternalPlayer(MainActivity a, Cms.Video v, Cms.Episode ep) {
        if (a == null) return;
        if (ep == null || ep.url == null || ep.url.trim().isEmpty()) {
            a.toast("当前播放地址尚未就绪");
            return;
        }
        String raw = ep.url.trim();
        if (raw.startsWith("//")) raw = "https:" + raw;
        Map<String, String> headers = new LinkedHashMap<>(ep.headers);
        raw = MediaOptions.stripInlineHeaders(raw, headers);
        try {
            String launchUrl =
                    Cms.isHttp(raw)
                            ? ProxyAddress.normalizeMediaHttpUrl(Cms.normalizeHttp(raw))
                            : raw;
            android.content.Intent intent =
                    new android.content.Intent(android.content.Intent.ACTION_VIEW);
            intent.setDataAndType(Uri.parse(launchUrl), "video/*");
            String title =
                    (v != null && v.title != null && !v.title.isEmpty() ? v.title + " - " : "")
                            + (ep.name != null ? ep.name : "");
            if (!title.isEmpty()) {
                intent.putExtra("title", title);
            }
            if (!headers.isEmpty()) {
                java.util.ArrayList<String> pairs = new java.util.ArrayList<>();
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        pairs.add(entry.getKey());
                        pairs.add(entry.getValue());
                    }
                }
                if (!pairs.isEmpty()) {
                    intent.putExtra("headers", pairs.toArray(new String[0]));
                }
            }
            a.startActivity(android.content.Intent.createChooser(intent, "选择外部播放器打开"));
        } catch (Exception e) {
            a.toast("未找到可用的外部播放器");
        }
    }

    static long resolveVodPrepareTimeoutMs(String streamDrive, boolean baiduDrive, boolean isIso) {
        if (baiduDrive) return 30_000L;
        if (isIso) return 25_000L;
        if (streamDrive != null && !streamDrive.trim().isEmpty()) return 25_000L;
        return 0L;
    }

    static String preparePlayUrl(
            MainActivity a, Cms.Site s, Cms.Episode ep, Map<String, String> mediaHeaders)
            throws Exception {
        String rawPlayUrl =
                Cms.isHttp(ep.url)
                        ? ProxyAddress.normalizeMediaHttpUrl(Cms.normalizeHttp(ep.url))
                        : ep.url;
        boolean isLiveStream = ep.media != null && ep.media.optBoolean("live");
        boolean isoTarget = !isLiveStream && BlurayIsoProxy.isIsoTarget(rawPlayUrl, ep);
        boolean isoMountFailed = false;
        if (isoTarget) {
            try {
                BlurayIsoProxy isoProxy = BlurayIsoProxy.shared();
                BlurayIsoProxy.Lease isoLease = isoProxy.open(rawPlayUrl, mediaHeaders);
                if (isoLease != null) {
                    if (ep.media != null) {
                        String prevLeaseId = ep.media.optString("_blurayLeaseId", "").trim();
                        if (!prevLeaseId.isEmpty() && !prevLeaseId.equals(isoLease.id)) {
                            BlurayIsoProxy.releaseLeaseIfActive(prevLeaseId);
                        }
                        try {
                            ep.media.put("_blurayLeaseId", isoLease.id);
                        } catch (Exception ignored) {
                        }
                    }
                    if (mediaHeaders != null) {
                        mediaHeaders.clear();
                    }
                    return isoProxy.leaseUrl(isoLease);
                }
            } catch (BlurayIsoProxy.BlurayIsoException isoErr) {
                throw isoErr;
            } catch (Exception isoErr) {
                isoMountFailed = true;
                if (ep.media != null) {
                    try {
                        ep.media.put("_isoHint", true);
                    } catch (Exception ignored) {
                    }
                }
                AppLog.w("PlaybackController", "Blu-ray ISO proxy fallback to direct URL", isoErr);
            }
        }
        if (!Cms.isHttp(rawPlayUrl)) {
            return rawPlayUrl;
        }
        if (ep.media != null && ep.media.optBoolean(MEDIA_KEY_DIRECT_URL_FALLBACK)) {
            return rawPlayUrl;
        }
        String playUrl = rawPlayUrl;
        String declaredMime = MediaOptions.mime(ep.media);
        boolean hlsAdStripEnabled = a.prefs.getBoolean(Prefs.HLS_AD_STRIP, false);
        MediaDiskCache.hlsAdStripEnabled = hlsAdStripEnabled;
        if (!isLiveStream
                && (a.prefs.getBoolean(Prefs.HLS_PROXY_ENABLED, true) || hlsAdStripEnabled)
                && HlsStreamProxy.looksLikeHls(rawPlayUrl, declaredMime)) {
            try {
                SourceController.ensureProxy(a, a.config != null ? a.config : new Cms.Config());
                playUrl = HlsStreamProxy.register(rawPlayUrl, mediaHeaders, hlsAdStripEnabled);
            } catch (Exception proxyErr) {
                AppLog.w("PlaybackController", "HLS proxy fallback to direct URL", proxyErr);
            }
        } else if (!isLiveStream
                && !isoTarget
                && !isoMountFailed
                && !rawPlayUrl.toLowerCase(Locale.ROOT).split("[?#]", 2)[0].endsWith(".iso")) {
            int cacheMb = a.prefs.getInt(Prefs.MEDIA_CACHE_MB, 256);
            if (cacheMb > 0
                    && !requiresMedia3ForMpvIncompatibleDash(rawPlayUrl, ep.media)
                    && MediaDiskCache.isCacheableDirectUrl(rawPlayUrl, declaredMime)) {
                try {
                    SourceController.ensureProxy(a, a.config != null ? a.config : new Cms.Config());
                    playUrl =
                            MediaDiskCache.getInstance(a.getCacheDir(), cacheMb)
                                    .register(rawPlayUrl, mediaHeaders);
                } catch (Exception cacheErr) {
                    AppLog.w(
                            "PlaybackController",
                            "Disk cache proxy fallback to direct URL",
                            cacheErr);
                }
            }
        }
        return playUrl;
    }

    static void releasePlayer(MainActivity a) {
        releasePlayer(a, "");
    }

    static void releasePlayer(MainActivity a, String keepCloudLeaseId) {
        releasePlayer(a, keepCloudLeaseId, "");
    }

    static void releasePlayer(MainActivity a, String keepCloudLeaseId, String keepBlurayLeaseId) {
        if (a == null) return;
        MobileWebLivePlayer.closeActive(a);
        // Immediately revoke any in-flight fullscreen PLAYER_INIT session before releasing active
        // resources so delayed background init can never create or start a player after exit.
        a.fullscreenPlaybackSession++;
        cancelFullscreenLiveStallWatchdog(a);
        cancelFullscreenLiveHealthyReset(a);
        ISO_PROBE_IN_FLIGHT.remove(a);
        a.fullscreenInlineReturn = null;
        String safeKeepCloud = keepCloudLeaseId == null ? "" : keepCloudLeaseId;
        String safeKeepBluray = keepBlurayLeaseId == null ? "" : keepBlurayLeaseId;
        String effectiveCloudLease =
                !a.inlineReturnLeaseId.isEmpty()
                        ? a.inlineReturnLeaseId
                        : (!safeKeepCloud.isEmpty()
                                ? safeKeepCloud
                                : MobileFloatingMiniPlayer.activeCloudLeaseId(a));
        String effectiveBlurayLease =
                !safeKeepBluray.isEmpty()
                        ? safeKeepBluray
                        : (!readInlineReturnBlurayLeaseSafe(a).isEmpty()
                                ? readInlineReturnBlurayLeaseSafe(a)
                                : MobileFloatingMiniPlayer.activeBlurayLeaseId(a));
        if (a.pendingLiveHandoff != null) {
            LivePlayerHandoff orphan = a.pendingLiveHandoff;
            a.pendingLiveHandoff = null;
            cleanupOrphanedLiveHandoff(a, orphan, effectiveCloudLease, effectiveBlurayLease);
        }
        AiSubtitleTranslator.cancelActiveTranslation();
        final String keepCloudFinal = effectiveCloudLease;
        if (a.worker != null) {
            a.worker.execute(() -> PersonalNetdiskBrowser.releaseActiveLeaseExcept(keepCloudFinal));
        } else {
            PersonalNetdiskBrowser.releaseActiveLeaseExcept(keepCloudFinal);
        }
        SeekCommitGuard guard = SeekCommitGuard.forHost(a);
        guard.onSeekFailedOrCancelled();
        guard.buffering = false;
        if (a.inlinePlayer != null) {
            a.inlinePlayer.detach();
            a.inlinePlayer = null;
        }
        if (a.markerHost != null) a.markerHost.abort();
        if (a.playerChrome != null) a.playerChrome.cancelEpisodeHoldSwitch();
        finishSeek(a, false);
        if (a.hideLockButton != null) {
            a.ui.removeCallbacks(a.hideLockButton);
            a.hideLockButton = null;
        }
        a.playerLocked = false;
        if (a.touchPlayerGesture != null) {
            a.touchPlayerGesture.onPlayerReleased();
            TouchPlayerGesture.followSystemBrightness(a);
        }
        a.touchPlayerGesture = null;
        if (a.foldableTabletop != null) {
            a.foldableTabletop.detach();
            a.foldableTabletop = null;
        }
        if (a.mobilePlayerOverlay != null) {
            a.mobilePlayerOverlay.detach();
            a.mobilePlayerOverlay = null;
        }
        a.clearLiveNumber();
        savePlaybackHistory(a, true);
        stopEmbySession(a);
        a.miniMode = false;
        a.miniDetails = null;
        if (a.playbackControls != null) a.playbackControls.close();
        a.playbackControls = null;
        a.prepared = false;
        a.playing = false;
        a.syncAutoPip();
        if (a.player != null) {
            try {
                a.player.release();
            } catch (Exception error) {
                AppLog.w("PlaybackController", "player.release failed", error);
            }
            a.player = null;
        }
        String finalBlurayLease =
                !safeKeepBluray.isEmpty()
                        ? safeKeepBluray
                        : (!readInlineReturnBlurayLeaseSafe(a).isEmpty()
                                ? readInlineReturnBlurayLeaseSafe(a)
                                : MobileFloatingMiniPlayer.activeBlurayLeaseId(a));
        final String keepBlurayFinal = finalBlurayLease;
        if (a.worker != null) {
            a.worker.execute(() -> BlurayIsoProxy.releaseInactiveLeases(a, keepBlurayFinal));
        } else {
            BlurayIsoProxy.releaseInactiveLeases(a, keepBlurayFinal);
        }
        VideoOutput.setWindowHdrMode(a, false);
        android.view.Window win = a.getWindow();
        if (win != null && !MobileFloatingMiniPlayer.isPlaying(a)) {
            win.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    static boolean dispatchPlaybackKey(MainActivity a, KeyEvent event) {
        if (a.current == null
                || !a.current.player
                || a.miniMode
                || (a.playbackControls != null && a.playbackControls.dialogOpen)) return false;
        int key = event.getKeyCode();
        EpisodeHoldSwitchOverlay holdOverlay =
                a.playerChrome != null ? a.playerChrome.episodeHoldOverlay : null;
        if (holdOverlay != null) {
            if (holdOverlay.isTracking() && !holdOverlay.isTrackingKey(key)) {
                holdOverlay.cancel();
            }
            if (EpisodeHoldSwitchOverlay.isEpisodeHoldKey(key)) {
                int action = event.getAction();
                boolean eligibleHold =
                        a.isTvDevice()
                                && !a.isLive()
                                && !a.isCast()
                                && a.prepared
                                && a.markerHost == null
                                && !a.seekGesture.active
                                && (!a.controlsVisible
                                        || (a.playerChrome != null
                                                && a.playerChrome.progressOnlyMode))
                                && (a.playbackControls == null
                                        || !a.playbackControls.isSkipCountdownActive());
                if (action == KeyEvent.ACTION_DOWN) {
                    if (event.getRepeatCount() == 0 && eligibleHold) {
                        int dir = EpisodeHoldSwitchOverlay.Controller.directionForKeyCode(key);
                        boolean hasTarget =
                                a.playbackControls != null
                                        && a.playbackControls.hasAdjacentEpisode(dir);
                        String targetName =
                                a.playbackControls != null
                                        ? a.playbackControls.peekAdjacentEpisodeName(dir)
                                        : "";
                        if (holdOverlay.beginHold(
                                key, event.getDownTime(), hasTarget, targetName)) {
                            return true;
                        }
                    } else if (holdOverlay.isTrackingKey(key)) {
                        holdOverlay.onKeyRepeat(key);
                        return true;
                    }
                } else if (action == KeyEvent.ACTION_UP && holdOverlay.isTrackingKey(key)) {
                    int upResult = holdOverlay.handleKeyUp(key, event.isCanceled());
                    if (upResult == EpisodeHoldSwitchOverlay.Controller.UP_SHORT_PRESS) {
                        if (key == KeyEvent.KEYCODE_DPAD_UP && a.playbackControls != null) {
                            KeyEvent syntheticDown =
                                    new KeyEvent(
                                            event.getDownTime(),
                                            event.getEventTime(),
                                            KeyEvent.ACTION_DOWN,
                                            KeyEvent.KEYCODE_DPAD_UP,
                                            0);
                            if (a.playbackControls.markers().open(syntheticDown)) {
                                return true;
                            }
                        }
                        showControls(a, true, false);
                        if (a.playbackControls != null) a.playbackControls.focusPrimaryAction();
                    }
                    return true;
                }
            }
        }
        if (a.isTvDevice()
                && key == KeyEvent.KEYCODE_DPAD_UP
                && a.playbackControls != null
                && a.playbackControls.markers().open(event)) return true;
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        View focus = a.getCurrentFocus();
        boolean horizontal =
                key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT;
        if (a.seekGesture.active && !horizontal && down)
            finishSeek(a, key != KeyEvent.KEYCODE_BACK);
        boolean confirm = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER;
        if (confirm
                && (!a.controlsVisible
                        || focus == a.root
                        || a.playbackControls != null && focus == a.playbackControls.timeline)) {
            if (down && event.getRepeatCount() == 0) {
                togglePlayback(a);
                showControls(a, true);
            }
            return true;
        }
        if ((!a.controlsVisible || (a.playerChrome != null && a.playerChrome.progressOnlyMode))
                && (key == KeyEvent.KEYCODE_DPAD_UP
                        || key == KeyEvent.KEYCODE_DPAD_DOWN
                        || key == KeyEvent.KEYCODE_MENU)) {
            if (down) {
                showControls(a, true, false);
                if (a.playbackControls != null) a.playbackControls.focusPrimaryAction();
            }
            return true;
        }
        if (a.controlsVisible && key == KeyEvent.KEYCODE_MENU) {
            if (down && event.getRepeatCount() == 0) {
                if (a.playbackControls != null && focus == a.playbackControls.timeline) {
                    a.playbackControls.focusPrimaryAction();
                } else {
                    showControls(a, false);
                }
            }
            return true;
        }
        if (horizontal
                && !a.isLive()
                && (a.seekGesture.active
                        || !a.controlsVisible
                        || focus == a.root
                        || a.playbackControls != null && focus == a.playbackControls.timeline)) {
            int direction = key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1;
            if (down) {
                if (!a.seekGesture.active && event.getRepeatCount() == 0
                        || a.seekGesture.active
                                && a.seekGesture.direction != direction
                                && event.getRepeatCount() == 0) beginSeek(a, direction);
            } else if (event.getAction() == KeyEvent.ACTION_UP
                    && a.seekGesture.active
                    && a.seekGesture.direction == direction) finishSeek(a, !event.isCanceled());
            return true;
        }
        if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || key == KeyEvent.KEYCODE_MEDIA_PLAY
                || key == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (down && event.getRepeatCount() == 0) {
                if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        || (key == KeyEvent.KEYCODE_MEDIA_PLAY && !a.playing)
                        || (key == KeyEvent.KEYCODE_MEDIA_PAUSE && a.playing)) togglePlayback(a);
                showControls(a, true);
            }
            return true;
        }
        if (a.controlsVisible && down) scheduleHide(a);
        return false;
    }
}
