package com.pilipala.marcomovie;

import android.graphics.Color;
import android.net.Uri;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.pilipala.marcomovie.hud.EpisodeHoldSwitchOverlay;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * Playback resolution (direct, plugin/JS player, web resolver, magnet stream), player page
 * lifecycle, mini-player transitions, remote seek gesture, control overlay auto-hide, and watch
 * history bookmark persistence extracted from {@link MainActivity}.
 */
final class PlaybackController {
    private static final ExecutorService PLAYER_RESOLVE =
            createBoundedDaemonPool(6, "player-resolve");
    private static final ExecutorService PLAYER_INIT = createBoundedDaemonPool(1, "player-init");

    private static ExecutorService createBoundedDaemonPool(int maxThreads, final String name) {
        java.util.concurrent.ThreadPoolExecutor pool =
                new java.util.concurrent.ThreadPoolExecutor(
                        maxThreads,
                        maxThreads,
                        25L,
                        java.util.concurrent.TimeUnit.SECONDS,
                        new java.util.concurrent.LinkedBlockingQueue<Runnable>(),
                        r -> {
                            Thread t = new Thread(r, name);
                            t.setDaemon(true);
                            return t;
                        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    static final ExecutorService STORAGE_EXECUTOR = WatchHistory.STORAGE_EXECUTOR;
    private static final long DISK_SAVE_INTERVAL_MS = 15000L;

    private PlaybackController() {}

    static WatchHistory.Entry cloneBookmark(WatchHistory.Entry src) {
        return WatchHistory.cloneEntry(src);
    }

    static void updateInMemoryBookmark(MainActivity a) {
        if (a.player == null || !a.prepared || a.playingBookmark == null) return;
        try {
            int rawPos = a.player.getCurrentPosition();
            int position =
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
        int h = sec / 3600;
        int m = (sec / 60) % 60;
        int s = sec % 60;
        StringBuilder sb = new StringBuilder(8);
        if (h > 0) {
            sb.append(h).append(':');
        }
        if (m < 10) sb.append('0');
        sb.append(m).append(':');
        if (s < 10) sb.append('0');
        sb.append(s);
        return sb.toString();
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

    static void resolveWebPage(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode ep, String prefix) {
        String address = (prefix == null ? "" : prefix) + ep.url;
        final boolean timedLive =
                a.isTvDevice()
                        && a.liveSession != null
                        && "live".equals(s.key)
                        && ep.media != null
                        && ep.media.optBoolean("live");
        final int ticket = a.generation;
        final int serial = timedLive ? ++a.playbackResolveSerial : ++a.playbackResolveSerial;
        final long playReqSeq =
                a.playRequestSequencer.next(
                        TvPlayRequestSequencer.targetKeyFor(s, v, a.activeLine, ep));
        final Runnable timeout =
                () -> LiveController.failLiveResolve(a, ticket, serial, s, v, ep, "直播网页解析超时");
        if (!Cms.isHttp(address)) {
            if (timedLive) {
                LiveController.failLiveResolve(a, ticket, serial, s, v, ep, "解析页面地址不受支持。");
                return;
            }
            a.changingMiniEpisode = false;
            clearPlaybackLoading(a);
            failInPlaceSwitch(a, "解析页面地址不受支持。");
            return;
        }
        try {
            if (timedLive) {
                stopWeb(a);
                ep.media.put("_liveResolveStarted", SystemClock.elapsedRealtime());
                a.ui.postDelayed(timeout, LiveQualityPolicy.liveStartupTimeout(ep.media));
            }
            List<Cms.SniffRule> sniffRules =
                    a.config != null ? a.config.rules : java.util.Collections.emptyList();
            List<String> adHosts =
                    a.config != null ? a.config.ads : java.util.Collections.emptyList();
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
                                    if (ticket != a.generation
                                            || serial != a.playbackResolveSerial
                                            || !a.playRequestSequencer.isCurrent(playReqSeq))
                                        return;
                                    a.ui.removeCallbacks(timeout);
                                    a.webResolver = null;
                                    clearPlaybackLoading(a);
                                    Cms.Episode resolved = new Cms.Episode();
                                    resolved.name = ep.name;
                                    resolved.url = url;
                                    resolved.headers.putAll(headers);
                                    resolved.media = ep.media;
                                    if (timedLive)
                                        LiveController.openLivePlayerScreen(a, s, v, resolved);
                                    else openPlayer(a, s, v, resolved);
                                }

                                public void failed(String reason) {
                                    if (ticket == a.generation
                                            && serial == a.playbackResolveSerial
                                            && a.playRequestSequencer.isCurrent(playReqSeq)) {
                                        a.ui.removeCallbacks(timeout);
                                        if (timedLive) {
                                            LiveController.failLiveResolve(
                                                    a, ticket, serial, s, v, ep, reason);
                                            return;
                                        }
                                        a.changingMiniEpisode = false;
                                        clearPlaybackLoading(a);
                                        stopWeb(a);
                                        failInPlaceSwitch(a, reason);
                                    }
                                }
                            });
            ViewGroup host = a.playbackLoading != null ? a.playbackLoading : a.root;
            if (host != null && a.webResolver.view() != null) {
                host.addView(a.webResolver.view(), new FrameLayout.LayoutParams(1, 1));
            }
        } catch (Exception error) {
            AppLog.w("PlaybackController", "WebResolver init failed", error);
            a.ui.removeCallbacks(timeout);
            if (timedLive) {
                LiveController.failLiveResolve(a, ticket, serial, s, v, ep, "这台设备无法打开网页播放组件。");
                return;
            }
            a.changingMiniEpisode = false;
            clearPlaybackLoading(a);
            failInPlaceSwitch(a, "这台设备无法打开网页播放组件。");
        }
    }

    static void failInPlaceSwitch(MainActivity a, String message) {
        a.preservePlayerSurfaceOnSwitch = false;
        releaseParkedKernelPlayer(a);
        a.quietResolveGeneration = -1;
        clearPendingHistoryMigration(a);
        if (a.playerChrome != null) a.playerChrome.setLoading(false);
        if (a.current != null && a.current.player) {
            if (a.playerChrome != null && (!a.prepared || a.player == null)) {
                a.playerChrome.setTerminalError(message);
            }
            if (a.playStatus != null) a.playStatus.setText(message);
            showControls(a, true);
        }
        a.toast(message);
    }

    static void clearPendingHistoryMigration(MainActivity a) {
        if (a != null) {
            a.pendingHistoryMigration = null;
        }
    }

    static void clearMismatchedHistoryMigration(MainActivity a, Cms.Site site, Cms.Video video) {
        if (a == null || a.pendingHistoryMigration == null) return;
        String siteKey = site == null ? null : site.key;
        String videoId = video == null ? null : video.id;
        if (!a.pendingHistoryMigration.matchesTarget(siteKey, videoId)) {
            a.pendingHistoryMigration = null;
        }
    }

    static boolean matchesHistoryFallbackBookmark(
            WatchHistory.Entry bm, Cms.Site failedSite, Cms.Video video) {
        return matchesHistoryFallbackBookmark(null, bm, failedSite, video);
    }

    static boolean matchesHistoryFallbackBookmark(
            MainActivity a, WatchHistory.Entry bm, Cms.Site failedSite, Cms.Video video) {
        if (bm == null || bm.title == null || bm.title.trim().isEmpty()) return false;
        if (failedSite == null
                || failedSite.key == null
                || failedSite.key.isEmpty()
                || "live".equals(failedSite.key)) {
            return false;
        }
        if (video == null || video.id == null || video.id.isEmpty()) {
            return false;
        }
        boolean siteMatch =
                a != null
                        ? TvMultiSourceStore.siteMatchesHistoryKey(a, failedSite, bm.site)
                        : TvMultiSourceStore.siteMatchesHistoryKey(failedSite, bm.site);
        return siteMatch && video.id.equals(bm.id);
    }

    private static boolean tryHistoryCrossSourceFailover(
            MainActivity a,
            Cms.Site failedSite,
            Cms.Video video,
            int currentPositionMs,
            String reason) {
        if (a == null
                || failedSite == null
                || "live".equals(failedSite.key)
                || a.historyFallbackInFlight) {
            return false;
        }
        WatchHistory.Entry bm = a.historyFallbackBookmark;
        if (bm == null) {
            return false;
        }
        if (!matchesHistoryFallbackBookmark(a, bm, failedSite, video)) {
            a.historyFallbackBookmark = null;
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

    static TvCrossSourceHistoryMerger.EpisodeResumeMatch lookupSavedBookmarkResult(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        if (a == null
                || s == null
                || s.key == null
                || "live".equals(s.key)
                || v == null
                || ep == null) {
            return null;
        }
        int epIdx = line != null && line.episodes != null ? line.episodes.indexOf(ep) : -1;
        String tmdbKey = TvCrossSourceHistoryMerger.resolveTmdbKey(a, s, v);
        String doubanId = TvCrossSourceHistoryMerger.resolveDoubanId(a, s, v);
        String year = WatchHistory.sanitizeMediaYear(v.year);
        return TvCrossSourceHistoryMerger.findBestBookmarkForEpisode(
                a.watchHistory(),
                s,
                v,
                line,
                ep,
                epIdx,
                tmdbKey,
                doubanId,
                year,
                TvCrossSourceHistoryMerger.isEnabled(a));
    }

    static WatchHistory.Entry lookupSavedBookmark(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        TvCrossSourceHistoryMerger.EpisodeResumeMatch res =
                lookupSavedBookmarkResult(a, s, v, line, ep);
        return res != null ? res.bookmark : null;
    }

    static Cms.Site findPushSite(MainActivity a) {
        return PanSearchSupport.findPushSite(a);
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
     * bounded recursion depth, cycle protection, and multi-line candidate fallback.
     */
    private static PushPlayerAttempt resolveShareOrPushTarget(
            MainActivity a,
            Cms.Episode chosenEp,
            int preferredEpisodeIndex,
            String rawTarget,
            PlayerProbeBudget probes,
            DanmuOwnership.RequestContext danmuCtx,
            java.util.Set<String> visitedTargets,
            int hopDepth)
            throws Exception {
        if (hopDepth >= PanSearchSupport.MAX_PUSH_HOPS || rawTarget == null) return null;
        String cleanTarget = PanSearchSupport.stripPushScheme(rawTarget);
        if (cleanTarget.isEmpty() || !visitedTargets.add(cleanTarget)) return null;
        Cms.Site pushSite = findPushSite(a);
        if (pushSite == null) return null;
        SourceEngine pushEngine = a.engine(pushSite);
        Cms.Listing pushList = Cms.listing(pushEngine.detail(cleanTarget));
        if (pushList.videos.isEmpty() || pushList.videos.get(0).lines.isEmpty()) return null;
        List<PanSearchSupport.PushLineCandidate> candidates =
                PanSearchSupport.selectPushLineCandidates(
                        pushList.videos.get(0).lines, preferredEpisodeIndex);
        PushPlayerAttempt lastAttempt = null;
        Throwable lastErr = null;
        for (PanSearchSupport.PushLineCandidate cand : candidates) {
            if (probes != null && !probes.remember(pushSite, cand.flag, cand.episode.url)) {
                continue;
            }
            try {
                JSONObject pushRes;
                DanmuOwnership.RequestContext prevScope =
                        DanmuOwnership.GLOBAL.bindThreadScope(danmuCtx);
                try {
                    pushRes = new JSONObject(pushEngine.player(cand.flag, cand.episode.url));
                } finally {
                    DanmuOwnership.GLOBAL.restoreThreadScope(prevScope);
                }
                Cms.Episode epRes = pluginEpisode(pushSite, chosenEp, pushRes);
                String u = epRes.url == null ? "" : epRes.url.trim();
                String rawResUrl = pushRes.optString("url", "").trim();
                String shareCheck = !u.isEmpty() ? u : rawResUrl;
                if (PanSearchSupport.isShareOrPushTarget(shareCheck)) {
                    PushPlayerAttempt nested =
                            resolveShareOrPushTarget(
                                    a,
                                    chosenEp,
                                    preferredEpisodeIndex,
                                    shareCheck,
                                    probes,
                                    danmuCtx,
                                    visitedTargets,
                                    hopDepth + 1);
                    if (nested != null) return nested;
                }
                lastAttempt = new PushPlayerAttempt(pushRes, epRes, pushSite);
                boolean playable =
                        !u.isEmpty()
                                && !Cms.isNetdiskSharePage(u)
                                && !PanSearchSupport.isPushUrl(u)
                                && ((pushRes.optInt("parse", 0) != 0
                                                || pushRes.optInt("jx", 0) != 0)
                                        || ((Cms.isMedia(u) || u.startsWith("magnet:?"))
                                                && ensureReachablePlayableUrl(pushSite, epRes)));
                if (playable) return lastAttempt;
            } catch (Throwable e) {
                propagateLoginRequired(e);
                lastErr = e;
            }
        }
        if (lastAttempt != null) return lastAttempt;
        if (lastErr instanceof Exception) throw (Exception) lastErr;
        if (lastErr != null) {
            throw new java.io.IOException(
                    "推送播放解析失败：" + lastErr.getClass().getSimpleName(), lastErr);
        }
        return null;
    }

    static boolean looksLikeNetdiskLine(Cms.Site s, Cms.Line line, String url) {
        String combined =
                ((s != null && s.name != null ? s.name : "")
                                + " "
                                + (s != null && s.api != null ? s.api : "")
                                + " "
                                + (line != null && line.name != null ? line.name : "")
                                + " "
                                + (url != null ? url : ""))
                        .toLowerCase(Locale.ROOT);
        return combined.contains("原画")
                || combined.contains("原畫")
                || combined.contains("网盘")
                || combined.contains("云盘")
                || combined.contains("百度")
                || combined.contains("摆渡")
                || combined.contains("夸克")
                || combined.contains("夸父")
                || combined.contains("阿里")
                || combined.contains("天翼")
                || combined.contains("移动")
                || combined.contains("优汐")
                || combined.contains("嘟嘟")
                || combined.contains("迅雷")
                || combined.contains("雷鲸")
                || combined.contains("玩偶")
                || combined.contains("盘他")
                || combined.contains("扫码")
                || combined.contains("115")
                || combined.contains("123")
                || combined.contains("uc")
                || combined.contains("pan")
                || combined.contains("quark")
                || combined.contains("baidu")
                || combined.contains("wogg")
                || combined.contains("bpanso")
                || combined.contains("dudu")
                || combined.contains("youxi")
                || combined.contains("qr")
                || combined.contains("/proxy/play");
    }

    private static final long LOOPBACK_PROBE_TTL_MS = 8_000L;
    private static final java.util.concurrent.ConcurrentHashMap<Integer, long[]>
            LOOPBACK_PORT_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    static void clearLoopbackPortCache() {
        LOOPBACK_PORT_CACHE.clear();
    }

    static void markLoopbackPortUnreachable(int port) {
        if (port > 0 && port <= 65535 && port != ProxyAddress.port) {
            LOOPBACK_PORT_CACHE.put(port, new long[] {0L, System.currentTimeMillis()});
        }
    }

    private static boolean isOnAndroidMainThread() {
        try {
            android.os.Looper main = android.os.Looper.getMainLooper();
            return main != null && main == android.os.Looper.myLooper();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static int extractExternalLoopbackPort(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return -1;
        try {
            java.net.URI uri = new java.net.URI(ProxyAddress.sanitizePathAndQuery(rawUrl.trim()));
            if (!"http".equalsIgnoreCase(uri.getScheme())) return -1;
            if (!ProxyAddress.isLoopbackHost(uri.getHost())) return -1;
            int port = uri.getPort();
            if (port <= 0 || port == ProxyAddress.port) return -1;
            return port;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    static boolean isLoopbackPortReachable(int port) {
        if (port <= 0 || port > 65535) return false;
        if (port == ProxyAddress.port) return true;
        long now = System.currentTimeMillis();
        long[] cached = LOOPBACK_PORT_CACHE.get(port);
        if (cached != null && now - cached[1] >= 0 && now - cached[1] < LOOPBACK_PROBE_TTL_MS) {
            return cached[0] == 1L;
        }
        if (isOnAndroidMainThread()) {
            return cached == null || cached[0] == 1L;
        }
        boolean reachable = false;
        java.net.Socket sock = new java.net.Socket();
        try {
            sock.connect(new java.net.InetSocketAddress("127.0.0.1", port), 120);
            reachable = true;
        } catch (Throwable ignored) {
            reachable = false;
        } finally {
            try {
                sock.close();
            } catch (Throwable ignored) {
            }
        }
        LOOPBACK_PORT_CACHE.put(port, new long[] {reachable ? 1L : 0L, now});
        return reachable;
    }

    static boolean isUnreachableExternalLoopbackUrl(String rawUrl) {
        int port = extractExternalLoopbackPort(rawUrl);
        return port > 0 && !isLoopbackPortReachable(port);
    }

    static String unwrapUnreachableLoopbackProxyUrl(String rawUrl, Map<String, String> headersOut) {
        int deadPort = extractExternalLoopbackPort(rawUrl);
        if (deadPort <= 0) return "";
        try {
            java.net.URI uri = new java.net.URI(ProxyAddress.sanitizePathAndQuery(rawUrl.trim()));
            String rawQuery = uri.getRawQuery();
            String path = uri.getPath() == null ? "" : uri.getPath();
            String nestedUrl = "";
            String headerParam = "";
            boolean hasDoParam = false;
            if (rawQuery != null && !rawQuery.isEmpty()) {
                for (String pair : rawQuery.split("&")) {
                    if (pair.isEmpty()) continue;
                    int eq = pair.indexOf('=');
                    String k =
                            eq >= 0
                                    ? java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                                    : java.net.URLDecoder.decode(pair, "UTF-8");
                    String v =
                            eq >= 0
                                    ? java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                                    : "";
                    String kl = k.trim().toLowerCase(Locale.ROOT);
                    if ("do".equals(kl) && !v.trim().isEmpty()) {
                        hasDoParam = true;
                    } else if (("header".equals(kl) || "headers".equals(kl))
                            && !v.trim().isEmpty()
                            && headerParam.isEmpty()) {
                        headerParam = v.trim();
                    } else if (("url".equals(kl)
                                    || "u".equals(kl)
                                    || "target".equals(kl)
                                    || "src".equals(kl)
                                    || "link".equals(kl)
                                    || "playurl".equals(kl))
                            && !v.trim().isEmpty()
                            && nestedUrl.isEmpty()) {
                        String cand = v.trim();
                        if (cand.startsWith("http%3A")
                                || cand.startsWith("https%3A")
                                || cand.startsWith("http%3a")
                                || cand.startsWith("https%3a")) {
                            try {
                                cand = java.net.URLDecoder.decode(cand, "UTF-8").trim();
                            } catch (Throwable ignored) {
                            }
                        }
                        if (cand.regionMatches(true, 0, "http://", 0, 7)
                                || cand.regionMatches(true, 0, "https://", 0, 8)
                                || cand.regionMatches(true, 0, "proxy://", 0, 8)) {
                            nestedUrl = cand;
                        }
                    }
                }
            }
            if (!headerParam.isEmpty() && headersOut != null && headerParam.startsWith("{")) {
                try {
                    JSONObject hj = new JSONObject(headerParam);
                    java.util.Iterator<String> it = hj.keys();
                    while (it.hasNext()) {
                        String hk = it.next();
                        String hv = hj.optString(hk, "").trim();
                        if (!hv.isEmpty()) {
                            putHeaderIfAbsentIgnoreCase(headersOut, hk, hv);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!nestedUrl.isEmpty()) {
                String rewritten = LocalProxy.rewrite(nestedUrl);
                int nestedPort = extractExternalLoopbackPort(rewritten);
                if (nestedPort != deadPort
                        && Cms.isMedia(rewritten)
                        && !isUnreachableExternalLoopbackUrl(rewritten)) {
                    return rewritten;
                }
            }
            if (hasDoParam
                    && ProxyAddress.port > 0
                    && ("/proxy".equals(path) || path.startsWith("/proxy/"))
                    && rawQuery != null
                    && !rawQuery.isEmpty()) {
                String rerouted =
                        LocalProxy.rewrite(
                                "http://127.0.0.1:" + ProxyAddress.port + "/proxy?" + rawQuery);
                if (Cms.isMedia(rerouted)) {
                    return rerouted;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static void putHeaderIfAbsentIgnoreCase(
            Map<String, String> target, String key, String value) {
        if (target == null || key == null || key.trim().isEmpty() || value == null) return;
        for (String existing : target.keySet()) {
            if (existing != null && existing.equalsIgnoreCase(key)) return;
        }
        target.put(key, value);
    }

    static boolean ensureReachablePlayableUrl(Cms.Site s, Cms.Episode ep) {
        if (ep == null || ep.url == null || ep.url.trim().isEmpty()) return false;
        String current = ep.url.trim();
        if (!isUnreachableExternalLoopbackUrl(current)) {
            return true;
        }
        String unwrapped = unwrapUnreachableLoopbackProxyUrl(current, ep.headers);
        if (!unwrapped.isEmpty()) {
            ep.url = unwrapped;
            return true;
        }
        JSONArray qualities = ep.media != null ? ep.media.optJSONArray("qualities") : null;
        if (qualities != null && qualities.length() > 0) {
            for (int i = 0; i < qualities.length(); i++) {
                JSONObject q = qualities.optJSONObject(i);
                if (q == null) continue;
                String qUrl = q.optString("url", "").trim();
                if (qUrl.isEmpty()) continue;
                if (isUnreachableExternalLoopbackUrl(qUrl)) {
                    Map<String, String> extraH = new java.util.LinkedHashMap<>();
                    String qUnwrapped = unwrapUnreachableLoopbackProxyUrl(qUrl, extraH);
                    if (qUnwrapped.isEmpty()) continue;
                    applyCandidateHeaders(s, ep, q);
                    for (Map.Entry<String, String> entry : extraH.entrySet()) {
                        putHeaderIfAbsentIgnoreCase(ep.headers, entry.getKey(), entry.getValue());
                    }
                    ep.url = qUnwrapped;
                    try {
                        ep.media.put("_qualityIdx", i);
                    } catch (Throwable ignored) {
                    }
                    return true;
                }
                String rewritten = LocalProxy.rewrite(qUrl);
                if (Cms.isMedia(rewritten) || rewritten.startsWith("magnet:?")) {
                    applyCandidateHeaders(s, ep, q);
                    ep.url = rewritten;
                    try {
                        ep.media.put("_qualityIdx", i);
                    } catch (Throwable ignored) {
                    }
                    return true;
                }
            }
        }
        return false;
    }

    static boolean isQrOrAuthPromptLine(Cms.Line line, Cms.Episode ep) {
        String combined =
                ((line != null && line.name != null ? line.name : "")
                                + " "
                                + (ep != null && ep.name != null ? ep.name : "")
                                + " "
                                + (ep != null && ep.url != null ? ep.url : ""))
                        .toLowerCase(Locale.ROOT);
        return combined.contains("扫码")
                || combined.contains("二维码")
                || combined.contains("qr-required")
                || combined.contains("qrcode")
                || combined.contains("登录")
                || combined.contains("登入")
                || combined.contains("授权");
    }

    static boolean isGoProxyLineName(String lineName) {
        if (lineName == null || lineName.trim().isEmpty()) return false;
        String upper = lineName.trim().toUpperCase(Locale.ROOT);
        return upper.contains("GO原画")
                || upper.contains("GO原畫")
                || upper.contains("GOPROXY")
                || upper.contains("ALIPROXY")
                || upper.matches(".*(?:夸克|夸父|UC|优汐|阿里|百度|嘟嘟|115|123|天翼|移动|迅雷)\\s*GO.*");
    }

    static String extractCloudDriveFamily(String text) {
        if (text == null || text.trim().isEmpty()) return "";
        String lower = text.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("夸克") || lower.contains("夸父") || lower.contains("quark")) {
            return "quark";
        }
        if (lower.contains("uc") || lower.contains("优汐") || lower.contains("youxi")) {
            return "uc";
        }
        if (lower.contains("百度")
                || lower.contains("摆渡")
                || lower.contains("嘟嘟")
                || lower.contains("baidu")
                || lower.contains("dudu")) {
            return "baidu";
        }
        if (lower.contains("阿里") || lower.contains("阿狸") || lower.contains("ali")) {
            return "ali";
        }
        if (lower.contains("115")) return "115";
        if (lower.contains("123")) return "123";
        if (lower.contains("天翼") || lower.contains("189")) return "189";
        if (lower.contains("移动") || lower.contains("139")) return "139";
        if (lower.contains("迅雷") || lower.contains("雷鲸") || lower.contains("thunder")) {
            return "thunder";
        }
        return "";
    }

    static boolean isExpiredStreamHttpStatus(int httpStatus) {
        return httpStatus == 401 || httpStatus == 403 || httpStatus == 410 || httpStatus == 412;
    }

    static boolean shouldFreshReResolveOriginalLine(
            Cms.Site s,
            Cms.Line line,
            Cms.Episode ep,
            boolean prepared,
            int currentPos,
            WatchHistory.Entry historyFallback) {
        return shouldFreshReResolveOriginalLine(
                s, line, ep, prepared, currentPos, historyFallback, 0);
    }

    static boolean shouldFreshReResolveOriginalLine(
            Cms.Site s,
            Cms.Line line,
            Cms.Episode ep,
            boolean prepared,
            int currentPos,
            WatchHistory.Entry historyFallback,
            int lastHttpStatus) {
        if (s == null || "live".equals(s.key) || line == null || ep == null) return false;
        if (ep.media != null && ep.media.optBoolean("_freshReResolve", false)) return false;
        String u = ep.url == null ? "" : ep.url.trim();
        boolean startupFailure = !prepared || currentPos <= 0;
        boolean expiredStreamLink = isExpiredStreamHttpStatus(lastHttpStatus);
        if (!startupFailure && !expiredStreamLink) return false;
        return !s.supported()
                || historyFallback != null
                || looksLikeNetdiskLine(s, line, u)
                || ProxyAddress.isSourceProxy(u)
                || ProxyAddress.isInProcessMediaProxy(u)
                || u.contains("/proxy/");
    }

    static boolean canAutoHopToLine(Cms.Site s, Cms.Line candidateLine, Cms.Episode candidateEp) {
        if (candidateLine == null || candidateEp == null) return false;
        return !looksLikeNetdiskLine(s, candidateLine, candidateEp.url);
    }

    /**
     * Context-aware auto-hop policy: preserves R10.2 refusal to hop onto unrelated netdisk/QR
     * backup lines, while permitting safe same-drive fallback when a GO-proxy line (e.g.
     * {@code 夸克GO原画} / {@code UCGO原画}) fails on an unreachable local Go proxy port.
     */
    static boolean canAutoHopToLine(
            Cms.Site s, Cms.Line failedLine, Cms.Line candidateLine, Cms.Episode candidateEp) {
        if (candidateLine == null || candidateEp == null) return false;
        if (isQrOrAuthPromptLine(candidateLine, candidateEp)) return false;
        if (canAutoHopToLine(s, candidateLine, candidateEp)) return true;
        if (failedLine == null || candidateLine == failedLine) return false;
        String failedFam = extractCloudDriveFamily(failedLine.name);
        String candFam = extractCloudDriveFamily(candidateLine.name);
        if (!failedFam.isEmpty()
                && failedFam.equals(candFam)
                && !isGoProxyLineName(candidateLine.name)) {
            return true;
        }
        return false;
    }

    static boolean isDeadGoProxyLine(Cms.Line line) {
        if (line == null || !isGoProxyLineName(line.name)) return false;
        if (isOnAndroidMainThread()) return false;
        return !isLoopbackPortReachable(10078);
    }

    /**
     * Tier-2 sibling auto-hop policy: used ONLY after all same-drive / direct candidates fail on
     * the current video. Permits hopping from a failed cloud-drive line (e.g. {@code UCGO原画} +
     * {@code UC预覧画质} both expired) to another non-GO, non-QR cloud-drive line on the SAME video
     * (e.g. {@code 夸克预覧画质} / {@code 夸克原画}), while still refusing QR/login lines and keeping
     * non-netdisk direct lines strictly isolated (R10.2).
     */
    static boolean canAutoHopCrossDriveFallback(
            Cms.Site s, Cms.Line failedLine, Cms.Line candidateLine, Cms.Episode candidateEp) {
        if (failedLine == null
                || candidateLine == null
                || candidateLine == failedLine
                || candidateEp == null) {
            return false;
        }
        if (isQrOrAuthPromptLine(candidateLine, candidateEp)) return false;
        if (isGoProxyLineName(candidateLine.name)) return false;
        String failedFam = extractCloudDriveFamily(failedLine.name);
        String candFam = extractCloudDriveFamily(candidateLine.name);
        return !failedFam.isEmpty() && !candFam.isEmpty() && !failedFam.equals(candFam);
    }

    private static java.util.Set<String> readTriedLineNames(Cms.Episode ep, Cms.Line activeLine) {
        java.util.Set<String> tried = new java.util.LinkedHashSet<>();
        if (activeLine != null && activeLine.name != null && !activeLine.name.trim().isEmpty()) {
            tried.add(activeLine.name.trim());
        }
        if (ep != null && ep.media != null) {
            org.json.JSONArray arr = ep.media.optJSONArray("_triedLines");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String n = arr.optString(i, "").trim();
                    if (!n.isEmpty()) tried.add(n);
                }
            }
        }
        return tried;
    }

    private static void recordTriedLineNames(Cms.Episode nextEp, java.util.Set<String> tried) {
        if (nextEp == null || nextEp.media == null || tried == null || tried.isEmpty()) return;
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (String n : tried) {
                if (n != null && !n.trim().isEmpty()) arr.put(n.trim());
            }
            nextEp.media.put("_triedLines", arr);
        } catch (Exception ignored) {
        }
    }

    private static final int MAX_BACKUP_LINES = 3;

    static final class PlayerProbeBudget {
        private final java.util.Set<List<String>> tried = new java.util.HashSet<>();
        private int backups;

        boolean remember(Cms.Site site, String flag, String id) {
            if (id == null || id.trim().isEmpty()) return false;
            return tried.add(
                    java.util.Arrays.asList(site.key, flag == null ? "" : flag.trim(), id.trim()));
        }

        boolean hasBackup(boolean reserveSearch) {
            return backups < MAX_BACKUP_LINES - (reserveSearch ? 1 : 0);
        }

        boolean takeBackup(Cms.Site site, String flag, String id, boolean reserveSearch) {
            if (!hasBackup(reserveSearch) || !remember(site, flag, id)) return false;
            backups++;
            return true;
        }
    }

    static FreshOriginalTarget nextLineAfterPlaybackFailure(
            Cms.Site site,
            Cms.Video video,
            Cms.Line activeLine,
            Cms.Episode original,
            Cms.Episode resolved) {
        if (resolved == null
                || resolved.media == null
                || video == null
                || activeLine == null
                || !video.lines.contains(activeLine)) return null;
        int hops = resolved.media.optInt("_lineHopCount", 0);
        if (hops >= Math.min(MAX_BACKUP_LINES, video.lines.size() - 1)) return null;
        java.util.Set<String> tried = readTriedLineNames(resolved, activeLine);
        List<Cms.Line> candidates = rankSiblingFallbackLines(site, activeLine, video.lines);
        for (int tier = 0; tier < 2; tier++) {
            for (Cms.Line candidate : candidates) {
                if (candidate.name != null && tried.contains(candidate.name.trim())) continue;
                Cms.Episode next =
                        findMatchingEpisode(
                                candidate, activeLine, original != null ? original : resolved);
                boolean eligible =
                        tier == 0
                                ? canAutoHopToLine(site, activeLine, candidate, next)
                                : canAutoHopCrossDriveFallback(site, activeLine, candidate, next);
                if (!eligible) continue;
                if (next.media == null) next.media = new JSONObject();
                MediaOptions.copyRecoveryState(resolved, next);
                try {
                    next.media.put("_lineHopCount", hops + 1);
                } catch (org.json.JSONException ignored) {
                    return null;
                }
                recordTriedLineNames(next, tried);
                return new FreshOriginalTarget(candidate, next);
            }
        }
        return null;
    }

    static List<Cms.Line> rankSiblingFallbackLines(
            Cms.Site s, Cms.Line failedLine, List<Cms.Line> allLines) {
        List<Cms.Line> out = new ArrayList<>();
        if (allLines == null || allLines.isEmpty()) return out;
        String failedFam = failedLine != null ? extractCloudDriveFamily(failedLine.name) : "";
        List<Cms.Line> sameDriveNonGo = new ArrayList<>();
        List<Cms.Line> otherDirect = new ArrayList<>();
        List<Cms.Line> rest = new ArrayList<>();
        int startIdx = failedLine != null ? allLines.indexOf(failedLine) : -1;
        int n = allLines.size();
        for (int off = 0; off < n; off++) {
            int idx = startIdx >= 0 ? (startIdx + 1 + off) % n : off;
            Cms.Line cand = allLines.get(idx);
            if (cand == null
                    || cand == failedLine
                    || cand.episodes == null
                    || cand.episodes.isEmpty()) {
                continue;
            }
            String candFam = extractCloudDriveFamily(cand.name);
            if (!failedFam.isEmpty()
                    && failedFam.equals(candFam)
                    && !isGoProxyLineName(cand.name)) {
                sameDriveNonGo.add(cand);
            } else if (!looksLikeNetdiskLine(s, cand, "")) {
                otherDirect.add(cand);
            } else {
                rest.add(cand);
            }
        }
        out.addAll(sameDriveNonGo);
        out.addAll(otherDirect);
        out.addAll(rest);
        return out;
    }

    static Cms.Video searchFreshVideoOnSameSite(
            MainActivity a, Cms.Site s, String title, String oldVodId) {
        if (a == null || s == null || !s.searchable || title == null || title.trim().isEmpty()) {
            return null;
        }
        try {
            String cleanKw = HistoryResumeMatcher.cleanSearchTitle(title);
            if (cleanKw.isEmpty()) return null;
            WatchHistory.Entry probe = new WatchHistory.Entry();
            probe.title = title.trim();
            probe.id = oldVodId == null ? "" : oldVodId.trim();
            TvSearchContext scope = new TvSearchContext(a.config, a.privateMode, a.engineEpoch);
            List<Cms.Video> cands = TvNativeCheckClient.fetchPage(a, scope, s, cleanKw, 1).videos;
            if (cands == null || cands.isEmpty()) return null;
            Cms.Video bestDifferent = null;
            int bestDiffScore = 54;
            Cms.Video bestAny = null;
            int bestAnyScore = 54;
            for (Cms.Video cand : cands) {
                if (cand == null) continue;
                int sc = HistoryResumeMatcher.scoreTitleMatch(probe, cand);
                boolean sameOldId =
                        oldVodId != null
                                && !oldVodId.trim().isEmpty()
                                && oldVodId.trim().equals(cand.id);
                if (!sameOldId && sc > bestDiffScore) {
                    bestDiffScore = sc;
                    bestDifferent = cand;
                }
                if (sc > bestAnyScore) {
                    bestAnyScore = sc;
                    bestAny = cand;
                }
            }
            Cms.Video picked = bestDifferent != null ? bestDifferent : bestAny;
            if (picked == null) return null;
            Cms.Video loaded = null;
            if (picked.lines != null && !picked.lines.isEmpty()) {
                loaded = picked;
            } else if (picked.id != null && !picked.id.trim().isEmpty()) {
                String cacheKey =
                        a.engineEpoch + ":" + s.key.length() + ":" + s.key + picked.id.trim();
                a.detailCache.remove(cacheKey);
                SourceController.invalidateDetailDiskCache(a, s, picked.id.trim());
                String rawDet = SourceController.engine(a, s, scope).detail(picked.id.trim());
                Cms.Listing detList = Cms.listing(rawDet);
                if (!detList.videos.isEmpty()) {
                    loaded = detList.videos.get(0);
                    if (loaded.id == null || loaded.id.trim().isEmpty()) {
                        loaded.id = picked.id.trim();
                    }
                }
            }
            if (loaded != null) {
                if (loaded.title == null
                        || loaded.title.trim().isEmpty()
                        || TvTitleNormalizer.isGenericPanPlaceholderTitle(loaded.title)) {
                    loaded.title =
                            picked.title != null
                                            && !picked.title.isEmpty()
                                            && !TvTitleNormalizer.isGenericPanPlaceholderTitle(
                                                    picked.title)
                                    ? picked.title
                                    : title.trim();
                }
                if ((loaded.searchQuery == null || loaded.searchQuery.trim().isEmpty())
                        && picked.searchQuery != null
                        && !picked.searchQuery.trim().isEmpty()) {
                    loaded.searchQuery = picked.searchQuery.trim();
                }
                if (loaded.poster == null || loaded.poster.trim().isEmpty()) {
                    loaded.poster = picked.poster;
                }
            }
            return loaded;
        } catch (Throwable err) {
            AppLog.w("PlaybackController", "same-site search recovery failed", err);
            return null;
        }
    }

    static FreshOriginalTarget resolveFallbackNonGoSameDriveTarget(
            Cms.Video freshVideo,
            Cms.Line origLine,
            Cms.Episode origEp,
            String origLineName,
            String origEpName,
            int origEpIdx) {
        if (freshVideo == null || freshVideo.lines == null || freshVideo.lines.isEmpty()) {
            return new FreshOriginalTarget(null, null);
        }
        String failedFam = extractCloudDriveFamily(origLineName);
        if (failedFam.isEmpty()) return new FreshOriginalTarget(null, null);
        for (Cms.Line candLine : freshVideo.lines) {
            if (candLine == null || candLine.episodes == null || candLine.episodes.isEmpty()) {
                continue;
            }
            if (isQrOrAuthPromptLine(candLine, null)) continue;
            if (isGoProxyLineName(candLine.name)) continue;
            if (!failedFam.equals(extractCloudDriveFamily(candLine.name))) continue;
            FreshOriginalTarget sub =
                    resolveFreshOriginalTarget(
                            freshVideo, origLine, origEp, candLine.name, origEpName, origEpIdx);
            if (sub != null && sub.line != null && sub.episode != null) {
                return sub;
            }
        }
        return new FreshOriginalTarget(null, null);
    }

    static final String FRESH_RE_RESOLVE_STATUS_TEXT = "正在刷新播放地址…";

    /**
     * Determines whether an opening-stage playback failure on a plugin/netdisk/proxy source can
     * attempt a fast {@code engine.player(flag, id)} refresh BEFORE invalidating detail cache and
     * performing a multi-second {@code detail()} + same-site {@code search()} roundtrip.
     */
    static boolean shouldAttemptFastPlayerReResolve(
            Cms.Site s, Cms.Line origLine, Cms.Episode origEp, String failedResolvedUrl) {
        if (s == null || "live".equals(s.key) || s.supported()) return false;
        if (origLine == null || origEp == null) return false;
        if (isGoProxyLineName(origLine.name)) return false;
        String origUrl = origEp.url == null ? "" : origEp.url.trim();
        if (origUrl.isEmpty()) return false;
        if (isUnreachableExternalLoopbackUrl(origUrl)) return false;
        if (origUrl.regionMatches(true, 0, "push://", 0, 7)) return false;
        return !Cms.isNetdiskSharePage(origUrl);
    }

    /**
     * Checks whether a fast {@code player()} retry yielded a usable stream URL without duplicating
     * an already-failed static direct URL.
     */
    static boolean isUsableFastPlayerReResolveResult(
            Cms.Episode candidate, String failedResolvedUrl) {
        if (candidate == null || candidate.url == null) return false;
        String url = candidate.url.trim();
        if (url.isEmpty()) return false;
        if (url.regionMatches(true, 0, "push://", 0, 7)) return false;
        if (candidate.media != null
                && (candidate.media.optInt("parse", 0) != 0
                        || candidate.media.optInt("jx", 0) != 0)) {
            return false;
        }
        String rewritten = LocalProxy.rewrite(url);
        if (rewritten == null || rewritten.trim().isEmpty()) return false;
        if (isUnreachableExternalLoopbackUrl(rewritten)) return false;
        if (!rewritten.regionMatches(true, 0, "http://", 0, 7)
                && !rewritten.regionMatches(true, 0, "https://", 0, 8)) {
            return false;
        }
        if (Cms.isNetdiskSharePage(rewritten)) return false;
        String failed = failedResolvedUrl == null ? "" : failedResolvedUrl.trim();
        if (!failed.isEmpty()
                && (url.equals(failed) || rewritten.equals(LocalProxy.rewrite(failed)))) {
            // Same static URL is likely genuinely expired; only reuse if it is a dynamic loopback
            // proxy route that regenerates tokens per HTTP request.
            return ProxyAddress.isSourceProxy(rewritten) || rewritten.contains("/proxy/");
        }
        return true;
    }

    private static void triggerFreshOriginalLineReResolve(
            final MainActivity a,
            final int ticket,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Line origLine,
            final Cms.Episode origEp,
            final String failedResolvedUrl,
            final int resumePos) {
        triggerFreshOriginalLineReResolve(
                a, ticket, s, v, origLine, origEp, failedResolvedUrl, resumePos, 0);
    }

    private static void triggerFreshOriginalLineReResolve(
            final MainActivity a,
            final int ticket,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Line origLine,
            final Cms.Episode origEp,
            final String failedResolvedUrl,
            final int resumePos,
            final int failedHttpStatus) {
        final int serial = a.playbackResolveSerial;
        final String origLineName = origLine != null && origLine.name != null ? origLine.name : "";
        final String origEpName = origEp != null && origEp.name != null ? origEp.name : "";
        final int origEpIdx =
                (origLine != null && origLine.episodes != null && origEp != null)
                        ? origLine.episodes.indexOf(origEp)
                        : -1;
        a.resumeAt = Math.max(0, resumePos);
        if (a.playStatus != null) {
            a.playStatus.setText(FRESH_RE_RESOLVE_STATUS_TEXT);
        }
        final boolean rotateQuarkCookieFirst =
                isExpiredStreamHttpStatus(failedHttpStatus)
                        && ("quark".equals(extractCloudDriveFamily(origLineName))
                                || "quark".equals(extractCloudDriveFamily(s != null ? s.name : ""))
                                || (failedResolvedUrl != null
                                        && failedResolvedUrl
                                                .toLowerCase(Locale.ROOT)
                                                .contains("quark.cn")));
        final boolean tryFastPlayer =
                (origEp == null
                                || origEp.media == null
                                || !origEp.media.optBoolean("_fastPlayerReResolve", false))
                        && shouldAttemptFastPlayerReResolve(s, origLine, origEp, failedResolvedUrl);
        final DanmuOwnership.RequestContext fastDanmuCtx =
                tryFastPlayer ? beginDanmuContext(a, s, v, origLine, origEp, false) : null;
        Future<?> req =
                RequestScope.submit(
                        PLAYER_RESOLVE,
                        () -> {
                            if (rotateQuarkCookieFirst) {
                                TvCloudShareResolver.rotateVaultQuarkCookieBestEffort(a);
                            }
                            // Fast path: for plugin/netdisk/proxy sources whose vod_id is still
                            // valid and only the short-lived stream URL expired or had a first-hit
                            // hiccup, re-call engine.player() directly (<1s) before clearing detail
                            // caches and doing a full detail()+search() roundtrip.
                            if (tryFastPlayer) {
                                try {
                                    String rawPlayer;
                                    DanmuOwnership.RequestContext prevScope =
                                            DanmuOwnership.GLOBAL.bindThreadScope(fastDanmuCtx);
                                    try {
                                        rawPlayer = a.engine(s).player(origLineName, origEp.url);
                                    } finally {
                                        DanmuOwnership.GLOBAL.restoreThreadScope(prevScope);
                                    }
                                    if (rawPlayer != null && !rawPlayer.trim().isEmpty()) {
                                        JSONObject fastJson = new JSONObject(rawPlayer);
                                        Cms.Episode fastCandidate =
                                                pluginEpisode(s, origEp, fastJson);
                                        if (isUsableFastPlayerReResolveResult(
                                                fastCandidate, failedResolvedUrl)) {
                                            MediaOptions.copyRecoveryState(origEp, fastCandidate);
                                            try {
                                                fastCandidate.media.put(
                                                        "_fastPlayerReResolve", true);
                                                fastCandidate.media.remove("_freshReResolve");
                                            } catch (Exception ignored) {
                                            }
                                            final Cms.Episode readyFastEp = fastCandidate;
                                            a.ui.post(
                                                    () -> {
                                                        if (ticket != a.generation
                                                                || serial != a.playbackResolveSerial
                                                                || a.isFinishing()) return;
                                                        if (origEp != null
                                                                && origEp.media != null) {
                                                            try {
                                                                origEp.media.put(
                                                                        "_fastPlayerReResolve",
                                                                        true);
                                                                origEp.media.remove(
                                                                        "_freshReResolve");
                                                            } catch (Exception ignored) {
                                                            }
                                                        }
                                                        a.resumeAt = Math.max(0, resumePos);
                                                        a.activeLine = origLine;
                                                        a.activeEpisode = origEp;
                                                        rememberEpisodeOnBackStack(
                                                                a, origLine, origEp);
                                                        openPlayer(a, s, v, readyFastEp);
                                                    });
                                            return;
                                        }
                                    }
                                } catch (Throwable fastErr) {
                                    boolean loginErr =
                                            fastErr instanceof LoginRequired
                                                    || PlaybackFailure.requiresNetdiskLogin(
                                                            fastErr.getMessage());
                                    if (loginErr) {
                                        final String loginMsg =
                                                fastErr.getMessage() == null
                                                        ? "网盘登录已过期，请重新扫码登录"
                                                        : fastErr.getMessage();
                                        a.ui.post(
                                                () -> {
                                                    if (ticket != a.generation
                                                            || serial != a.playbackResolveSerial
                                                            || a.isFinishing()) return;
                                                    clearPlaybackLoading(a);
                                                    failInPlaceSwitch(a, loginMsg);
                                                });
                                        return;
                                    }
                                    AppLog.w(
                                            "PlaybackController",
                                            "fast player() re-resolve fell back to fresh detail()",
                                            fastErr);
                                }
                            }
                            if (origEp != null && origEp.media != null) {
                                final Cms.Episode markOrig = origEp;
                                a.ui.post(
                                        () -> {
                                            if (ticket != a.generation
                                                    || serial != a.playbackResolveSerial
                                                    || a.isFinishing()) return;
                                            try {
                                                markOrig.media.put("_freshReResolve", true);
                                            } catch (Exception ignored) {
                                            }
                                        });
                            }
                            Cms.Video freshVideo = null;
                            Cms.Line freshLine = null;
                            Cms.Episode freshEp = null;
                            try {
                                if (v != null && v.id != null && !v.id.trim().isEmpty()) {
                                    String cacheKey =
                                            a.engineEpoch
                                                    + ":"
                                                    + s.key.length()
                                                    + ":"
                                                    + s.key
                                                    + v.id;
                                    a.detailCache.remove(cacheKey);
                                    SourceController.invalidateDetailDiskCache(a, s, v.id);
                                    String rawDetail = a.engine(s).detail(v.id);
                                    Cms.Listing listing = Cms.listing(rawDetail);
                                    if (!listing.videos.isEmpty()) {
                                        freshVideo = listing.videos.get(0);
                                        if (freshVideo.id == null || freshVideo.id.isEmpty()) {
                                            freshVideo.id = v.id;
                                        }
                                        if (freshVideo.title == null
                                                || freshVideo.title.isEmpty()
                                                || (TvTitleNormalizer.isGenericPanPlaceholderTitle(
                                                                freshVideo.title)
                                                        && v.title != null
                                                        && !TvTitleNormalizer
                                                                .isGenericPanPlaceholderTitle(
                                                                        v.title))) {
                                            freshVideo.title = v.title;
                                        }
                                        if ((freshVideo.searchQuery == null
                                                        || freshVideo.searchQuery.trim().isEmpty())
                                                && v.searchQuery != null
                                                && !v.searchQuery.trim().isEmpty()) {
                                            freshVideo.searchQuery = v.searchQuery.trim();
                                        }
                                        if (v.aliases != null && !v.aliases.isEmpty()) {
                                            for (String al : v.aliases) {
                                                if (al != null
                                                        && !al.trim().isEmpty()
                                                        && !freshVideo.aliases.contains(
                                                                al.trim())) {
                                                    freshVideo.aliases.add(al.trim());
                                                }
                                            }
                                        }
                                        if (freshVideo.poster == null
                                                || freshVideo.poster.isEmpty()) {
                                            freshVideo.poster = v.poster;
                                        }
                                        if (isGoProxyLineName(origLineName)
                                                && !isLoopbackPortReachable(10078)) {
                                            FreshOriginalTarget nonGo =
                                                    resolveFallbackNonGoSameDriveTarget(
                                                            freshVideo,
                                                            origLine,
                                                            origEp,
                                                            origLineName,
                                                            origEpName,
                                                            origEpIdx);
                                            if (nonGo.line != null && nonGo.episode != null) {
                                                freshLine = nonGo.line;
                                                freshEp = nonGo.episode;
                                            }
                                        }
                                        if (freshLine == null || freshEp == null) {
                                            FreshOriginalTarget matched =
                                                    resolveFreshOriginalTarget(
                                                            freshVideo,
                                                            origLine,
                                                            origEp,
                                                            origLineName,
                                                            origEpName,
                                                            origEpIdx);
                                            freshLine = matched.line;
                                            freshEp = matched.episode;
                                        }
                                        if ((freshLine == null || freshEp == null)
                                                && isGoProxyLineName(origLineName)) {
                                            FreshOriginalTarget nonGo =
                                                    resolveFallbackNonGoSameDriveTarget(
                                                            freshVideo,
                                                            origLine,
                                                            origEp,
                                                            origLineName,
                                                            origEpName,
                                                            origEpIdx);
                                            if (nonGo.line != null && nonGo.episode != null) {
                                                freshLine = nonGo.line;
                                                freshEp = nonGo.episode;
                                            }
                                        }
                                        if (freshLine != null
                                                && freshEp != null
                                                && !freshVideo.lines.isEmpty()) {
                                            a.detailCache.put(cacheKey, rawDetail);
                                            SourceController.updateDetailDiskCache(
                                                    a, s, v.id, rawDetail);
                                        }
                                    }
                                }
                            } catch (Throwable err) {
                                AppLog.w(
                                        "PlaybackController",
                                        "fresh detail re-resolve failed, falling back to search/player()",
                                        err);
                            }
                            // If old vod_id failed, vanished, or returned the exact same expired
                            // episode URL, re-search the EXACT SAME site by title to obtain fresh
                            // vod_id & play URLs (fixing history stale-ID failures where searching
                            // the same site works!).
                            String origUrlNorm =
                                    origEp != null && origEp.url != null ? origEp.url.trim() : "";
                            boolean sameStaleDirectUrl =
                                    freshEp != null
                                            && freshEp.url != null
                                            && !origUrlNorm.isEmpty()
                                            && origUrlNorm.equals(freshEp.url.trim())
                                            && (s.supported()
                                                    || isUnreachableExternalLoopbackUrl(
                                                            origUrlNorm));
                            if ((freshVideo == null
                                            || freshLine == null
                                            || freshEp == null
                                            || sameStaleDirectUrl)
                                    && s != null
                                    && s.searchable
                                    && v != null
                                    && v.title != null
                                    && !v.title.trim().isEmpty()) {
                                Cms.Video searchedVideo =
                                        searchFreshVideoOnSameSite(a, s, v.title, v.id);
                                if (searchedVideo != null
                                        && searchedVideo.lines != null
                                        && !searchedVideo.lines.isEmpty()) {
                                    FreshOriginalTarget sMatch =
                                            resolveFreshOriginalTarget(
                                                    searchedVideo,
                                                    origLine,
                                                    origEp,
                                                    origLineName,
                                                    origEpName,
                                                    origEpIdx);
                                    Cms.Line sLine = sMatch.line;
                                    Cms.Episode sEp = sMatch.episode;
                                    if ((sLine == null || sEp == null)
                                            && isGoProxyLineName(origLineName)) {
                                        FreshOriginalTarget nonGo =
                                                resolveFallbackNonGoSameDriveTarget(
                                                        searchedVideo,
                                                        origLine,
                                                        origEp,
                                                        origLineName,
                                                        origEpName,
                                                        origEpIdx);
                                        if (nonGo.line != null && nonGo.episode != null) {
                                            sLine = nonGo.line;
                                            sEp = nonGo.episode;
                                        }
                                    }
                                    if (sLine == null || sEp == null) {
                                        WatchHistory.Entry synth = new WatchHistory.Entry();
                                        synth.title = v.title;
                                        synth.line = origLineName;
                                        synth.episode = origEpName;
                                        synth.index = Math.max(0, origEpIdx);
                                        HistoryResumeMatcher.EpisodeMatch hm =
                                                HistoryResumeMatcher.matchEpisode(
                                                        searchedVideo, synth);
                                        if (hm != null
                                                && hm.line != null
                                                && hm.episode != null
                                                && !isQrOrAuthPromptLine(hm.line, hm.episode)) {
                                            int origSeason =
                                                    TvSeriesScraper.extractSeasonNumber(origEpName);
                                            int candSeason =
                                                    TvSeriesScraper.extractSeasonNumber(
                                                            hm.episode.name);
                                            boolean seasonSafe =
                                                    origSeason <= 0
                                                            ? candSeason <= 1
                                                            : (candSeason == origSeason);
                                            if (seasonSafe) {
                                                sLine = hm.line;
                                                sEp = hm.episode;
                                            }
                                        }
                                    }
                                    if (sLine != null && sEp != null) {
                                        freshVideo = searchedVideo;
                                        freshLine = sLine;
                                        freshEp = sEp;
                                    }
                                }
                            }
                            final boolean refreshedDetailReturned = freshVideo != null;
                            if (refreshedDetailReturned && (freshLine == null || freshEp == null)) {
                                // Original line or episode vanished / could not be uniquely
                                // confirmed (e.g. wrong season or QR/netdisk backup occupying the
                                // old index); preserve saved progress and let the user retry or
                                // pick manually.
                                final String msg;
                                if (freshLine == null) {
                                    String missingLabel =
                                            origLineName.isEmpty()
                                                    ? "原线路"
                                                    : "原线路「" + origLineName + "」";
                                    msg = missingLabel + "已下线或更换，已保留观看进度，请重试或手动切换其他线路";
                                } else {
                                    String epLabel =
                                            origEpName.isEmpty()
                                                    ? "原剧集"
                                                    : "原剧集「" + origEpName + "」";
                                    msg = epLabel + "未能唯一确认或已下线，已保留观看进度，请重试或手动选集";
                                }
                                a.ui.post(
                                        () -> {
                                            if (ticket != a.generation
                                                    || serial != a.playbackResolveSerial
                                                    || a.isFinishing()) return;
                                            a.resumeAt = Math.max(0, resumePos);
                                            clearPlaybackLoading(a);
                                            if (a.playStatus != null) {
                                                a.playStatus.setText(msg);
                                            }
                                            if (a.playerChrome != null) {
                                                a.playerChrome.setTerminalError(msg);
                                            }
                                            if (a.playbackControls != null) {
                                                showControls(a, true);
                                            }
                                        });
                                return;
                            }
                            final Cms.Video targetVideo = freshVideo != null ? freshVideo : v;
                            final Cms.Line targetLine = freshLine != null ? freshLine : origLine;
                            final Cms.Episode targetEp = freshEp != null ? freshEp : origEp;
                            a.ui.post(
                                    () -> {
                                        if (ticket != a.generation
                                                || serial != a.playbackResolveSerial
                                                || a.isFinishing()) return;
                                        a.resumeAt = Math.max(0, resumePos);
                                        if (targetVideo != null
                                                && targetLine != null
                                                && targetEp != null) {
                                            MediaOptions.copyRecoveryState(origEp, targetEp);
                                            rememberEpisodeOnBackStack(a, targetLine, targetEp);
                                            resolveWithinPlayRequest(
                                                    a, s, targetVideo, targetLine, targetEp);
                                        }
                                    });
                        });
        a.pageRequests.add(req);
    }

    static final class FreshOriginalTarget {
        final Cms.Line line;
        final Cms.Episode episode;

        FreshOriginalTarget(Cms.Line line, Cms.Episode episode) {
            this.line = line;
            this.episode = episode;
        }
    }

    static FreshOriginalTarget resolveFreshOriginalTarget(
            Cms.Video freshVideo,
            Cms.Line origLine,
            Cms.Episode origEp,
            String origLineName,
            String origEpName,
            int origEpIdx) {
        if (freshVideo == null || freshVideo.lines == null || freshVideo.lines.isEmpty()) {
            return new FreshOriginalTarget(null, null);
        }
        String cleanLineName = origLineName == null ? "" : origLineName.trim();
        String normOrigLine = normalizeLineIdentity(cleanLineName);
        Cms.Line freshLine = null;
        if (!cleanLineName.isEmpty()) {
            for (Cms.Line candLine : freshVideo.lines) {
                if (candLine != null
                        && cleanLineName.equals(candLine.name)
                        && !candLine.episodes.isEmpty()) {
                    freshLine = candLine;
                    break;
                }
            }
        }
        if (freshLine == null && !normOrigLine.isEmpty()) {
            for (Cms.Line candLine : freshVideo.lines) {
                if (candLine != null
                        && normOrigLine.equals(normalizeLineIdentity(candLine.name))
                        && !candLine.episodes.isEmpty()) {
                    freshLine = candLine;
                    break;
                }
            }
        }
        // NEVER fall back by old list index when origLineName vanished:
        // another line (e.g. QR/netdisk backup "优汐扫码") may now occupy the old index.
        if (freshLine == null || freshLine.episodes.isEmpty()) {
            return new FreshOriginalTarget(null, null);
        }
        Cms.Episode freshEp = null;
        String origStableId = extractStableEpisodeId(origEp);
        if (!origStableId.isEmpty()) {
            List<Cms.Episode> byId = new ArrayList<>();
            for (Cms.Episode candEp : freshLine.episodes) {
                if (candEp != null && origStableId.equals(extractStableEpisodeId(candEp))) {
                    byId.add(candEp);
                }
            }
            if (byId.size() == 1) {
                freshEp = byId.get(0);
            }
        }
        String cleanEpName = origEpName == null ? "" : origEpName.trim();
        String normOrigEp = normalizeLineIdentity(cleanEpName);
        if (freshEp == null && !cleanEpName.isEmpty()) {
            List<Cms.Episode> exactMatches = new ArrayList<>();
            for (Cms.Episode candEp : freshLine.episodes) {
                if (candEp != null && cleanEpName.equals(candEp.name)) {
                    exactMatches.add(candEp);
                }
            }
            if (exactMatches.size() == 1) {
                freshEp = exactMatches.get(0);
            }
        }
        if (freshEp == null && !normOrigEp.isEmpty()) {
            List<Cms.Episode> normMatches = new ArrayList<>();
            for (Cms.Episode candEp : freshLine.episodes) {
                if (candEp != null && normOrigEp.equals(normalizeLineIdentity(candEp.name))) {
                    normMatches.add(candEp);
                }
            }
            if (normMatches.size() == 1) {
                freshEp = normMatches.get(0);
            }
        }
        if (freshEp == null && !cleanEpName.isEmpty()) {
            int origSeason = TvSeriesScraper.extractSeasonNumber(cleanEpName);
            int origNum = TvSeriesScraper.extractEpisodeNumber(cleanEpName);
            boolean origSpecial = TvSeriesScraper.isSpecialEpisode(cleanEpName);
            if (origNum > 0) {
                List<Cms.Episode> equivMatches = new ArrayList<>();
                for (Cms.Episode candEp : freshLine.episodes) {
                    if (candEp == null) continue;
                    String candName = candEp.name == null ? "" : candEp.name.trim();
                    if (TvSeriesScraper.isSpecialEpisode(candName) != origSpecial) continue;
                    if (TvSeriesScraper.extractEpisodeNumber(candName) != origNum) continue;
                    int candSeason = TvSeriesScraper.extractSeasonNumber(candName);
                    if (origSeason > 0) {
                        // Explicit season on bookmark (e.g. S02E01 / 第二季 第1集):
                        // require the SAME explicit season so S02E01 NEVER silently falls back
                        // to S01E01 or an untagged episode!
                        if (candSeason != origSeason) continue;
                    } else {
                        // Unspecified season on bookmark (e.g. 第01集): never jump to Season 2+.
                        if (candSeason > 1) continue;
                    }
                    equivMatches.add(candEp);
                }
                if (equivMatches.size() == 1) {
                    freshEp = equivMatches.get(0);
                }
            }
        }
        if (freshEp == null
                && cleanEpName.isEmpty()
                && origStableId.isEmpty()
                && origEpIdx >= 0
                && origEpIdx < freshLine.episodes.size()) {
            freshEp = freshLine.episodes.get(origEpIdx);
        }
        return new FreshOriginalTarget(freshLine, freshEp);
    }

    static String extractStableEpisodeId(Cms.Episode ep) {
        if (ep == null || ep.media == null) return "";
        String[] keys = {"episode_id", "episodeId", "file_id", "fileId", "fid", "share_file_id"};
        for (String key : keys) {
            String val = Cms.optSafeString(ep.media, key, "").trim();
            if (!val.isEmpty()) return key + ":" + val;
        }
        return "";
    }

    static String normalizeLineIdentity(String name) {
        if (name == null) return "";
        return name.trim().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private static Cms.Episode findMatchingEpisode(
            Cms.Line targetLine, Cms.Line fromLine, Cms.Episode ep) {
        return TvSeriesScraper.findMatchingEpisodeAcrossLines("", targetLine, fromLine, ep, null);
    }

    static DanmuOwnership.RequestContext beginDanmuContext(
            MainActivity a,
            Cms.Site s,
            Cms.Video v,
            Cms.Line line,
            Cms.Episode ep,
            boolean isSwitch) {
        String siteKey = s != null && s.key != null ? s.key : "";
        String vid = v != null && v.id != null ? v.id : "";
        String lineName = line != null && line.name != null ? line.name : "";
        String epName = ep != null && ep.name != null ? ep.name : "";
        String epUrl = ep != null && ep.url != null ? ep.url : "";
        int epIdx = (line != null && ep != null) ? line.episodes.indexOf(ep) : -1;
        DanmuOwnership.RequestContext ctx =
                DanmuOwnership.GLOBAL.beginResolve(
                        siteKey, vid, lineName, epName, epUrl, epIdx, isSwitch);
        if (a != null) {
            a.activeDanmuContext = ctx;
        }
        return ctx;
    }

    static DanmuOwnership.RequestContext ensureDanmuContext(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        String siteKey = s != null && s.key != null ? s.key : "";
        String vid = v != null && v.id != null ? v.id : "";
        String lineName = line != null && line.name != null ? line.name : "";
        String epName = ep != null && ep.name != null ? ep.name : "";
        String epUrl = ep != null && ep.url != null ? ep.url : "";
        int epIdx = (line != null && ep != null) ? line.episodes.indexOf(ep) : -1;
        DanmuOwnership.RequestContext ctx =
                DanmuOwnership.GLOBAL.ensureActiveContext(
                        siteKey, vid, lineName, epName, epUrl, epIdx);
        if (a != null) {
            a.activeDanmuContext = ctx;
        }
        return ctx;
    }

    static void resolvePlayer(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        resolvePlayer(a, s, v, line, ep, false);
    }

    private static void resolvePlayer(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep, boolean quiet) {
        cancelInFlightPlaybackResolve(a);
        a.quietResolveGeneration = quiet ? a.generation : -1;
        a.playbackResolveSerial++;
        a.playRequestSequencer.next(TvPlayRequestSequencer.targetKeyFor(s, v, line, ep));
        MediaOptions.copyRecoveryState(null, ep);
        resolveWithinPlayRequest(a, s, v, line, ep);
    }

    private static void resolveWithinPlayRequest(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        final long playReqSeq =
                a.playRequestSequencer.next(TvPlayRequestSequencer.targetKeyFor(s, v, line, ep));
        clearMismatchedHistoryMigration(a, s, v);
        if (a.miniMode) {
            a.changingMiniEpisode = true;
            showEpisodeDetails(a, s, v);
        }
        boolean switchingExisting =
                a.activeDanmuContext != null
                        || (a.activeEpisode != null && a.activeEpisode != ep)
                        || (a.activeLine != null && a.activeLine != line);
        final DanmuOwnership.RequestContext resolveDanmuCtx =
                beginDanmuContext(a, s, v, line, ep, switchingExisting);
        a.activeLine = line;
        a.activeEpisode = ep;
        if (a.resumeAt == 0) {
            TvCrossSourceHistoryMerger.EpisodeResumeMatch savedMatch =
                    lookupSavedBookmarkResult(a, s, v, line, ep);
            if (savedMatch != null && savedMatch.resumePositionMs > 0) {
                a.resumeAt = savedMatch.resumePositionMs;
            }
        }
        if (!a.privateMode
                && isSeamlessEpisodeSwitchEnabled(a)
                && a.nextEpisodePreloader != null
                && ep != null) {
            String epKey = TvNextEpisodePreloader.episodeKey(a.engineEpoch, s, v, line, ep);
            TvNextEpisodePreloader.PrefetchedEpisode prefetched =
                    a.nextEpisodePreloader.consumeIfFresh(epKey);
            String rewrittenPrefetched =
                    prefetched != null ? LocalProxy.rewrite(prefetched.playUrl) : "";
            if (prefetched != null
                    && isPlayableSeamlessTargetUrl(rewrittenPrefetched)
                    && !isUnreachableExternalLoopbackUrl(rewrittenPrefetched)) {
                Cms.Episode fastEp = new Cms.Episode();
                fastEp.name = ep.name;
                fastEp.url = prefetched.playUrl;
                fastEp.headers.putAll(ep.headers);
                fastEp.headers.putAll(prefetched.headers);
                try {
                    fastEp.media = new JSONObject(prefetched.mediaJson);
                } catch (Exception ignored) {
                    fastEp.media = new JSONObject();
                }
                MediaOptions.copyRecoveryState(ep, fastEp);
                openPlayer(a, s, v, fastEp);
                return;
            }
        }
        final Cms.Site effectivePrimarySite =
                (line != null && line.playbackSite != null) ? line.playbackSite : s;
        if (effectivePrimarySite.supported()) {
            String rewrittenEpUrl = LocalProxy.rewrite(ep.url);
            String cleanPath =
                    rewrittenEpUrl == null
                            ? ""
                            : rewrittenEpUrl.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            boolean looksLikeWebPage =
                    cleanPath.endsWith(".html")
                            || cleanPath.endsWith(".htm")
                            || cleanPath.endsWith(".shtml")
                            || cleanPath.contains("/share/")
                            || Cms.isNetdiskSharePage(rewrittenEpUrl)
                            || PanSearchSupport.isPushUrl(rewrittenEpUrl);
            if (!Cms.isNetdiskSharePage(rewrittenEpUrl)
                    && !PanSearchSupport.isPushUrl(rewrittenEpUrl)
                    && (Cms.isDirectStreamUrl(rewrittenEpUrl)
                            || (!effectivePrimarySite.requiresParser
                                    && Cms.isMedia(rewrittenEpUrl)
                                    && !looksLikeWebPage))) {
                openPlayer(a, s, v, ep);
                return;
            }
            if (!PanSearchSupport.isShareOrPushTarget(rewrittenEpUrl)) {
                if (v != null && v.lines != null) {
                    java.util.Set<String> triedLines = readTriedLineNames(ep, line);
                    for (Cms.Line sibling : v.lines) {
                        if (sibling == null
                                || sibling == line
                                || (sibling.name != null
                                        && triedLines.contains(sibling.name.trim()))) continue;
                        Cms.Episode match = findMatchingEpisode(sibling, line, ep);
                        if (match != null
                                && Cms.isDirectStreamUrl(LocalProxy.rewrite(match.url))
                                && !Cms.isNetdiskSharePage(LocalProxy.rewrite(match.url))) {
                            MediaOptions.copyRecoveryState(ep, match);
                            recordTriedLineNames(match, triedLines);
                            a.activeLine = sibling;
                            a.activeEpisode = match;
                            beginDanmuContext(a, s, v, sibling, match, true);
                            rememberEpisodeOnBackStack(a, sibling, match);
                            openPlayer(a, s, v, match);
                            return;
                        }
                    }
                }
                resolveCmsWithParser(
                        a, s, v, ep, effectivePrimarySite.playUrl, line != null ? line.name : "");
                return;
            }
        }
        if (a.playbackLoading != null) {
            cancelInFlightPlaybackResolve(a);
        }
        showPlaybackLoading(a);
        PluginDialogStyler.watch(a);
        final int serial = a.playbackResolveSerial, ticket = a.generation;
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
                                java.util.Set<String> triedSibs = readTriedLineNames(ep, line);
                                // Proactive dead-GO-proxy bypass: on 32-bit TVs where aliproxy
                                // (127.0.0.1:10078) cannot execute, GO原画 lines return local
                                // proxy URLs that immediately fail with ECONNREFUSED. Prefer the
                                // reachable same-drive non-GO sibling line up front so playback
                                // starts cleanly without flashing "播放地址已失效".
                                if (isDeadGoProxyLine(chosenLine)
                                        && v != null
                                        && v.lines != null
                                        && v.lines.size() > 1) {
                                    String deadFam = extractCloudDriveFamily(chosenLine.name);
                                    for (Cms.Line altLine :
                                            rankSiblingFallbackLines(s, chosenLine, v.lines)) {
                                        if (altLine == null
                                                || altLine == chosenLine
                                                || altLine.episodes == null
                                                || altLine.episodes.isEmpty()) {
                                            continue;
                                        }
                                        if ((altLine.name != null
                                                        && triedSibs.contains(altLine.name.trim()))
                                                || isGoProxyLineName(altLine.name)
                                                || !deadFam.equals(
                                                        extractCloudDriveFamily(altLine.name))) {
                                            continue;
                                        }
                                        Cms.Episode altEp =
                                                findMatchingEpisode(altLine, chosenLine, chosenEp);
                                        if (altEp != null
                                                && altEp.url != null
                                                && !altEp.url.trim().isEmpty()
                                                && canAutoHopToLine(
                                                        s, chosenLine, altLine, altEp)) {
                                            chosenLine = altLine;
                                            chosenEp = altEp;
                                            break;
                                        }
                                    }
                                }
                                String targetFlag = chosenLine != null ? chosenLine.name : "";
                                String targetId = chosenEp.url != null ? chosenEp.url : "";
                                if (chosenLine != null && chosenLine.playbackSite != null) {
                                    targetSite = chosenLine.playbackSite;
                                }
                                JSONObject result = null;
                                Cms.Episode resolvedCandidate = null;
                                Exception primaryError = null;
                                PlayerProbeBudget probes = new PlayerProbeBudget();
                                java.util.Set<String> visitedPushTargets =
                                        new java.util.LinkedHashSet<>();
                                probes.remember(targetSite, targetFlag, targetId);
                                try {
                                    if (PanSearchSupport.isShareOrPushTarget(targetId)) {
                                        PushPlayerAttempt pushed =
                                                resolveShareOrPushTarget(
                                                        a,
                                                        chosenEp,
                                                        preferredEpIdx,
                                                        targetId,
                                                        probes,
                                                        resolveDanmuCtx,
                                                        visitedPushTargets,
                                                        0);
                                        if (pushed != null) {
                                            targetSite = pushed.site;
                                            result = pushed.result;
                                            resolvedCandidate = pushed.episode;
                                        }
                                    }
                                    if (resolvedCandidate == null && !targetSite.supported()) {
                                        DanmuOwnership.RequestContext prevScope =
                                                DanmuOwnership.GLOBAL.bindThreadScope(
                                                        resolveDanmuCtx);
                                        try {
                                            result =
                                                    new JSONObject(
                                                            a.engine(targetSite)
                                                                    .player(targetFlag, targetId));
                                        } finally {
                                            DanmuOwnership.GLOBAL.restoreThreadScope(prevScope);
                                        }
                                        resolvedCandidate =
                                                pluginEpisode(targetSite, chosenEp, result);
                                        String postUrl =
                                                resolvedCandidate.url == null
                                                        ? ""
                                                        : resolvedCandidate.url.trim();
                                        String rawPostUrl =
                                                result != null
                                                        ? result.optString("url", "").trim()
                                                        : "";
                                        String shareCheck =
                                                !postUrl.isEmpty() ? postUrl : rawPostUrl;
                                        if (PanSearchSupport.isShareOrPushTarget(shareCheck)) {
                                            PushPlayerAttempt pushed =
                                                    resolveShareOrPushTarget(
                                                            a,
                                                            chosenEp,
                                                            preferredEpIdx,
                                                            shareCheck,
                                                            probes,
                                                            resolveDanmuCtx,
                                                            visitedPushTargets,
                                                            0);
                                            if (pushed != null) {
                                                targetSite = pushed.site;
                                                result = pushed.result;
                                                resolvedCandidate = pushed.episode;
                                            }
                                        }
                                    }
                                } catch (Throwable e) {
                                    if (targetSite.api != null
                                            && targetSite.api.startsWith(
                                                    com.pilipala.emby.EmbyLibrary.PREFIX)
                                            && e instanceof Exception) throw (Exception) e;
                                    propagateLoginRequired(e);
                                    primaryError =
                                            e instanceof Exception
                                                    ? (Exception) e
                                                    : new java.io.IOException(
                                                            "运行环境或扩展异常："
                                                                    + e.getClass().getSimpleName(),
                                                            e);
                                }

                                String primaryCandUrl =
                                        resolvedCandidate == null || resolvedCandidate.url == null
                                                ? ""
                                                : resolvedCandidate.url.trim();
                                boolean primaryPlayable =
                                        !primaryCandUrl.isEmpty()
                                                && !Cms.isNetdiskSharePage(primaryCandUrl)
                                                && !PanSearchSupport.isPushUrl(primaryCandUrl)
                                                && ((result != null
                                                                && (result.optInt("parse", 0) != 0
                                                                        || result.optInt("jx", 0)
                                                                                != 0))
                                                        || ((Cms.isMedia(primaryCandUrl)
                                                                        || primaryCandUrl
                                                                                .startsWith(
                                                                                        "magnet:?"))
                                                                && ensureReachablePlayableUrl(
                                                                        targetSite,
                                                                        resolvedCandidate)));
                                if (!primaryPlayable
                                        && s != null
                                        && !"live".equals(s.key)
                                        && v != null
                                        && v.id != null
                                        && !v.id.trim().isEmpty()
                                        && !"0".equals(v.id.trim())
                                        && !"1".equals(v.id.trim())) {
                                    // Netdisk/CMS/Spider detail URLs may carry short-lived tokens;
                                    // invalidate stale cache and do one live detail refresh first.
                                    try {
                                        String dCacheKey =
                                                a.engineEpoch
                                                        + ":"
                                                        + s.key.length()
                                                        + ":"
                                                        + s.key
                                                        + v.id.trim();
                                        a.detailCache.remove(dCacheKey);
                                        SourceController.invalidateDetailDiskCache(
                                                a, s, v.id.trim());
                                        Cms.Listing freshList =
                                                Cms.listing(a.engine(s).detail(v.id.trim()));
                                        if (!freshList.videos.isEmpty()) {
                                            Cms.Video freshVideo = freshList.videos.get(0);
                                            int curIdx =
                                                    line != null
                                                            ? line.episodes.indexOf(chosenEp)
                                                            : 0;
                                            FreshOriginalTarget freshTarget =
                                                    resolveFreshOriginalTarget(
                                                            freshVideo,
                                                            line,
                                                            chosenEp,
                                                            line != null ? line.name : "",
                                                            chosenEp != null ? chosenEp.name : "",
                                                            Math.max(0, curIdx));
                                            if (freshTarget != null
                                                    && freshTarget.line != null
                                                    && freshTarget.episode != null
                                                    && probes.remember(
                                                            s,
                                                            freshTarget.line.name,
                                                            freshTarget.episode.url)) {
                                                DanmuOwnership.RequestContext freshCtx =
                                                        beginDanmuContext(
                                                                a,
                                                                s,
                                                                freshVideo,
                                                                freshTarget.line,
                                                                freshTarget.episode,
                                                                true);
                                                DanmuOwnership.RequestContext prevFreshScope =
                                                        DanmuOwnership.GLOBAL.bindThreadScope(
                                                                freshCtx);
                                                JSONObject freshRes;
                                                try {
                                                    freshRes =
                                                            new JSONObject(
                                                                    a.engine(s)
                                                                            .player(
                                                                                    freshTarget
                                                                                            .line
                                                                                            .name,
                                                                                    freshTarget
                                                                                            .episode
                                                                                            .url));
                                                } finally {
                                                    DanmuOwnership.GLOBAL.restoreThreadScope(
                                                            prevFreshScope);
                                                }
                                                Cms.Episode freshResolved =
                                                        pluginEpisode(
                                                                s, freshTarget.episode, freshRes);
                                                String freshUrl =
                                                        freshResolved.url == null
                                                                ? ""
                                                                : freshResolved.url.trim();
                                                if (!freshUrl.isEmpty()
                                                        && ((freshRes.optInt("parse", 0) != 0
                                                                        || freshRes.optInt("jx", 0)
                                                                                != 0)
                                                                || ((Cms.isMedia(freshUrl)
                                                                                || freshUrl
                                                                                        .startsWith(
                                                                                                "magnet:?"))
                                                                        && ensureReachablePlayableUrl(
                                                                                s,
                                                                                freshResolved)))) {
                                                    result = freshRes;
                                                    resolvedCandidate = freshResolved;
                                                    chosenLine = freshTarget.line;
                                                    chosenEp = freshTarget.episode;
                                                    primaryError = null;
                                                    primaryPlayable = true;
                                                }
                                            }
                                        }
                                    } catch (Throwable ignored) {
                                        propagateLoginRequired(ignored);
                                    }
                                }
                                boolean canSearch =
                                        s != null
                                                && !"live".equals(s.key)
                                                && s.searchable
                                                && v != null
                                                && v.title != null
                                                && !v.title.trim().isEmpty();
                                if (!primaryPlayable
                                        && v != null
                                        && v.lines != null
                                        && v.lines.size() > 1) {
                                    if (chosenLine != null && chosenLine.name != null) {
                                        triedSibs.add(chosenLine.name.trim());
                                    }
                                    List<Cms.Line> rankedSibs =
                                            rankSiblingFallbackLines(s, line, v.lines);
                                    for (int tier = 0; tier < 2 && !primaryPlayable; tier++) {
                                        for (Cms.Line altLine : rankedSibs) {
                                            if (!probes.hasBackup(canSearch)) break;
                                            if (altLine == null
                                                    || altLine == line
                                                    || altLine == chosenLine
                                                    || altLine.episodes.isEmpty()) {
                                                continue;
                                            }
                                            String altName =
                                                    altLine.name == null ? "" : altLine.name.trim();
                                            if (!altName.isEmpty() && triedSibs.contains(altName)) {
                                                continue;
                                            }
                                            Cms.Episode altEp =
                                                    findMatchingEpisode(altLine, line, ep);
                                            if (altEp == null || altEp.url == null) continue;
                                            boolean allowed =
                                                    tier == 0
                                                            ? canAutoHopToLine(
                                                                    s, line, altLine, altEp)
                                                            : canAutoHopCrossDriveFallback(
                                                                    s, line, altLine, altEp);
                                            if (!allowed
                                                    || !probes.takeBackup(
                                                            s, altLine.name, altEp.url, canSearch))
                                                continue;
                                            if (!altName.isEmpty()) triedSibs.add(altName);
                                            try {
                                                DanmuOwnership.RequestContext altCtx =
                                                        beginDanmuContext(
                                                                a, s, v, altLine, altEp, true);
                                                DanmuOwnership.RequestContext prevAltScope =
                                                        DanmuOwnership.GLOBAL.bindThreadScope(
                                                                altCtx);
                                                Cms.Site altSite =
                                                        altLine.playbackSite != null
                                                                ? altLine.playbackSite
                                                                : s;
                                                JSONObject altRes;
                                                try {
                                                    altRes =
                                                            new JSONObject(
                                                                    a.engine(altSite)
                                                                            .player(
                                                                                    altLine.name,
                                                                                    altEp.url));
                                                } finally {
                                                    DanmuOwnership.GLOBAL.restoreThreadScope(
                                                            prevAltScope);
                                                }
                                                Cms.Episode altResolved =
                                                        pluginEpisode(altSite, altEp, altRes);
                                                String altUrl =
                                                        altResolved.url == null
                                                                ? ""
                                                                : altResolved.url.trim();
                                                if (!altUrl.isEmpty()
                                                        && !Cms.isNetdiskSharePage(altUrl)
                                                        && !PanSearchSupport.isPushUrl(altUrl)
                                                        && ((altRes.optInt("parse", 0) != 0
                                                                        || altRes.optInt("jx", 0)
                                                                                != 0)
                                                                || ((Cms.isMedia(altUrl)
                                                                                || altUrl
                                                                                        .startsWith(
                                                                                                "magnet:?"))
                                                                        && ensureReachablePlayableUrl(
                                                                                altSite,
                                                                                altResolved)))) {
                                                    result = altRes;
                                                    resolvedCandidate = altResolved;
                                                    chosenLine = altLine;
                                                    chosenEp = altEp;
                                                    primaryError = null;
                                                    primaryPlayable = true;
                                                    break;
                                                }
                                            } catch (Throwable ignored) {
                                                propagateLoginRequired(ignored);
                                            }
                                        }
                                    }
                                }
                                if (!primaryPlayable && canSearch) {
                                    // Same-site search rebind: when history's saved vod_id rotated
                                    // or expired on the exact same site, searching by title gets
                                    // the fresh vod_id & playable URLs without leaving the site!
                                    try {
                                        Cms.Video searchedVideo =
                                                searchFreshVideoOnSameSite(a, s, v.title, v.id);
                                        if (searchedVideo != null
                                                && searchedVideo.lines != null
                                                && !searchedVideo.lines.isEmpty()) {
                                            int curIdx =
                                                    line != null
                                                            ? Math.max(
                                                                    0,
                                                                    line.episodes.indexOf(chosenEp))
                                                            : 0;
                                            String origLName = line != null ? line.name : "";
                                            String origEName =
                                                    chosenEp != null ? chosenEp.name : "";
                                            FreshOriginalTarget sTarget =
                                                    resolveFreshOriginalTarget(
                                                            searchedVideo,
                                                            line,
                                                            chosenEp,
                                                            origLName,
                                                            origEName,
                                                            curIdx);
                                            List<Cms.Line> tryLines = new ArrayList<>();
                                            if (sTarget.line != null && sTarget.episode != null) {
                                                tryLines.add(sTarget.line);
                                            }
                                            for (Cms.Line rl :
                                                    rankSiblingFallbackLines(
                                                            s, line, searchedVideo.lines)) {
                                                if (rl != null && !tryLines.contains(rl)) {
                                                    tryLines.add(rl);
                                                }
                                            }
                                            for (Cms.Line candLine : tryLines) {
                                                if (!probes.hasBackup(false)) break;
                                                if (candLine == null
                                                        || candLine.episodes == null
                                                        || candLine.episodes.isEmpty()) {
                                                    continue;
                                                }
                                                Cms.Episode candEp =
                                                        candLine == sTarget.line
                                                                ? sTarget.episode
                                                                : findMatchingEpisode(
                                                                        candLine, line, chosenEp);
                                                if (candEp == null
                                                        || candEp.url == null
                                                        || isQrOrAuthPromptLine(candLine, candEp)
                                                        || !probes.takeBackup(
                                                                s,
                                                                candLine.name,
                                                                candEp.url,
                                                                false)) {
                                                    continue;
                                                }
                                                try {
                                                    DanmuOwnership.RequestContext sCtx =
                                                            beginDanmuContext(
                                                                    a,
                                                                    s,
                                                                    searchedVideo,
                                                                    candLine,
                                                                    candEp,
                                                                    true);
                                                    DanmuOwnership.RequestContext prevSScope =
                                                            DanmuOwnership.GLOBAL.bindThreadScope(
                                                                    sCtx);
                                                    JSONObject sRes;
                                                    try {
                                                        sRes =
                                                                new JSONObject(
                                                                        a.engine(s)
                                                                                .player(
                                                                                        candLine.name,
                                                                                        candEp.url));
                                                    } finally {
                                                        DanmuOwnership.GLOBAL.restoreThreadScope(
                                                                prevSScope);
                                                    }
                                                    Cms.Episode sResolved =
                                                            pluginEpisode(s, candEp, sRes);
                                                    String sUrl =
                                                            sResolved.url == null
                                                                    ? ""
                                                                    : sResolved.url.trim();
                                                    if (!sUrl.isEmpty()
                                                            && ((sRes.optInt("parse", 0) != 0
                                                                            || sRes.optInt("jx", 0)
                                                                                    != 0)
                                                                    || ((Cms.isMedia(sUrl)
                                                                                    || sUrl
                                                                                            .startsWith(
                                                                                                    "magnet:?"))
                                                                            && ensureReachablePlayableUrl(
                                                                                    s,
                                                                                    sResolved)))) {
                                                        if (searchedVideo.id != null
                                                                && !searchedVideo
                                                                        .id
                                                                        .trim()
                                                                        .isEmpty()) {
                                                            v.id = searchedVideo.id.trim();
                                                        }
                                                        v.lines.clear();
                                                        v.lines.addAll(searchedVideo.lines);
                                                        v.embyItemOrder.clear();
                                                        v.embyItemOrder.addAll(
                                                                searchedVideo.embyItemOrder);
                                                        result = sRes;
                                                        resolvedCandidate = sResolved;
                                                        chosenLine = candLine;
                                                        chosenEp = candEp;
                                                        primaryError = null;
                                                        primaryPlayable = true;
                                                        break;
                                                    }
                                                } catch (Throwable ignored) {
                                                    propagateLoginRequired(ignored);
                                                }
                                            }
                                        }
                                    } catch (Throwable ignored) {
                                        propagateLoginRequired(ignored);
                                    }
                                }
                                if (primaryError != null && resolvedCandidate == null) {
                                    throw primaryError;
                                }
                                if (!primaryPlayable
                                        && resolvedCandidate != null
                                        && isUnreachableExternalLoopbackUrl(
                                                resolvedCandidate.url)) {
                                    throw new java.io.IOException("此剧集的本地播放代理未响应，请重试或切换线路");
                                }
                                final JSONObject finalResult =
                                        result != null ? result : new JSONObject();
                                final Cms.Episode resolved =
                                        resolvedCandidate != null
                                                ? resolvedCandidate
                                                : MediaOptions.episode(
                                                        targetSite, chosenEp, finalResult);
                                final Cms.Line finalLine = chosenLine;
                                final Cms.Episode finalEp = chosenEp;
                                final boolean switchedLine =
                                        chosenLine != line && chosenLine != null;
                                a.ui.post(
                                        () -> {
                                            if (serial != a.playbackResolveSerial
                                                    || !a.playRequestSequencer.isCurrent(playReqSeq)
                                                    || ticket != a.generation
                                                    || a.isFinishing()) {
                                                JSONObject unused =
                                                        resolved.media.optJSONObject("embySession");
                                                if (unused != null
                                                        && s != null
                                                        && s.api != null
                                                        && s.api.startsWith(
                                                                com.pilipala.emby.EmbyLibrary
                                                                        .PREFIX))
                                                    try {
                                                        com.pilipala.emby.EmbyAccounts.open(
                                                                        a, s.api)
                                                                .track(unused)
                                                                .stop(0);
                                                    } catch (Exception ignored) {
                                                    }
                                                return;
                                            }
                                            try {
                                                MediaOptions.copyRecoveryState(ep, finalEp);
                                                recordTriedLineNames(finalEp, triedSibs);
                                                MediaOptions.copyRecoveryState(finalEp, resolved);
                                                if (switchedLine) {
                                                    a.activeLine = finalLine;
                                                    a.activeEpisode = finalEp;
                                                    a.toast("当前线路响应异常，已自动切换至 " + finalLine.name);
                                                }
                                                String url =
                                                        resolved.url == null
                                                                ? ""
                                                                : resolved.url.trim();
                                                String sourceMessage =
                                                        MediaOptions.playerMessage(finalResult);
                                                boolean netdisk =
                                                        looksLikeNetdiskLine(
                                                                s, finalLine, finalEp.url);
                                                boolean requiresLogin =
                                                        netdisk
                                                                && PlaybackFailure
                                                                        .requiresNetdiskLogin(
                                                                                sourceMessage);
                                                if (url.isEmpty()
                                                        && sourceMessage.isEmpty()
                                                        && finalEp.url != null) {
                                                    String fallbackEpUrl =
                                                            LocalProxy.rewrite(finalEp.url.trim());
                                                    if ((Cms.isMedia(fallbackEpUrl)
                                                                    && !Cms.isNetdiskSharePage(
                                                                            fallbackEpUrl))
                                                            || fallbackEpUrl.startsWith(
                                                                    "magnet:?")) {
                                                        url = fallbackEpUrl;
                                                        resolved.url = fallbackEpUrl;
                                                    }
                                                }
                                                int parseFlag = finalResult.optInt("parse", 0);
                                                int jxFlag = finalResult.optInt("jx", 0);
                                                String lineFlag =
                                                        finalLine != null && finalLine.name != null
                                                                ? finalLine.name
                                                                : "";
                                                if (ExternalParserResolver.inferMissingParserFlag(
                                                        finalResult, url, a.config, lineFlag)) {
                                                    parseFlag = 1;
                                                }
                                                if (!url.isEmpty()
                                                        && (parseFlag != 0 || jxFlag != 0)) {
                                                    String playPrefix =
                                                            finalResult
                                                                    .optString("playUrl", s.playUrl)
                                                                    .trim();
                                                    List<Cms.Parse> cfgParses =
                                                            a.config != null
                                                                            && a.config.parses
                                                                                    != null
                                                                    ? a.config.parses
                                                                    : java.util.Collections
                                                                            .<Cms.Parse>emptyList();
                                                    if (ExternalParserResolver
                                                            .shouldRouteThroughExternalParsers(
                                                                    parseFlag,
                                                                    jxFlag,
                                                                    playPrefix,
                                                                    resolved.url,
                                                                    cfgParses)) {
                                                        clearPlaybackLoading(a);
                                                        resolveCmsWithParser(
                                                                a,
                                                                s,
                                                                v,
                                                                resolved,
                                                                playPrefix,
                                                                lineFlag);
                                                        return;
                                                    }
                                                    resolveWebPage(a, s, v, resolved, playPrefix);
                                                    return;
                                                }
                                                clearPlaybackLoading(a);
                                                if (url.isEmpty()) {
                                                    a.changingMiniEpisode = false;
                                                    if (!requiresLogin
                                                            && tryHistoryCrossSourceFailover(
                                                                    a,
                                                                    s,
                                                                    v,
                                                                    a.resumeAt,
                                                                    netdisk
                                                                            ? "原网盘线路未返回播放地址"
                                                                            : "原片源未返回有效播放地址")) {
                                                        return;
                                                    }
                                                    failInPlaceSwitch(
                                                            a,
                                                            sourceMessage.isEmpty()
                                                                    ? PlaybackFailure
                                                                            .unresolvedAddress(
                                                                                    netdisk, true)
                                                                    : sourceMessage);
                                                    return;
                                                }
                                                if (!Cms.isMedia(url)
                                                        && !url.startsWith("magnet:?")) {
                                                    a.changingMiniEpisode = false;
                                                    failInPlaceSwitch(
                                                            a,
                                                            sourceMessage.isEmpty()
                                                                    ? PlaybackFailure
                                                                            .unresolvedAddress(
                                                                                    netdisk
                                                                                            || looksLikeNetdiskLine(
                                                                                                    s,
                                                                                                    finalLine,
                                                                                                    url),
                                                                                    false)
                                                                    : sourceMessage);
                                                    return;
                                                }
                                                openPlayer(a, s, v, resolved);
                                            } catch (Throwable error) {
                                                AppLog.w(
                                                        "PlaybackController",
                                                        "parse player response failed",
                                                        error);
                                                a.changingMiniEpisode = false;
                                                clearPlaybackLoading(a);
                                                failInPlaceSwitch(a, "播放信息无法读取，请重试");
                                            }
                                        });
                            } catch (Throwable error) {
                                AppLog.w("PlaybackController", "engine.player failed", error);
                                a.ui.post(
                                        () -> {
                                            if (serial != a.playbackResolveSerial
                                                    || !a.playRequestSequencer.isCurrent(playReqSeq)
                                                    || ticket != a.generation) return;
                                            a.changingMiniEpisode = false;
                                            clearPlaybackLoading(a);
                                            if (error instanceof LoginRequired) {
                                                failInPlaceSwitch(a, error.getMessage());
                                                return;
                                            }
                                            if (tryHistoryCrossSourceFailover(
                                                    a, s, v, a.resumeAt, "原片源解析失败")) {
                                                return;
                                            }
                                            failInPlaceSwitch(a, a.message(error));
                                        });
                            }
                        });
        trackPlaybackResolveRequest(a, serial, ticket, request, PLAYBACK_RESOLVE_TIMEOUT_MS);
        a.pageRequests.add(request);
    }

    static final class LoginRequired extends java.io.IOException {
        LoginRequired(String message) {
            super(message);
        }
    }

    static Cms.Episode pluginEpisode(Cms.Site site, Cms.Episode original, JSONObject response)
            throws Exception {
        Cms.Episode resolved = MediaOptions.episode(site, original, response);
        String message = MediaOptions.playerMessage(response);
        if (PlaybackFailure.requiresNetdiskLogin(message)) {
            String url = resolved.url == null ? "" : resolved.url.trim();
            boolean canResolve =
                    !url.isEmpty()
                            && (response.optInt("parse", 0) != 0
                                    || response.optInt("jx", 0) != 0
                                    || MediaOptions.looksLikePlayableUrl(url)
                                    || url.regionMatches(true, 0, "webview://", 0, 10));
            if (!canResolve) throw new LoginRequired(message);
        }
        return resolved;
    }

    private static void propagateLoginRequired(Throwable error) throws LoginRequired {
        if (error instanceof LoginRequired) throw (LoginRequired) error;
        if (PlaybackFailure.requiresNetdiskLogin(error.getMessage())) {
            throw new LoginRequired(error.getMessage());
        }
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

    static void resolveCmsWithParser(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode ep, String preferredPrefix) {
        resolveCmsWithParser(
                a,
                s,
                v,
                ep,
                preferredPrefix,
                a != null && a.activeLine != null ? a.activeLine.name : "");
    }

    static void resolveCmsWithParser(
            MainActivity a,
            Cms.Site s,
            Cms.Video v,
            Cms.Episode ep,
            String preferredPrefix,
            String lineFlag) {
        if (a.playbackLoading != null) {
            cancelInFlightPlaybackResolve(a);
        }
        showPlaybackLoading(a);
        PluginDialogStyler.watch(a);
        final int serial = a.playbackResolveSerial, ticket = a.generation;
        final long playReqSeq = a.playRequestSequencer.current();
        final List<Cms.Parse> parsesSnap =
                a.config != null && a.config.parses != null
                        ? new java.util.ArrayList<>(a.config.parses)
                        : java.util.Collections.<Cms.Parse>emptyList();
        Future<?> request =
                RequestScope.submit(
                        PLAYER_RESOLVE,
                        () -> {
                            ExternalParserResolver.ResolutionOutcome outcome =
                                    ExternalParserResolver.executeParserChain(
                                            ep.url,
                                            lineFlag,
                                            preferredPrefix,
                                            parsesSnap,
                                            s != null ? s.headers : null,
                                            s != null ? s.name : "",
                                            Cms::fetch,
                                            PlaybackController::extractEmbeddedStreamUrl);
                            a.ui.post(
                                    () -> {
                                        if (serial != a.playbackResolveSerial
                                                || (playReqSeq > 0L
                                                        && !a.playRequestSequencer.isCurrent(
                                                                playReqSeq))
                                                || ticket != a.generation
                                                || a.isFinishing()) return;
                                        switch (outcome.kind) {
                                            case ExternalParserResolver.ResolutionOutcome
                                                    .KIND_DIRECT_EMBEDDED:
                                            case ExternalParserResolver.ResolutionOutcome
                                                    .KIND_DIRECT_URL:
                                                {
                                                    Cms.Episode directEp = new Cms.Episode();
                                                    directEp.name = ep.name;
                                                    directEp.url = outcome.url;
                                                    if (ep.media != null && ep.media.length() > 0) {
                                                        try {
                                                            directEp.media =
                                                                    new JSONObject(
                                                                            ep.media.toString());
                                                        } catch (Exception ignored) {
                                                        }
                                                    }
                                                    MediaOptions.copyRecoveryState(ep, directEp);
                                                    if (s != null) {
                                                        directEp.headers.putAll(
                                                                Cms.inheritedHeaders(
                                                                        s.api,
                                                                        outcome.url,
                                                                        s.headers));
                                                    }
                                                    Cms.mergeHeaders(
                                                            directEp.headers, outcome.headers);
                                                    clearPlaybackLoading(a);
                                                    openPlayer(a, s, v, directEp);
                                                    return;
                                                }
                                            case ExternalParserResolver.ResolutionOutcome
                                                    .KIND_JSON_PARSER:
                                                {
                                                    try {
                                                        Cms.Episode resolved =
                                                                MediaOptions.episode(
                                                                        s, ep, outcome.rawJson);
                                                        MediaOptions.copyRecoveryState(
                                                                ep, resolved);
                                                        Cms.mergeHeaders(
                                                                resolved.headers, outcome.headers);
                                                        clearPlaybackLoading(a);
                                                        openPlayer(a, s, v, resolved);
                                                        return;
                                                    } catch (Exception ignored) {
                                                    }
                                                    break;
                                                }
                                            case ExternalParserResolver.ResolutionOutcome
                                                    .KIND_WEB_PARSER:
                                                {
                                                    Cms.Episode webEp = new Cms.Episode();
                                                    webEp.name = ep.name;
                                                    webEp.url = outcome.url;
                                                    webEp.headers.putAll(ep.headers);
                                                    Cms.mergeHeaders(
                                                            webEp.headers, outcome.headers);
                                                    MediaOptions.copyRecoveryState(ep, webEp);
                                                    resolveWebPage(
                                                            a, s, v, webEp, outcome.webPrefix);
                                                    return;
                                                }
                                            case ExternalParserResolver.ResolutionOutcome
                                                    .KIND_WEB_SNIFF:
                                                {
                                                    Cms.Episode sniffEp = new Cms.Episode();
                                                    sniffEp.name = ep.name;
                                                    sniffEp.url = outcome.url;
                                                    sniffEp.headers.putAll(ep.headers);
                                                    Cms.mergeHeaders(
                                                            sniffEp.headers, outcome.headers);
                                                    MediaOptions.copyRecoveryState(ep, sniffEp);
                                                    resolveWebPage(a, s, v, sniffEp, "");
                                                    return;
                                                }
                                            default:
                                                break;
                                        }
                                        a.changingMiniEpisode = false;
                                        clearPlaybackLoading(a);
                                        failInPlaceSwitch(
                                                a,
                                                outcome.error.isEmpty()
                                                        ? "此剧集需要外部解析，未找到可用解析接口"
                                                        : outcome.error);
                                    });
                        });
        trackPlaybackResolveRequest(a, serial, ticket, request, PLAYBACK_RESOLVE_TIMEOUT_MS);
        a.pageRequests.add(request);
    }

    private static final long PLAYBACK_RESOLVE_TIMEOUT_MS = 25_000L;

    static void cancelInFlightPlaybackResolve(MainActivity a) {
        if (a == null) return;
        a.stopWeb();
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
                    if (a.playbackResolveFuture == request && !request.isDone()) {
                        request.cancel(true);
                    }
                    a.changingMiniEpisode = false;
                    clearPlaybackLoading(a);
                    failInPlaceSwitch(a, "解析播放地址超时，请重试本集或切换其他线路");
                };
        a.playbackResolveWatchdog = watchdog;
        a.ui.postDelayed(watchdog, Math.max(5_000L, timeoutMs));
    }

    static void showPlaybackLoading(MainActivity a) {
        a.playbackLoadingFocus = a.getCurrentFocus();
        if (a.markerHost != null) a.markerHost.abort();
        a.playbackLoading = new PlaybackLoading(a);
        if (a.quietResolveGeneration == a.generation)
            a.playbackLoading.setVisibility(View.INVISIBLE);
        a.root.addView(a.playbackLoading, new FrameLayout.LayoutParams(-1, -1));
        if (a.playerChrome != null) a.playerChrome.update();
        if (a.playbackLoading.getVisibility() == View.VISIBLE) a.playbackLoading.requestFocus();
    }

    static void clearPlaybackLoading(MainActivity a) {
        a.playbackResolveSerial++;
        if (a.playbackResolveWatchdog != null) {
            a.ui.removeCallbacks(a.playbackResolveWatchdog);
            a.playbackResolveWatchdog = null;
        }
        a.playbackResolveFuture = null;
        if (a.playbackLoading != null) {
            if (a.playbackLoading.getParent() instanceof ViewGroup)
                ((ViewGroup) a.playbackLoading.getParent()).removeView(a.playbackLoading);
            a.playbackLoading = null;
            if (a.playerChrome != null) a.playerChrome.update();
            if (a.playbackLoadingFocus != null && UiCompat.isAttached(a.playbackLoadingFocus))
                a.playbackLoadingFocus.requestFocus();
            a.playbackLoadingFocus = null;
            if (a.playerChrome != null) a.playerChrome.update();
        }
    }

    static void openPlayer(MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode e) {
        clearMismatchedHistoryMigration(a, s, v);
        if (e.url != null) {
            e.url = e.url.trim();
            if (e.url.startsWith("//")) {
                e.url = "https:" + e.url;
            }
            if (e.url.regionMatches(true, 0, "webview://", 0, 10)) {
                e.url = e.url.substring(10).trim();
                resolveWebPage(a, s, v, e, "");
                return;
            }
            boolean needsProxy =
                    e.url.regionMatches(true, 0, "proxy://", 0, 8) || e.url.contains("/proxy");
            if (!needsProxy && e.media != null) {
                String dmUrl = e.media.optString("danmaku", "");
                if (dmUrl.regionMatches(true, 0, "proxy://", 0, 8) || dmUrl.contains("/proxy")) {
                    needsProxy = true;
                } else {
                    JSONArray dmList = e.media.optJSONArray("danmakuList");
                    if (dmList != null) {
                        for (int i = 0; i < dmList.length(); i++) {
                            String item = dmList.optString(i, "");
                            if (item.regionMatches(true, 0, "proxy://", 0, 8)
                                    || item.contains("/proxy")) {
                                needsProxy = true;
                                break;
                            }
                        }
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
            magnetPlayer(a, s, v, e);
            return;
        }
        if (!Cms.isMedia(e.url)) {
            a.preservePlayerSurfaceOnSwitch = false;
            releaseParkedKernelPlayer(a);
            clearPendingHistoryMigration(a);
            if (a.playerChrome != null) a.playerChrome.setLoading(false);
            a.notice("这条剧集需要解析或使用了特殊协议，基础版尚未支持。");
            return;
        }
        final boolean quiet = a.quietResolveGeneration == a.generation;
        a.quietResolveGeneration = -1;
        MainActivity.Screen screen =
                new MainActivity.Screen(() -> playerPage(a, s, v, e, true, quiet));
        screen.player = true;
        a.open(screen, a.current == null || !a.current.player);
    }

    static void magnetPlayer(MainActivity a, Cms.Site site, Cms.Video video, Cms.Episode episode) {
        releaseParkedKernelPlayer(a);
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
                            } catch (Throwable error) {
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
        changeEpisode(a, site, video, line, episode, position, false);
    }

    static final int SEAMLESS_TRIGGER_NATURAL_END = 0;
    static final int SEAMLESS_TRIGGER_OUTRO_SKIP = 1;
    static final int SEAMLESS_TRIGGER_MANUAL = 2;

    static boolean isSeamlessEpisodeSwitchEnabled(MainActivity a) {
        return a != null
                && a.isTvDevice()
                && (a.prefs == null || a.prefs.getBoolean(Prefs.TV_SEAMLESS_EPISODE_SWITCH, true));
    }

    private static boolean isPlayableSeamlessTargetUrl(String rewrittenUrl) {
        if (rewrittenUrl == null || rewrittenUrl.isEmpty()) return false;
        if (!Cms.isHttp(rewrittenUrl)) return false;
        if (ProxyAddress.isSourceProxy(rewrittenUrl)
                || ProxyAddress.isInProcessMediaProxy(rewrittenUrl)
                || BlurayIsoProxy.isBlurayProxyUrl(rewrittenUrl)
                || BlurayIsoProxy.isIsoTarget(rewrittenUrl, null)
                || Cms.isNetdiskSharePage(rewrittenUrl)
                || PanSearchSupport.isShareOrPushTarget(rewrittenUrl)) {
            return false;
        }
        if (TvPlaybackRetryPolicy.isLocalProxyUrl(rewrittenUrl)) {
            return TvNextEpisodePreloader.isSafeExternalLoopbackProxyUrl(rewrittenUrl);
        }
        return Cms.isDirectStreamUrl(rewrittenUrl);
    }

    private static volatile okhttp3.OkHttpClient loopbackWarmClient;

    private static okhttp3.OkHttpClient getLoopbackWarmClient() {
        okhttp3.OkHttpClient existing = loopbackWarmClient;
        if (existing != null) return existing;
        synchronized (PlaybackController.class) {
            if (loopbackWarmClient == null) {
                loopbackWarmClient =
                        new okhttp3.OkHttpClient.Builder()
                                .proxy(java.net.Proxy.NO_PROXY)
                                .connectTimeout(4_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                                .readTimeout(14_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                                .writeTimeout(4_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                                .followRedirects(false)
                                .followSslRedirects(false)
                                .build();
            }
            return loopbackWarmClient;
        }
    }

    private static boolean isNonMediaWarmContentType(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("text/html")
                || lower.startsWith("application/json")
                || lower.startsWith("text/plain")
                || lower.startsWith("application/xml")
                || lower.startsWith("text/xml");
    }

    private static boolean isSameLoopbackOrigin(String aUrl, String bUrl) {
        try {
            java.net.URI a = new java.net.URI(aUrl.trim());
            java.net.URI b = new java.net.URI(bUrl.trim());
            return "http".equalsIgnoreCase(a.getScheme())
                    && "http".equalsIgnoreCase(b.getScheme())
                    && ProxyAddress.isLoopbackHost(a.getHost())
                    && ProxyAddress.isLoopbackHost(b.getHost())
                    && a.getPort() > 0
                    && a.getPort() == b.getPort();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Pre-warms an external loopback streaming proxy (such as GoProxy serving Quark/UC netdisk
     * MKVs) with a bounded 64 KiB Range request while the current episode plays its final minute.
     * Enforces manual same-origin loopback redirect checks (blocking SSRF and cross-origin cookie
     * leaks), RequestScope-bounded callTimeout, content-type validation, and synchronous socket
     * abort on the worker thread so HTTP 200 responses never drain multi-GB streams.
     */
    private static boolean warmExternalLoopbackStream(
            String url,
            Map<String, String> headers,
            java.util.concurrent.atomic.AtomicBoolean cancelled) {
        if (url == null
                || url.isEmpty()
                || (cancelled != null && cancelled.get())
                || Thread.currentThread().isInterrupted()) {
            return false;
        }
        if (!TvNextEpisodePreloader.isSafeExternalLoopbackProxyUrl(url)
                || isUnreachableExternalLoopbackUrl(url)) {
            return false;
        }
        long startNs = System.nanoTime();
        String currentUrl = url;
        for (int hop = 0; hop <= 2; hop++) {
            if ((cancelled != null && cancelled.get()) || Thread.currentThread().isInterrupted()) {
                return false;
            }
            int callBudgetMs = RequestScope.boundedTimeoutMs(14_000, 1_500);
            if (RequestScope.remainingBudgetMs() <= 500L) return false;
            okhttp3.Request.Builder rb =
                    new okhttp3.Request.Builder().url(currentUrl).header("Range", "bytes=0-65535");
            boolean hasUa = false;
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    String k = e.getKey();
                    String v = e.getValue();
                    if (k == null
                            || v == null
                            || k.trim().isEmpty()
                            || "Range".equalsIgnoreCase(k)
                            || "Host".equalsIgnoreCase(k)
                            || "Origin".equalsIgnoreCase(k)
                            || "Connection".equalsIgnoreCase(k)) {
                        continue;
                    }
                    if ("User-Agent".equalsIgnoreCase(k)) hasUa = true;
                    try {
                        rb.header(k, v);
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
            if (!hasUa) {
                String cloudUa = TvCloudShareResolver.defaultMediaUaForUrl(currentUrl);
                rb.header("User-Agent", cloudUa.isEmpty() ? "MarcoMovie/1.0" : cloudUa);
            }
            okhttp3.Call call = getLoopbackWarmClient().newCall(rb.build());
            call.timeout().timeout(callBudgetMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            Runnable onCancel = () -> RequestScope.runAsyncCancel(call::cancel);
            RequestScope.onCancel(onCancel);
            try (okhttp3.Response resp = call.execute()) {
                int code = resp.code();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = resp.header("Location");
                    if (loc == null || loc.trim().isEmpty()) return false;
                    String nextUrl =
                            new java.net.URL(new java.net.URL(currentUrl), loc.trim()).toString();
                    if (isSameLoopbackOrigin(currentUrl, nextUrl)
                            && TvNextEpisodePreloader.isSafeExternalLoopbackProxyUrl(nextUrl)) {
                        currentUrl = nextUrl;
                        continue;
                    }
                    // Loopback proxy already resolved cloud redirect to an external media CDN;
                    // do not follow external hosts over NO_PROXY or forward cookies.
                    return Cms.isHttp(nextUrl) && !TvPlaybackRetryPolicy.isLocalProxyUrl(nextUrl);
                }
                if (code != 200 && code != 206) {
                    AppLog.i("SeamlessSwitch", "loopback_warm_reject status=" + code);
                    return false;
                }
                if (isNonMediaWarmContentType(resp.header("Content-Type"))) {
                    AppLog.i(
                            "SeamlessSwitch",
                            "loopback_warm_reject_ct " + resp.header("Content-Type"));
                    call.cancel();
                    return false;
                }
                okhttp3.ResponseBody body = resp.body();
                if (body == null) return false;
                byte[] buf = new byte[8192];
                byte[] headProbe = new byte[512];
                int headLen = 0;
                int total = 0;
                boolean eof = false;
                java.io.InputStream in = body.byteStream();
                while (total < 65536) {
                    if ((cancelled != null && cancelled.get())
                            || Thread.currentThread().isInterrupted()) {
                        call.cancel();
                        return false;
                    }
                    int n = in.read(buf, 0, Math.min(buf.length, 65536 - total));
                    if (n <= 0) {
                        eof = true;
                        break;
                    }
                    if (headLen < headProbe.length) {
                        int copy = Math.min(n, headProbe.length - headLen);
                        System.arraycopy(buf, 0, headProbe, headLen, copy);
                        headLen += copy;
                    }
                    total += n;
                }
                if (!eof) {
                    // Cancel synchronously on worker thread before try-with-resources closes resp
                    // so OkHttp never drains unexhausted multi-GB 200/206 bodies over loopback.
                    call.cancel();
                }
                if (total <= 0) return false;
                if (code == 200
                        && total < 512
                        && MediaContentProbe.classify(headProbe, headLen, null) == null) {
                    AppLog.i("SeamlessSwitch", "loopback_warm_reject_tiny200 bytes=" + total);
                    return false;
                }
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                AppLog.i(
                        "SeamlessSwitch",
                        "loopback_warm_ok status=" + code + " bytes=" + total + " ms=" + elapsedMs);
                return true;
            } catch (Throwable err) {
                AppLog.i("SeamlessSwitch", "loopback_warm_err " + err.getClass().getSimpleName());
                return false;
            } finally {
                RequestScope.offCancel(onCancel);
            }
        }
        return false;
    }

    static void changeEpisode(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Cms.Line line,
            Cms.Episode episode,
            int position,
            boolean automatic) {
        boolean seamlessOn = isSeamlessEpisodeSwitchEnabled(a);
        if (seamlessOn
                && position == 0
                && !a.miniMode
                && a.current != null
                && a.current.player
                && a.armedSeamlessNext != null
                && line == a.armedSeamlessNext.line
                && episode == a.armedSeamlessNext.nextEpisode
                && tryCommitArmedSeamlessNext(
                        a, automatic ? SEAMLESS_TRIGGER_NATURAL_END : SEAMLESS_TRIGGER_MANUAL)) {
            return;
        }
        boolean quiet =
                TvSeamlessEpisodeCoordinator.shouldSuppressHudOnEpisodeSwitch(
                        a.isTvDevice(),
                        a.miniMode,
                        a.current != null && a.current.player,
                        automatic,
                        seamlessOn);
        if (a.playerChrome != null && quiet) {
            a.playerChrome.quietStartup = true;
            showControls(a, false);
        }
        if (episode != null && episode.media != null && episode != a.activeEpisode) {
            clearTransientFallbackFlags(episode.media);
            clearBlurayIsoTransientState(episode);
        }
        if (line != null
                && a.activeLine != null
                && line != a.activeLine
                && episode != null
                && a.activeEpisode != null
                && EmbyMediaSourcePicker.isEmbyLine(line)
                && EmbyMediaSourcePicker.isEmbyLine(a.activeLine)) {
            String[] fromEmby = EmbyEngine.extractEmbyItemAndSourceId(a.activeEpisode.url);
            String[] toEmby = EmbyEngine.extractEmbyItemAndSourceId(episode.url);
            if (fromEmby != null
                    && toEmby != null
                    && !fromEmby[0].equals(toEmby[0])
                    && line.name != null
                    && !line.name.trim().isEmpty()) {
                a.toast("当前版本无此集，已自动切至 " + line.name.trim());
            }
        }
        a.changingMiniEpisode = a.miniMode;
        a.resumeAt = position;
        if (a.miniMode) {
            showEpisodeDetails(a, site, video);
        } else {
            rememberEpisodeOnBackStack(a, line, episode);
            if (a.current != null && a.current.player) {
                prepareInPlaceSwitch(a, site, video, line, episode);
            }
        }
        resolvePlayer(a, site, video, line, episode, quiet);
    }

    static void rememberEpisodeOnBackStack(MainActivity a, Cms.Line line, Cms.Episode episode) {
        if (a.back.isEmpty() || line == null || episode == null) return;
        MainActivity.Screen prev = a.back.peek();
        if (prev == null || prev.home || prev.retainedSearch != null) return;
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

    static final class ArmedSeamlessNext {
        final String token;
        final int sessionId;
        final Cms.Site site;
        final Cms.Video video;
        final Cms.Line line;
        final Cms.Episode nextEpisode;
        final Cms.Episode resolvedEpisode;
        final String wrappedPlayUrl;
        final int targetStartMs;
        final long armedAtMs;

        ArmedSeamlessNext(
                String token,
                int sessionId,
                Cms.Site site,
                Cms.Video video,
                Cms.Line line,
                Cms.Episode nextEpisode,
                Cms.Episode resolvedEpisode,
                String wrappedPlayUrl,
                int targetStartMs,
                long armedAtMs) {
            this.token = token;
            this.sessionId = sessionId;
            this.site = site;
            this.video = video;
            this.line = line;
            this.nextEpisode = nextEpisode;
            this.resolvedEpisode = resolvedEpisode;
            this.wrappedPlayUrl = wrappedPlayUrl == null ? "" : wrappedPlayUrl;
            this.targetStartMs = Math.max(0, targetStartMs);
            this.armedAtMs = armedAtMs;
        }
    }

    private static Cms.Episode currentPlayerEpisode(MainActivity a, Cms.Episode fallbackEp) {
        if (a != null && a.playbackControls != null && a.playbackControls.resolved != null) {
            return a.playbackControls.resolved;
        }
        if (a != null && a.activeEpisode != null) {
            return a.activeEpisode;
        }
        return fallbackEp;
    }

    static void clearArmedSeamlessNext(MainActivity a) {
        if (a == null) return;
        a.armedSeamlessNext = null;
        if (a.player != null) {
            try {
                a.player.clearQueuedNextMediaSource();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String wrapPrefetchedPlayUrlOnMain(
            MainActivity a, Cms.Episode ep, Map<String, String> mediaHeaders) {
        if (ep == null || ep.url == null) return "";
        String rawPlayUrl = ep.url;
        if (Cms.isHttp(ep.url)) {
            try {
                rawPlayUrl = ProxyAddress.normalizeMediaHttpUrl(Cms.normalizeHttp(ep.url));
            } catch (Exception ignored) {
                rawPlayUrl = ep.url;
            }
        }
        if (!Cms.isHttp(rawPlayUrl)) return rawPlayUrl;
        if (TvPlaybackRetryPolicy.isLocalProxyUrl(rawPlayUrl)) {
            return rawPlayUrl;
        }
        if (a == null || a.privateMode || a.localProxy == null || a.localProxy.closed) {
            return rawPlayUrl;
        }
        String declaredMime = MediaOptions.mime(ep.media);
        if (a.prefs != null
                && a.prefs.getBoolean(Prefs.HLS_PROXY_ENABLED, true)
                && HlsStreamProxy.looksLikeHls(rawPlayUrl, declaredMime)) {
            try {
                String wrapped =
                        HlsStreamProxy.register(
                                rawPlayUrl,
                                mediaHeaders,
                                a.prefs.getBoolean(Prefs.HLS_AD_STRIP, false));
                if (mediaHeaders != null && ProxyAddress.isInProcessMediaProxy(wrapped)) {
                    mediaHeaders.clear();
                }
                return wrapped;
            } catch (Throwable ignored) {
                return rawPlayUrl;
            }
        }
        int cacheMb = a.prefs == null ? 256 : a.prefs.getInt(Prefs.MEDIA_CACHE_MB, 256);
        MediaDiskCache diskCache = cacheMb > 0 ? MediaDiskCache.currentInstance() : null;
        if (diskCache != null && MediaDiskCache.isCacheableDirectUrl(rawPlayUrl, declaredMime)) {
            try {
                String wrapped = diskCache.register(rawPlayUrl, mediaHeaders);
                if (mediaHeaders != null && ProxyAddress.isInProcessMediaProxy(wrapped)) {
                    mediaHeaders.clear();
                }
                return wrapped;
            } catch (Throwable ignored) {
                return rawPlayUrl;
            }
        }
        return rawPlayUrl;
    }

    static void onVodPlaybackProgressTick(
            MainActivity a,
            Cms.Site s,
            Cms.Video v,
            Cms.Line line,
            Cms.Episode ep,
            int positionMs,
            int durationMs,
            long outroNodeMs) {
        if (a == null
                || a.isFinishing()
                || a.isDestroyed()
                || a.privateMode
                || a.miniMode
                || a.player == null
                || !a.prepared
                || s == null
                || "live".equals(s.key)
                || line == null
                || ep == null) {
            return;
        }
        if (!isSeamlessEpisodeSwitchEnabled(a)) {
            if (a.armedSeamlessNext != null) clearArmedSeamlessNext(a);
            return;
        }
        boolean repeatPlaylist = a.prefs != null && a.prefs.getInt(Prefs.REPEAT_MODE, 0) == 2;
        Cms.Episode nextEp = TvNextEpisodePreloader.findNextEpisode(line, ep, repeatPlaylist);
        if (nextEp == null) {
            if (a.armedSeamlessNext != null) clearArmedSeamlessNext(a);
            return;
        }
        String epKey = TvNextEpisodePreloader.episodeKey(a.engineEpoch, s, v, line, nextEp);
        if (a.armedSeamlessNext != null) {
            long armedAgeMs =
                    Math.max(0L, SystemClock.elapsedRealtime() - a.armedSeamlessNext.armedAtMs);
            if (TvSeamlessEpisodeCoordinator.shouldRefreshAgingPrefetch(
                    armedAgeMs, positionMs, durationMs, outroNodeMs)) {
                if (a.nextEpisodePreloader != null) {
                    a.nextEpisodePreloader.invalidateKey(epKey);
                }
                clearArmedSeamlessNext(a);
            }
        }
        if (a.nextEpisodePreloader != null) {
            TvNextEpisodePreloader.PrefetchedEpisode existing =
                    a.nextEpisodePreloader.peekIfFresh(epKey);
            if (existing != null) {
                long ageMs = Math.max(0L, System.currentTimeMillis() - existing.resolvedAtMs);
                if (TvSeamlessEpisodeCoordinator.shouldRefreshAgingPrefetch(
                        ageMs, positionMs, durationMs, outroNodeMs)) {
                    a.nextEpisodePreloader.invalidateKey(epKey);
                    clearArmedSeamlessNext(a);
                }
            }
        }
        Cms.Episode curResolved = currentPlayerEpisode(a, ep);
        String curPlayUrl = curResolved != null && curResolved.url != null ? curResolved.url : "";
        String activePlayerUri = a.player != null ? a.player.getCurrentUriString() : "";
        if (BlurayIsoProxy.isIsoTarget(curPlayUrl, curResolved)
                || BlurayIsoProxy.isBlurayProxyUrl(activePlayerUri)) {
            if (a.armedSeamlessNext != null) clearArmedSeamlessNext(a);
            return;
        }
        boolean tailOnlyTarget = TvNextEpisodePreloader.isTailOnlySeamlessTarget(line, curPlayUrl);
        boolean inTailPrefetchWindow =
                durationMs > 0
                        && TvSeamlessEpisodeCoordinator.shouldTriggerNextPrefetch(
                                positionMs, durationMs, outroNodeMs);
        boolean inTailWindow =
                TvSeamlessEpisodeCoordinator.isInTailFastWindow(
                        positionMs, durationMs, outroNodeMs);
        if ((tailOnlyTarget ? inTailPrefetchWindow : inTailWindow)
                && a.nextEpisodePreloader != null) {
            a.nextEpisodePreloader.capCooldownForTailWindow(2_000L);
        }
        boolean shouldPrefetchNow =
                tailOnlyTarget
                        ? inTailPrefetchWindow
                        : TvSeamlessEpisodeCoordinator.shouldTriggerEarlySeamlessPrefetch(
                                positionMs, durationMs, outroNodeMs, true);
        if (shouldPrefetchNow) {
            scheduleNextEpisodePrefetch(
                    a, s, v, line, ep, inTailWindow || inTailPrefetchWindow, inTailPrefetchWindow);
        }
        if (a.player instanceof MpvPlayer
                || a.player instanceof SystemPlayer
                || a.player.isDv5GlToneMapActive()
                || !a.player.canReuseExoKernel()
                || a.embyReporter != null
                || a.fnosReporter != null) {
            if (a.armedSeamlessNext != null) clearArmedSeamlessNext(a);
            return;
        }
        boolean autoNext = a.prefs == null || a.prefs.getBoolean(Prefs.AUTO_NEXT, true);
        int repeatMode = a.prefs == null ? 0 : a.prefs.getInt(Prefs.REPEAT_MODE, 0);
        boolean sleepEndsAtEp = PlaybackControls.SESSION_SLEEP_TIMER.isEndOfEpisodeMode();
        if (a.nextEpisodePreloader == null) return;
        TvNextEpisodePreloader.PrefetchedEpisode cached = a.nextEpisodePreloader.peekIfFresh(epKey);
        boolean shouldArmNow =
                tailOnlyTarget
                        ? (cached != null
                                && TvSeamlessEpisodeCoordinator.shouldArmGaplessQueue(
                                        positionMs,
                                        durationMs,
                                        outroNodeMs,
                                        autoNext,
                                        repeatMode,
                                        sleepEndsAtEp))
                        : TvSeamlessEpisodeCoordinator.shouldArmSeamlessQueueNow(
                                positionMs,
                                durationMs,
                                outroNodeMs,
                                true,
                                autoNext,
                                repeatMode,
                                sleepEndsAtEp,
                                cached != null);
        if (!shouldArmNow) {
            if (sleepEndsAtEp
                    || repeatMode == 1
                    || (!autoNext && repeatMode != 2)
                    || (tailOnlyTarget && !inTailPrefetchWindow)) {
                if (a.armedSeamlessNext != null) clearArmedSeamlessNext(a);
            }
            return;
        }

        int savedBookmarkMs = 0;
        int knownNextDurMs = 0;
        try {
            TvCrossSourceHistoryMerger.EpisodeResumeMatch savedMatch =
                    lookupSavedBookmarkResult(a, s, v, line, nextEp);
            if (savedMatch != null && savedMatch.resumePositionMs > 0) {
                savedBookmarkMs = savedMatch.resumePositionMs;
            }
            if (savedMatch != null && savedMatch.bookmark != null) {
                knownNextDurMs = Math.max(0, savedMatch.bookmark.duration);
            }
        } catch (Throwable ignored) {
        }
        // Always use series-level Intro Skip for nextEp (never Episode 1's active TvMarkerHost).
        int nextIntroMs = Math.max(0, PlaybackControls.getVideoIntro(a, s, v) * 1000);
        int targetStartMs =
                TvSeamlessEpisodeCoordinator.resolveNextStartPositionMs(
                        savedBookmarkMs, nextIntroMs, knownNextDurMs, true);
        final String token = a.playbackSessionId + ":" + epKey + ":" + cached.resolvedAtMs;
        if (a.armedSeamlessNext != null
                && a.armedSeamlessNext.sessionId == a.playbackSessionId
                && token.equals(a.armedSeamlessNext.token)) {
            if (targetStartMs != a.armedSeamlessNext.targetStartMs
                    && !a.armedSeamlessNext.wrappedPlayUrl.isEmpty()) {
                if (a.player.queueNextMediaSource(
                        token,
                        Uri.parse(a.armedSeamlessNext.wrappedPlayUrl),
                        a.armedSeamlessNext.resolvedEpisode.headers,
                        a.armedSeamlessNext.resolvedEpisode.media,
                        targetStartMs)) {
                    ArmedSeamlessNext updated =
                            new ArmedSeamlessNext(
                                    token,
                                    a.armedSeamlessNext.sessionId,
                                    s,
                                    v,
                                    line,
                                    nextEp,
                                    a.armedSeamlessNext.resolvedEpisode,
                                    a.armedSeamlessNext.wrappedPlayUrl,
                                    targetStartMs,
                                    a.armedSeamlessNext.armedAtMs);
                    a.armedSeamlessNext = updated;
                }
            }
            return;
        }
        String rewritten = LocalProxy.rewrite(cached.playUrl);
        if (!isPlayableSeamlessTargetUrl(rewritten)
                || isUnreachableExternalLoopbackUrl(rewritten)) {
            return;
        }
        Cms.Episode resolvedNext = new Cms.Episode();
        resolvedNext.name = nextEp.name;
        resolvedNext.url = rewritten;
        resolvedNext.headers.putAll(nextEp.headers);
        resolvedNext.headers.putAll(cached.headers);
        try {
            resolvedNext.media = new JSONObject(cached.mediaJson);
        } catch (Exception ignored) {
            resolvedNext.media = new JSONObject();
        }
        if (!resolvedNext.media.optString("drmScheme", "").isEmpty()
                || resolvedNext.media.optJSONObject("drm") != null
                || resolvedNext.media.has("embySession")
                || resolvedNext.media.has("fnosSession")
                || BlurayIsoProxy.isIsoTarget(resolvedNext.url, resolvedNext)) {
            return;
        }
        JSONArray nextSubs = resolvedNext.media.optJSONArray("subtitles");
        if (nextSubs != null) {
            for (int si = 0; si < nextSubs.length(); si++) {
                JSONObject sub = nextSubs.optJSONObject(si);
                if (sub != null && !sub.optString("url", "").isEmpty()) {
                    try {
                        sub.put("url", LocalProxy.rewrite(sub.optString("url")));
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        try {
            resolvedNext.media.put("_episodeName", nextEp.name == null ? "" : nextEp.name);
            resolvedNext.media.put("_lineName", line.name == null ? "" : line.name);
        } catch (Exception ignored) {
        }
        Cms.Site effectiveSite = (line.playbackSite != null) ? line.playbackSite : s;
        Map<String, String> nextHeaders =
                Cms.inheritedHeaders(effectiveSite.api, resolvedNext.url, effectiveSite.headers);
        Cms.mergeHeaders(nextHeaders, resolvedNext.headers);
        String wrappedPlayUrl = wrapPrefetchedPlayUrlOnMain(a, resolvedNext, nextHeaders);
        if (!Cms.isHttp(wrappedPlayUrl) || BlurayIsoProxy.isBlurayProxyUrl(wrappedPlayUrl)) {
            return;
        }
        final int sessionIdSnap = a.playbackSessionId;
        if (!a.player.queueNextMediaSource(
                token, Uri.parse(wrappedPlayUrl), nextHeaders, resolvedNext.media, targetStartMs)) {
            return;
        }
        final ArmedSeamlessNext armed =
                new ArmedSeamlessNext(
                        token,
                        sessionIdSnap,
                        s,
                        v,
                        line,
                        nextEp,
                        resolvedNext,
                        wrappedPlayUrl,
                        targetStartMs,
                        SystemClock.elapsedRealtime());
        a.armedSeamlessNext = armed;
        a.player.setOnQueuedMediaErrorListener(
                failedToken -> {
                    if (a.isFinishing()
                            || a.isDestroyed()
                            || a.playbackSessionId != sessionIdSnap
                            || !token.equals(failedToken)) {
                        return;
                    }
                    if (a.armedSeamlessNext != null && token.equals(a.armedSeamlessNext.token)) {
                        a.armedSeamlessNext = null;
                    }
                    if (a.nextEpisodePreloader != null) {
                        a.nextEpisodePreloader.invalidateKey(epKey);
                    }
                });
        a.player.setOnSeamlessTransitionListener(
                (queuedToken, appliedStartMs) -> {
                    if (a.isFinishing()
                            || a.isDestroyed()
                            || a.switchingPrivacy
                            || a.playbackSessionId != sessionIdSnap
                            || a.armedSeamlessNext == null
                            || !token.equals(queuedToken)
                            || !token.equals(a.armedSeamlessNext.token)) {
                        return;
                    }
                    ArmedSeamlessNext activeArmed = a.armedSeamlessNext;
                    a.armedSeamlessNext = null;
                    if (PlaybackControls.SESSION_SLEEP_TIMER.onEpisodeCompleted()) {
                        if (a.playbackControls != null) {
                            a.playbackControls.triggerSleepExpiry();
                        }
                        return;
                    }
                    finalizeSeamlessEpisodeTransition(
                            a, activeArmed, appliedStartMs, SEAMLESS_TRIGGER_NATURAL_END, -1);
                });
    }

    static boolean tryCommitArmedSeamlessNext(MainActivity a, boolean fromOutroSkip) {
        return tryCommitArmedSeamlessNext(
                a, fromOutroSkip ? SEAMLESS_TRIGGER_OUTRO_SKIP : SEAMLESS_TRIGGER_NATURAL_END);
    }

    static boolean tryCommitArmedSeamlessNext(MainActivity a, int trigger) {
        if (a == null
                || a.player == null
                || a.armedSeamlessNext == null
                || a.miniMode
                || !isSeamlessEpisodeSwitchEnabled(a)) {
            return false;
        }
        ArmedSeamlessNext armed = a.armedSeamlessNext;
        long armedAgeMs = Math.max(0L, SystemClock.elapsedRealtime() - armed.armedAtMs);
        if (armed.sessionId != a.playbackSessionId
                || armedAgeMs > TvNextEpisodePreloader.CACHE_TTL_MS) {
            clearArmedSeamlessNext(a);
            return false;
        }
        boolean repeatPlaylist = a.prefs != null && a.prefs.getInt(Prefs.REPEAT_MODE, 0) == 2;
        Cms.Episode expectedNext =
                TvNextEpisodePreloader.findNextEpisode(
                        a.activeLine, a.activeEpisode, repeatPlaylist);
        if (expectedNext != armed.nextEpisode) {
            clearArmedSeamlessNext(a);
            return false;
        }
        int prevEpisodePosMs = -1;
        if (trigger != SEAMLESS_TRIGGER_NATURAL_END) {
            try {
                prevEpisodePosMs = Math.max(0, a.player.getCurrentPosition());
            } catch (Throwable ignored) {
            }
        }
        a.armedSeamlessNext = null;
        int appliedStartMs = a.player.advanceToQueuedMediaSource(armed.token, armed.targetStartMs);
        if (appliedStartMs < 0) {
            return false;
        }
        finalizeSeamlessEpisodeTransition(a, armed, appliedStartMs, trigger, prevEpisodePosMs);
        return true;
    }

    private static void finalizeSeamlessEpisodeTransition(
            MainActivity a,
            ArmedSeamlessNext armed,
            int appliedStartMs,
            int trigger,
            int prevEpisodePosMs) {
        if (a == null || armed == null) return;
        boolean naturalEnd = trigger == SEAMLESS_TRIGGER_NATURAL_END;
        boolean automaticContinuous = trigger != SEAMLESS_TRIGGER_MANUAL;
        // Persist Episode N's finalized bookmark directly WITHOUT calling updateInMemoryBookmark(a)
        // (because a.player has already transitioned to Episode N+1's appliedStartMs!).
        String inheritedShareUrl = "";
        if (a.playingBookmark != null) {
            if (a.playingBookmark.shareUrl != null) {
                inheritedShareUrl = a.playingBookmark.shareUrl;
            }
            if (naturalEnd) {
                if (a.playingBookmark.duration > 0) {
                    a.playingBookmark.position =
                            Math.max(a.playingBookmark.position, a.playingBookmark.duration);
                } else if (a.playingBookmark.position <= 0) {
                    a.playingBookmark.position = 1000;
                }
            } else if (prevEpisodePosMs >= 0) {
                a.playingBookmark.position = prevEpisodePosMs;
            }
            a.playingBookmark.updated = System.currentTimeMillis();
            if (a.pendingHistoryMigration != null
                    && a.pendingHistoryMigration.matchesSavedBookmark(a.playingBookmark)) {
                tryCommitPendingHistoryMigration(a, naturalEnd);
            } else if (!a.privateMode
                    && a.prefs != null
                    && !a.deferPlayingBookmarkUntilMigrationCommit) {
                WatchHistory.enqueueUpsert(
                        a.historyPersistence(), cloneBookmark(a.playingBookmark));
            }
        }
        a.playRequestSequencer.next(
                TvPlayRequestSequencer.targetKeyFor(
                        armed.site, armed.video, armed.line, armed.nextEpisode));
        if (a.nextEpisodePreloader != null) {
            String epKey =
                    TvNextEpisodePreloader.episodeKey(
                            a.engineEpoch, armed.site, armed.video, armed.line, armed.nextEpisode);
            a.nextEpisodePreloader.consumeIfFresh(epKey);
        }
        a.activeLine = armed.line;
        a.activeEpisode = armed.nextEpisode;
        DanmuOwnership.RequestContext nextDanmu =
                beginDanmuContext(a, armed.site, armed.video, armed.line, armed.nextEpisode, true);
        rememberEpisodeOnBackStack(a, armed.line, armed.nextEpisode);

        Cms.Site s = armed.site;
        Cms.Video v = armed.video;
        String bookmarkId =
                v != null && v.id != null && !v.id.trim().isEmpty()
                        ? v.id.trim()
                        : (armed.nextEpisode.url != null && !armed.nextEpisode.url.trim().isEmpty()
                                ? armed.nextEpisode.url.trim()
                                : (v != null && v.title != null ? v.title.trim() : ""));
        if (!a.privateMode
                && s != null
                && s.key != null
                && !"live".equals(s.key)
                && !bookmarkId.isEmpty()) {
            WatchHistory.Entry nextBm = new WatchHistory.Entry();
            nextBm.site = s.key;
            nextBm.id = bookmarkId;
            nextBm.title = v != null ? v.title : "";
            nextBm.poster = v != null ? v.poster : "";
            nextBm.line = armed.line != null ? armed.line.name : "";
            nextBm.episode = armed.nextEpisode.name;
            nextBm.tmdbKey = TvCrossSourceHistoryMerger.resolveTmdbKey(a, s, v);
            nextBm.doubanId = TvCrossSourceHistoryMerger.resolveDoubanId(a, s, v);
            nextBm.mediaYear = v != null ? WatchHistory.sanitizeMediaYear(v.year) : "";
            nextBm.searchQuery = v != null && v.searchQuery != null ? v.searchQuery.trim() : "";
            String shareCand =
                    (v != null
                                    && v.id != null
                                    && (v.id.startsWith("push://") || v.id.contains("://")))
                            ? v.id.trim()
                            : (armed.nextEpisode.url != null
                                            && armed.nextEpisode.url.startsWith("push://")
                                    ? armed.nextEpisode.url.trim()
                                    : inheritedShareUrl);
            nextBm.shareUrl = shareCand;
            nextBm.index =
                    armed.line != null && armed.line.episodes != null
                            ? armed.line.episodes.indexOf(armed.nextEpisode)
                            : 0;
            nextBm.position = Math.max(0, appliedStartMs);
            nextBm.duration = a.player != null ? Math.max(0, a.player.getDuration()) : 0;
            nextBm.updated = System.currentTimeMillis();
            a.playingBookmark = nextBm;
            a.lastBookmarkSave = nextBm.updated;
            if (a.prefs != null && !a.deferPlayingBookmarkUntilMigrationCommit) {
                WatchHistory.enqueueUpsert(a.historyPersistence(), cloneBookmark(nextBm));
                CloudSyncDialog.scheduleAutoPush(a, false);
            }
        }

        a.prepared = true;
        a.playing = true;
        if (a.playerChrome != null) {
            a.playerChrome.switchEpisodeSeamless(armed.nextEpisode, armed.line);
            if (a.isTvDevice() && (isSeamlessEpisodeSwitchEnabled(a) || !a.controlsVisible)) {
                showControls(a, false);
            }
        }
        if (a.playStatus != null) {
            a.playStatus.setText(
                    a.isTvDevice() ? "正在播放 · 确认暂停 · 上下键显示工具条" : "正在播放 · 双击暂停 · 左右滑快进 · 上下滑调亮度音量");
        }
        if (a.playbackControls != null) {
            String nextWrappedUrl =
                    armed.wrappedPlayUrl != null && !armed.wrappedPlayUrl.isEmpty()
                            ? armed.wrappedPlayUrl
                            : null;
            a.playbackControls.setPreparedPreviewPlayUrlOnly(
                    nextWrappedUrl,
                    nextWrappedUrl != null && ProxyAddress.isInProcessMediaProxy(nextWrappedUrl)
                            ? java.util.Collections.emptyMap()
                            : null);
            a.playbackControls.onInPlaceEpisodeTransition(
                    armed.resolvedEpisode, nextDanmu, appliedStartMs, automaticContinuous);
        }
    }

    static void prepareInPlaceSwitch(MainActivity a, Cms.Line line, Cms.Episode episode) {
        prepareInPlaceSwitch(a, null, null, line, episode);
    }

    static void prepareInPlaceSwitch(
            MainActivity a,
            Cms.Site nextSite,
            Cms.Video nextVideo,
            Cms.Line line,
            Cms.Episode episode) {
        a.playbackSessionId++;
        a.playbackOutputState = null;
        clearArmedSeamlessNext(a);
        if (a.nextEpisodePreloader != null) {
            a.nextEpisodePreloader.cancelPendingOnly();
        }
        if (a.playbackControls != null) {
            a.playbackControls.onSwitchingAway();
        }
        DanmuOwnership.GLOBAL.invalidateForSwitch();
        a.activeDanmuContext = null;
        finishSeek(a, false);
        savePlaybackHistory(a, true);
        stopWeb(a);
        stopMagnet(a);
        boolean canHoldSurface =
                isSeamlessEpisodeSwitchEnabled(a)
                        && !a.miniMode
                        && a.root != null
                        && "player-surface".equals(a.root.getTag())
                        && a.root.isAttachedToWindow()
                        && a.playbackLayer != null
                        && a.playbackLayer.getParent() == a.root
                        && a.playbackLayer.getChildCount() > 0
                        && a.playbackLayer.getChildAt(0) instanceof VideoOutput
                        && ((VideoOutput) a.playbackLayer.getChildAt(0)).currentSurface() != null;
        if (isSeamlessEpisodeSwitchEnabled(a)) {
            parkOrReleaseKernelForSwitch(a, nextSite, nextVideo, canHoldSurface);
        } else {
            a.preservePlayerSurfaceOnSwitch = false;
            MoviePlayer current = a.player;
            a.player = null;
            releaseParkedKernelPlayer(a);
            if (current != null) safeReleasePlayer(current);
        }
        BlurayIsoProxy.releaseInactiveLeases(null, "");
        a.prepared = false;
        a.playing = false;
        if (a.playerChrome != null) {
            a.playerChrome.switchEpisode(episode, line);
        }
    }

    private static void parkOrReleaseKernelForSwitch(
            MainActivity a, Cms.Site nextSite, Cms.Video nextVideo, boolean keepSurfaceOnPlayer) {
        if (a == null) return;
        a.preservePlayerSurfaceOnSwitch = false;
        MoviePlayer current = a.player;
        a.player = null;
        if (current == null) {
            releaseParkedKernelPlayer(a);
            return;
        }
        String nextSiteKey = nextSite != null && nextSite.key != null ? nextSite.key : "";
        String nextVideoId = nextVideo != null && nextVideo.id != null ? nextVideo.id : "";
        TvKernelReusePolicy.SessionSpec currentSpec;
        synchronized (a) {
            currentSpec = a.reusableKernelSpec;
        }
        boolean parkable =
                !(current instanceof MpvPlayer)
                        && !(current instanceof SystemPlayer)
                        && current.canReuseExoKernel()
                        && TvKernelReusePolicy.isParkCandidate(
                                currentSpec,
                                nextSiteKey,
                                nextVideoId,
                                current.isReleased(),
                                current.hasFatalError());
        if (parkable && current.resetForKernelReuse(keepSurfaceOnPlayer)) {
            a.preservePlayerSurfaceOnSwitch = keepSurfaceOnPlayer;
            MoviePlayer previousParked;
            synchronized (a) {
                previousParked = a.reusableKernelPlayer;
                a.reusableKernelPlayer = current;
            }
            if (previousParked != null && previousParked != current) {
                safeReleasePlayer(previousParked);
            }
            return;
        }
        releaseParkedKernelPlayer(a);
        safeReleasePlayer(current);
    }

    static void detachParkedKernelSurface(MainActivity a) {
        if (a == null) return;
        MoviePlayer parked;
        synchronized (a) {
            parked = a.reusableKernelPlayer;
        }
        if (parked != null && !parked.isReleased()) {
            try {
                parked.setSurface(null);
            } catch (Throwable ignored) {
            }
        }
    }

    static void releaseParkedKernelPlayer(MainActivity a) {
        if (a == null) return;
        MoviePlayer parked;
        synchronized (a) {
            parked = a.reusableKernelPlayer;
            a.reusableKernelPlayer = null;
            a.reusableKernelSpec = null;
        }
        if (parked != null) {
            safeReleasePlayer(parked);
        }
    }

    private static MoviePlayer claimParkedKernelIfCompatible(
            MainActivity a, TvKernelReusePolicy.SessionSpec targetSpec) {
        if (a == null || targetSpec == null) return null;
        MoviePlayer parked;
        TvKernelReusePolicy.SessionSpec parkedSpec;
        synchronized (a) {
            parked = a.reusableKernelPlayer;
            parkedSpec = a.reusableKernelSpec;
            a.reusableKernelPlayer = null;
            a.reusableKernelSpec = null;
        }
        if (parked == null) return null;
        if (TvKernelReusePolicy.canReuseMedia3Kernel(
                parkedSpec, targetSpec, parked.isReleased(), parked.hasFatalError())) {
            return parked;
        }
        safeReleasePlayer(parked);
        return null;
    }

    private static TvNextEpisodePreloader ensureNextEpisodePreloader(MainActivity a) {
        if (a == null) return null;
        if (a.nextEpisodePreloader == null) {
            a.nextEpisodePreloader = new TvNextEpisodePreloader();
        }
        return a.nextEpisodePreloader;
    }

    private static boolean isLowRamForPrefetch(MainActivity a) {
        if (a == null) return true;
        try {
            return TvMemoryBudget.current(a).isSevereLowRam();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int memoryClassMbForPrefetch(MainActivity a) {
        if (a == null) return 128;
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager)
                            a.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            return am == null ? 192 : Math.max(64, am.getMemoryClass());
        } catch (Throwable ignored) {
            return 192;
        }
    }

    private static void scheduleNextEpisodePrefetch(
            final MainActivity a,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Line line,
            final Cms.Episode ep,
            final boolean tailFast,
            final boolean inTailPrefetchWindow) {
        if (a == null
                || a.isFinishing()
                || a.isDestroyed()
                || a.privateMode
                || !isSeamlessEpisodeSwitchEnabled(a)
                || s == null
                || line == null
                || ep == null) {
            return;
        }
        final boolean repeatPlaylist = a.prefs != null && a.prefs.getInt(Prefs.REPEAT_MODE, 0) == 2;
        final Cms.Episode nextEp = TvNextEpisodePreloader.findNextEpisode(line, ep, repeatPlaylist);
        final Cms.Site effectiveSite = (line.playbackSite != null) ? line.playbackSite : s;
        final Cms.Episode curResolved = currentPlayerEpisode(a, ep);
        final String curPlayUrl =
                curResolved != null && curResolved.url != null ? curResolved.url : "";
        final String activePlayerUri = a.player != null ? a.player.getCurrentUriString() : "";
        if (BlurayIsoProxy.isIsoTarget(curPlayUrl, curResolved)
                || BlurayIsoProxy.isBlurayProxyUrl(activePlayerUri)) {
            return;
        }
        final boolean tailOnlyTarget =
                TvNextEpisodePreloader.isTailOnlySeamlessTarget(line, curPlayUrl);
        if (tailOnlyTarget && !inTailPrefetchWindow) {
            return;
        }
        if (!TvNextEpisodePreloader.isEligibleForSeamlessSpiderPrefetch(
                effectiveSite, nextEp, curPlayUrl, true, inTailPrefetchWindow)) {
            return;
        }
        final TvNextEpisodePreloader preloader = ensureNextEpisodePreloader(a);
        if (preloader == null) return;
        final int capturedEpoch = a.engineEpoch;
        final TvSearchContext searchCtx =
                new TvSearchContext(a.config, a.privateMode, capturedEpoch);
        final String nextKey = TvNextEpisodePreloader.episodeKey(capturedEpoch, s, v, line, nextEp);
        final boolean lowRam = isLowRamForPrefetch(a);
        final int memClassMb = memoryClassMbForPrefetch(a);
        final int curWidth = a.playbackControls != null ? a.playbackControls.videoWidth : 0;
        final boolean is4kHint =
                TvSeamlessEpisodeCoordinator.looksLike4kHint(nextEp.name, line.name, curWidth);
        final int headByteBudget =
                TvSeamlessEpisodeCoordinator.resolvePrefetchHeadBytes(memClassMb, lowRam, is4kHint);
        final int hlsSegBudget =
                TvSeamlessEpisodeCoordinator.resolveHlsPrefetchSegments(memClassMb, lowRam);
        int savedNextBookmarkMs = 0;
        int knownNextDurMs = 0;
        try {
            TvCrossSourceHistoryMerger.EpisodeResumeMatch savedMatch =
                    lookupSavedBookmarkResult(a, s, v, line, nextEp);
            if (savedMatch != null && savedMatch.resumePositionMs > 0) {
                savedNextBookmarkMs = savedMatch.resumePositionMs;
            }
            if (savedMatch != null && savedMatch.bookmark != null) {
                knownNextDurMs = Math.max(0, savedMatch.bookmark.duration);
            }
        } catch (Throwable ignored) {
        }
        final int nextIntroMsForPrefetch =
                Math.max(0, PlaybackControls.getVideoIntro(a, s, v) * 1000);
        final int nextStartSecForPrefetch =
                TvSeamlessEpisodeCoordinator.resolveNextStartPositionMs(
                                savedNextBookmarkMs, nextIntroMsForPrefetch, knownNextDurMs, true)
                        / 1000;
        final boolean stripHlsAds =
                a.prefs != null && a.prefs.getBoolean(Prefs.HLS_AD_STRIP, false);
        final boolean hlsProxyEnabled =
                a.prefs == null || a.prefs.getBoolean(Prefs.HLS_PROXY_ENABLED, true);
        final long scheduleDelayMs =
                tailFast ? 1_500L : TvNextEpisodePreloader.STABLE_PLAYBACK_DELAY_MS;
        preloader.scheduleWithDelay(
                nextKey,
                "live".equals(s.key),
                a.privateMode,
                lowRam,
                scheduleDelayMs,
                cancelled -> {
                    if (cancelled.get()
                            || a.isFinishing()
                            || a.isDestroyed()
                            || a.privateMode
                            || !searchCtx.matches(a.config, a.privateMode, a.engineEpoch)) {
                        return null;
                    }
                    RequestScope.configureSearchBudget(tailOnlyTarget ? 22_000L : 6_000L, true);
                    long prefetchStartNs = System.nanoTime();
                    String resolvedUrl = "";
                    Map<String, String> resolvedHeaders = new java.util.LinkedHashMap<>();
                    if (nextEp.headers != null) resolvedHeaders.putAll(nextEp.headers);
                    JSONObject resolvedMedia = new JSONObject();
                    String rewrittenDirect = LocalProxy.rewrite(nextEp.url);
                    if (Cms.isDirectStreamUrl(rewrittenDirect)
                            && !ProxyAddress.isSourceProxy(rewrittenDirect)
                            && !TvPlaybackRetryPolicy.isLocalProxyUrl(rewrittenDirect)) {
                        resolvedUrl = nextEp.url;
                        if (effectiveSite.supported()) {
                            Map<String, String> inherited =
                                    Cms.inheritedHeaders(
                                            effectiveSite.api, resolvedUrl, effectiveSite.headers);
                            for (Map.Entry<String, String> h : inherited.entrySet()) {
                                if (!resolvedHeaders.containsKey(h.getKey())) {
                                    resolvedHeaders.put(h.getKey(), h.getValue());
                                }
                            }
                        }
                    } else if (HttpT4Engine.eligible(effectiveSite)) {
                        SourceEngine eng = SourceController.engine(a, effectiveSite, searchCtx);
                        if (cancelled.get() || eng == null) return null;
                        String raw = eng.playerPrefetch(line.name, nextEp.url);
                        if (cancelled.get() || raw == null || raw.trim().isEmpty()) return null;
                        Cms.Episode parsed =
                                MediaOptions.episode(effectiveSite, nextEp, new JSONObject(raw));
                        if (parsed == null || parsed.url == null || parsed.url.trim().isEmpty()) {
                            return null;
                        }
                        if (parsed.media != null
                                && (parsed.media.optInt("parse", 0) != 0
                                        || parsed.media.optInt("jx", 0) != 0)) {
                            return null;
                        }
                        ensureReachablePlayableUrl(effectiveSite, parsed);
                        resolvedUrl = parsed.url.trim();
                        if (parsed.headers != null) resolvedHeaders.putAll(parsed.headers);
                        if (parsed.media != null) resolvedMedia = parsed.media;
                    } else if ((CspEngine.eligible(effectiveSite)
                                    && !JsEngine.eligible(effectiveSite))
                            || (effectiveSite.api != null
                                    && effectiveSite.api.startsWith("catpaw://"))) {
                        // Reuse ONLY an already-initialized engine (never spin up a new spider in
                        // background) via background-priority playerPrefetch().
                        final SourceEngine existingEng;
                        synchronized (a) {
                            existingEng = a.engines.get(effectiveSite.key);
                        }
                        if (cancelled.get() || existingEng == null || existingEng.isClosed()) {
                            return null;
                        }
                        String raw = existingEng.playerPrefetch(line.name, nextEp.url);
                        if (cancelled.get() || raw == null || raw.trim().isEmpty()) return null;
                        Cms.Episode parsed =
                                MediaOptions.episode(effectiveSite, nextEp, new JSONObject(raw));
                        if (parsed == null || parsed.url == null || parsed.url.trim().isEmpty()) {
                            return null;
                        }
                        if (parsed.media != null
                                && (parsed.media.optInt("parse", 0) != 0
                                        || parsed.media.optInt("jx", 0) != 0)) {
                            return null;
                        }
                        ensureReachablePlayableUrl(effectiveSite, parsed);
                        resolvedUrl = parsed.url.trim();
                        if (parsed.headers != null) resolvedHeaders.putAll(parsed.headers);
                        if (parsed.media != null) resolvedMedia = parsed.media;
                    }
                    String normalizedRewritten = LocalProxy.rewrite(resolvedUrl);
                    if (cancelled.get()
                            || resolvedUrl.isEmpty()
                            || ProxyAddress.isSourceProxy(normalizedRewritten)
                            || !isPlayableSeamlessTargetUrl(normalizedRewritten)) {
                        return null;
                    }
                    boolean isLoopbackProxy =
                            TvPlaybackRetryPolicy.isLocalProxyUrl(normalizedRewritten);
                    String normalizedForCache =
                            Cms.isHttp(normalizedRewritten)
                                    ? ProxyAddress.normalizeMediaHttpUrl(
                                            Cms.normalizeHttp(normalizedRewritten))
                                    : normalizedRewritten;
                    String declaredMime = MediaOptions.mime(resolvedMedia);
                    if (isLoopbackProxy) {
                        Map<String, String> warmHeaders =
                                Cms.inheritedHeaders(
                                        effectiveSite.api,
                                        normalizedForCache,
                                        effectiveSite.headers);
                        Cms.mergeHeaders(warmHeaders, resolvedHeaders);
                        boolean warmed =
                                warmExternalLoopbackStream(
                                        normalizedForCache, warmHeaders, cancelled);
                        if (!warmed || cancelled.get()) {
                            return null;
                        }
                    } else {
                        if (!cancelled.get() && Cms.isHttp(normalizedForCache)) {
                            try {
                                SourceController.ensureProxy(a, a.config);
                            } catch (Throwable ignoredProxy) {
                            }
                        }
                        if (!cancelled.get()
                                && hlsProxyEnabled
                                && hlsSegBudget > 0
                                && headByteBudget > 0
                                && HlsStreamProxy.looksLikeHls(normalizedForCache, declaredMime)) {
                            Map<String, String> hlsHeaders =
                                    Cms.inheritedHeaders(
                                            effectiveSite.api,
                                            normalizedForCache,
                                            effectiveSite.headers);
                            Cms.mergeHeaders(hlsHeaders, resolvedHeaders);
                            HlsStreamProxy.prefetchHeadSegments(
                                    normalizedForCache,
                                    hlsHeaders,
                                    stripHlsAds,
                                    nextStartSecForPrefetch,
                                    hlsSegBudget,
                                    headByteBudget,
                                    cancelled);
                        } else {
                            MediaDiskCache diskCache =
                                    a.prefs != null && a.prefs.getInt(Prefs.MEDIA_CACHE_MB, 256) > 0
                                            ? MediaDiskCache.getInstance(
                                                    a.getCacheDir(),
                                                    a.prefs.getInt(Prefs.MEDIA_CACHE_MB, 256))
                                            : MediaDiskCache.currentInstance();
                            boolean diskCacheEnabled =
                                    a.prefs == null
                                            || a.prefs.getInt(Prefs.MEDIA_CACHE_MB, 256) > 0;
                            if (diskCache != null
                                    && diskCacheEnabled
                                    && headByteBudget > 0
                                    && !cancelled.get()
                                    && MediaDiskCache.isCacheableDirectUrl(
                                            normalizedForCache, declaredMime)) {
                                Map<String, String> cacheHeaders =
                                        Cms.inheritedHeaders(
                                                effectiveSite.api,
                                                normalizedForCache,
                                                effectiveSite.headers);
                                Cms.mergeHeaders(cacheHeaders, resolvedHeaders);
                                diskCache.prefetchHeadBytes(
                                        normalizedForCache,
                                        cacheHeaders,
                                        headByteBudget,
                                        cancelled);
                            }
                        }
                    }
                    if (cancelled.get()
                            || !searchCtx.matches(a.config, a.privateMode, a.engineEpoch)) {
                        return null;
                    }
                    long totalMs = (System.nanoTime() - prefetchStartNs) / 1_000_000L;
                    AppLog.i(
                            "SeamlessSwitch",
                            "prefetch_ready ep="
                                    + (nextEp.name == null ? "" : nextEp.name)
                                    + " loopback="
                                    + isLoopbackProxy
                                    + " totalMs="
                                    + totalMs);
                    return new TvNextEpisodePreloader.PrefetchedEpisode(
                            nextKey,
                            resolvedUrl,
                            resolvedHeaders,
                            resolvedMedia.toString(),
                            System.currentTimeMillis());
                });
    }

    static void showEpisodeDetails(MainActivity a, Cms.Site site, Cms.Video video) {
        releasePlayer(a);
        if (!a.isTvDevice()) {
            a.applyMobileSystemBars(false);
            a.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
            if (a.usableWidth > a.usableHeight && a.usableHeight > 0) {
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

    static void leavePlayback(MainActivity a) {
        a.playerLocked = false;
        if (a.hideLockButton != null) {
            a.ui.removeCallbacks(a.hideLockButton);
            a.hideLockButton = null;
        }
        if (!a.isTvDevice()) {
            a.applyMobileSystemBars(false);
            a.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
            if (a.usableWidth > a.usableHeight && a.usableHeight > 0) {
                int tmp = a.usableWidth;
                a.usableWidth = a.usableHeight;
                a.usableHeight = tmp;
            }
        }
        if (!a.back.isEmpty()) {
            releasePlayer(a);
            clearPendingHistoryMigration(a);
            a.current = a.back.pop();
            a.renderReturn(a.current);
            a.restore(a.current);
        } else {
            clearPendingHistoryMigration(a);
            a.onBackPressed();
        }
    }

    static void minimizePlayback(MainActivity a) {
        if (a.playbackControls == null || a.miniMode) return;
        a.playbackControls.cancelCommittedSeekPreview();
        if (a.playerLocked) {
            setPlayerLocked(a, false);
        }
        a.miniMode = true;
        VideoOutput.clearPreferredDisplayMode(a);
        if (a.playerChrome != null && a.playerChrome.startSpecBanner != null) {
            a.playerChrome.startSpecBanner.setMiniModeSuppressed(true);
        }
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
        if (a.playerChrome != null) {
            if (a.playerChrome.startSpecBanner != null) {
                a.playerChrome.startSpecBanner.setMiniModeSuppressed(false);
            }
            a.playerChrome.syncClockViews();
        }
        a.playbackLayer.post(
                () -> {
                    if (a.playbackControls != null) {
                        a.playbackControls.resize(
                                a.playbackControls.videoWidth, a.playbackControls.videoHeight);
                        if (a.isTvDevice()
                                && a.playbackControls.videoWidth > 0
                                && a.playbackControls.videoHeight > 0) {
                            float fps = a.player != null ? a.player.videoFrameRate() : 0f;
                            VideoOutput.applyPreferredDisplayModeForVideo(
                                    a,
                                    a.playbackControls.videoWidth,
                                    a.playbackControls.videoHeight,
                                    fps);
                        }
                        showControls(a, true);
                        a.playbackControls.timeline.requestFocus();
                    }
                });
    }

    static boolean useAutomaticDecoderFallback(int decoderPreference, boolean fallbackRequested) {
        return decoderPreference == 0 && fallbackRequested;
    }

    static boolean shouldUseAudioSoftwareFallback(
            int errorCode, int errorTrack, boolean alreadyAttempted, boolean isMpv) {
        return shouldUseAudioSoftwareFallback(
                errorCode, errorTrack, alreadyAttempted, isMpv, false, false, 0);
    }

    static boolean shouldUseAudioSoftwareFallback(
            int errorCode,
            int errorTrack,
            boolean alreadyAttempted,
            boolean isMpv,
            boolean stuckTimeout,
            boolean alreadyUsingFfmpegAudio,
            int currentPosMs) {
        if (isMpv || alreadyAttempted || alreadyUsingFfmpegAudio) return false;
        if (MoviePlayer.isAudioPlaybackError(errorCode, errorTrack)) return true;
        // A broken HDMI passthrough / vendor audio HAL can stall AudioTrack.getPlaybackHeadPosition
        // at 0ms until Media3 raises StuckPlayerException (1003) with TRACK_TYPE_UNKNOWN.
        return stuckTimeout && currentPosMs <= 1000;
    }

    static final class StoppedPlayback {
        final MainActivity.Screen screen;
        final Cms.Site site;
        final Cms.Video video;
        final Cms.Episode episode;
        final int position;
        final boolean playOnReturn;

        StoppedPlayback(MainActivity a, PlaybackControls controls, int position) {
            this.screen = a.current;
            this.site = controls.site;
            this.video = controls.video;
            this.episode = controls.resolved;
            this.position = position;
            this.playOnReturn = a.prepared ? a.playing : controls.playWhenPrepared;
        }
    }

    static void suspendStoppedPlayback(MainActivity a) {
        PlaybackControls controls = a.playbackControls;
        if (!a.isTvDevice()
                || a.isFinishing()
                || a.current == null
                || !a.current.player
                || controls == null
                || a.miniMode
                || a.isCast()) return;
        int position = a.isLive() ? 0 : safeCurrentPosition(a.player);
        if (position <= 0 && !a.isLive()) {
            position = a.resumeAt;
            if (position == 0 && a.playingBookmark != null) position = a.playingBookmark.position;
        }
        a.stoppedTvPlayback = new StoppedPlayback(a, controls, position);
        // Invalidate pending init/retry callbacks before surrendering the scarce hardware codec.
        releaseParkedKernelPlayer(a);
        releasePlayer(a, true);
    }

    static void restoreStoppedPlayback(MainActivity a) {
        StoppedPlayback saved = a.stoppedTvPlayback;
        if (saved == null) return;
        a.stoppedTvPlayback = null;
        if (a.current != saved.screen || a.isFinishing() || a.player != null) return;
        // Honor a timer that expired while another app owned the screen.
        boolean timerExpired =
                PlaybackControls.SESSION_SLEEP_TIMER.tick(SystemClock.elapsedRealtime());
        PlaybackControls.markSleepTimerInPlaceSwitch();
        a.resumeAt = saved.position;
        playerPage(a, saved.site, saved.video, saved.episode, saved.playOnReturn && !timerExpired);
    }

    static void playerPage(MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode ep) {
        playerPage(a, s, v, ep, true);
    }

    private static void playerPage(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Episode ep, boolean playWhenPrepared) {
        playerPage(a, s, v, ep, playWhenPrepared, false);
    }

    private static void playerPage(
            MainActivity a,
            Cms.Site s,
            Cms.Video v,
            Cms.Episode ep,
            boolean playWhenPrepared,
            boolean quiet) {
        ep.url = LocalProxy.rewrite(ep.url);
        final DanmuOwnership.RequestContext pageDanmuCtx =
                ensureDanmuContext(
                        a, s, v, a.activeLine, a.activeEpisode != null ? a.activeEpisode : ep);
        try {
            String dm = ep.media.optString("danmaku");
            if (dm != null && !dm.isEmpty()) {
                ep.media.put("danmaku", LocalProxy.rewrite(dm));
            } else {
                String recentDm = CspEngine.consumeRecentPluginDanmaku(pageDanmuCtx, 120000L);
                if (!recentDm.isEmpty()) {
                    ep.media.put("danmaku", LocalProxy.rewrite(recentDm));
                    ep.media.put("_danmakuSource", "plugin");
                }
            }
            JSONArray dmList = ep.media.optJSONArray("danmakuList");
            if (dmList != null) {
                for (int i = 0; i < dmList.length(); i++) {
                    String item = dmList.optString(i, "");
                    if (!item.isEmpty()) dmList.put(i, LocalProxy.rewrite(item));
                }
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
        com.pilipala.emby.EmbyLibrary.Reporter retained = a.embyReporter;
        if (retained != null && retained.matches(embySession)) a.embyReporter = null;
        else retained = null;
        JSONObject fnosSession = ep.media.optJSONObject("fnosSession");
        FnosEngine.Reporter retainedFnos = a.fnosReporter;
        if (retainedFnos != null && retainedFnos.matches(fnosSession)) a.fnosReporter = null;
        else retainedFnos = null;
        releasePlayer(a, true);
        a.activeDanmuContext = pageDanmuCtx;
        CrashReportStore.notePlayerOpeningStage(a, "ENTER_PAGE");
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager)
                            a.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            int trimMode =
                    am == null
                            ? PRE_PLAYBACK_TRIM_NONE
                            : prePlaybackCacheTrimMode(
                                    android.os.Build.VERSION.SDK_INT >= 19 && am.isLowRamDevice(),
                                    am.getMemoryClass());
            String activeLogoUri =
                    (s != null && !"live".equals(s.key) && v != null)
                            ? ImmersivePoster.peekResolvedLogoUrl(a, s.key, v)
                            : "";
            android.graphics.Bitmap activeLogoBitmap =
                    !activeLogoUri.isEmpty()
                            ? TvClearLogoResolver.peekCachedLogoBitmap(activeLogoUri)
                            : null;
            if (trimMode == PRE_PLAYBACK_TRIM_FULL) {
                a.images.evictAll();
                ImageLoader.clearWallpaperCache();
                ImmersivePoster.trimMemory(
                        android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW);
                if (activeLogoBitmap != null && !activeLogoBitmap.isRecycled()) {
                    TvClearLogoResolver.rememberCachedLogoBitmap(activeLogoUri, activeLogoBitmap);
                }
                GlobalSearchScreen.trimMemory(
                        android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
                TvOnlineSuggest.clearCache();
                TvMediaBadgePacks.clearCache();
                TvIosFrostedGlassDrawable.trimMemory(
                        android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW);
                SourcePicker.clearCachedShellIfHidden(a);
                if (a.retainedHistoryRoot != a.root) {
                    a.detachRetainedHistoryRoot();
                }
                String activeSiteKey =
                        a.prefs == null ? "" : a.prefs.getString(Prefs.SELECTED_SITE, "");
                MainActivity.trimNonActiveHomeSnapshots(a.homeData, activeSiteKey);
                for (MainActivity.Screen bs : a.back) {
                    if (bs == null) continue;
                    if (bs.retainedHome != null && bs.retainedHome.retainedRoot != a.root) {
                        bs.retainedHome.trimOccludedCaches(
                                android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
                    }
                    if (bs.retainedSearch != null && bs.retainedSearch.retainedRoot != a.root) {
                        bs.retainedSearch.trimOccludedMemory(
                                android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
                    }
                }
            } else if (trimMode == PRE_PLAYBACK_TRIM_SOFT) {
                UiCompat.trimCache(a.images, a.images.maxSize() / 2);
                ImmersivePoster.trimMemory(
                        android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
                if (activeLogoBitmap != null && !activeLogoBitmap.isRecycled()) {
                    TvClearLogoResolver.rememberCachedLogoBitmap(activeLogoUri, activeLogoBitmap);
                }
            }
        } catch (Throwable ignored) {
        }
        a.embyReporter = retained;
        a.fnosReporter = retainedFnos;
        a.playingBookmark = null;
        a.deferPlayingBookmarkUntilMigrationCommit = false;
        if (s != null
                && s.api != null
                && s.api.startsWith(com.pilipala.emby.EmbyLibrary.PREFIX)
                && embySession != null) {
            try {
                if (a.embyReporter == null)
                    a.embyReporter =
                            com.pilipala.emby.EmbyAccounts.open(a, s.api).track(embySession);
            } catch (Exception ignored) {
                // Check-in setup must not prevent an already resolved video from playing.
            }
        }
        if (s != null && s.api != null && FnosAccounts.isFnosApi(s.api) && fnosSession != null) {
            try {
                if (a.fnosReporter == null) {
                    a.fnosReporter = FnosEngine.Reporter.fromSession(fnosSession);
                }
            } catch (Exception ignored) {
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
        clearMismatchedHistoryMigration(a, s, v);
        if (!a.privateMode
                && s.key != null
                && !s.key.equals("live")
                && !bookmarkId.isEmpty()
                && a.activeLine != null
                && a.activeEpisode != null) {
            TvCrossSourceHistoryMerger.EpisodeResumeMatch savedMatch =
                    lookupSavedBookmarkResult(a, s, v, a.activeLine, a.activeEpisode);
            WatchHistory.Entry saved = savedMatch != null ? savedMatch.bookmark : null;
            if (saved != null
                    && savedMatch != null
                    && !savedMatch.fromCrossSource
                    && saved.site != null
                    && !s.key.equals(saved.site)
                    && a.pendingHistoryMigration == null) {
                a.pendingHistoryMigration =
                        new WatchHistory.PendingMigration(saved.key(), s.key, bookmarkId);
            }
            int fnosResumeMs = ep.media != null ? ep.media.optInt("fnosResumeMs", 0) : 0;
            int initialResume =
                    a.resumeAt > 0
                            ? a.resumeAt
                            : (a.resumeAt < 0
                                    ? 0
                                    : (savedMatch != null && savedMatch.resumePositionMs > 0
                                            ? savedMatch.resumePositionMs
                                            : Math.max(0, fnosResumeMs)));
            if (a.resumeAt == 0
                    && initialResume > 0
                    && fnosResumeMs > 0
                    && (savedMatch == null || savedMatch.resumePositionMs <= 0)) {
                a.resumeAt = initialResume;
            }
            String resolvedTmdb = TvCrossSourceHistoryMerger.resolveTmdbKey(a, s, v);
            if (resolvedTmdb.isEmpty() && saved != null) {
                resolvedTmdb = WatchHistory.sanitizeTmdbKey(saved.tmdbKey);
            }
            String resolvedDouban = TvCrossSourceHistoryMerger.resolveDoubanId(a, s, v);
            if (resolvedDouban.isEmpty() && saved != null) {
                resolvedDouban = WatchHistory.sanitizeDoubanId(saved.doubanId);
            }
            String resolvedYear = WatchHistory.sanitizeMediaYear(v.year);
            if (resolvedYear.isEmpty() && saved != null) {
                resolvedYear = WatchHistory.sanitizeMediaYear(saved.mediaYear);
            }
            a.playingBookmark = new WatchHistory.Entry();
            a.playingBookmark.site = s.key;
            a.playingBookmark.id = bookmarkId;
            a.playingBookmark.title = v.title;
            a.playingBookmark.poster = v.poster;
            a.playingBookmark.line = a.activeLine.name;
            a.playingBookmark.episode = a.activeEpisode.name;
            a.playingBookmark.tmdbKey = resolvedTmdb;
            a.playingBookmark.doubanId = resolvedDouban;
            a.playingBookmark.mediaYear = resolvedYear;
            String sq = v.searchQuery == null ? "" : v.searchQuery.trim();
            if (sq.isEmpty() && saved != null && saved.searchQuery != null) {
                sq = saved.searchQuery.trim();
            }
            a.playingBookmark.searchQuery = sq;
            String shareCand =
                    (v.id != null && (v.id.startsWith("push://") || v.id.contains("://")))
                            ? v.id.trim()
                            : (a.activeEpisode != null
                                            && a.activeEpisode.url != null
                                            && a.activeEpisode.url.startsWith("push://")
                                    ? a.activeEpisode.url.trim()
                                    : "");
            a.playingBookmark.shareUrl = shareCand;
            a.playingBookmark.index = a.activeLine.episodes.indexOf(a.activeEpisode);
            a.playingBookmark.position = Math.max(0, initialResume);
            a.playingBookmark.duration = saved != null ? Math.max(0, saved.duration) : 0;
            a.playingBookmark.updated = System.currentTimeMillis();
            a.lastBookmarkSave = a.playingBookmark.updated;
            final WatchHistory.Entry snapshot = cloneBookmark(a.playingBookmark);
            boolean deferForMigration =
                    a.pendingHistoryMigration != null
                            && a.pendingHistoryMigration.matchesTarget(s.key, bookmarkId);
            a.deferPlayingBookmarkUntilMigrationCommit = deferForMigration;
            if (a.prefs != null && snapshot != null && !deferForMigration) {
                WatchHistory.enqueueUpsert(a.historyPersistence(), snapshot);
                CloudSyncDialog.scheduleAutoPush(a, false);
            }
        }
        a.generation++;
        final int ticket = a.generation;
        final int sessionId = ++a.playbackSessionId;
        a.blackScreenRecoveryCount = ep.media.optInt("_blackScreenRecoveryCount", 0);
        a.playbackOutputState = null;
        if (!a.isTvDevice()) {
            a.applyMobileSystemBars(true);
            if (!keepLocked) {
                a.setRequestedOrientation(
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            } else if (android.os.Build.VERSION.SDK_INT >= 18) {
                a.setRequestedOrientation(
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED);
            }
        }
        a.scroll = null;
        final int decoderPreference = a.prefs.getInt(Prefs.DECODER_MODE, 0);
        final boolean autoMpvSelected =
                shouldSelectAutoMpv(
                        ep.media.optBoolean("_systemFallback"),
                        ep.media.optBoolean("_mpvFallback"),
                        ep.media.optBoolean("_dvMpvFallback"),
                        ep.media.optBoolean("_autoMpvFallback"),
                        MpvPlayer::isAvailable);
        final boolean explicitMpvSelected =
                !autoMpvSelected
                        && a.prefs.getInt(Prefs.PLAYER_ENGINE, 0) == 3
                        && !ep.media.optBoolean("_mpvFallback")
                        && !ep.media.optBoolean("_systemFallback")
                        && MpvPlayer.isAvailable();
        final boolean mpvSelected = autoMpvSelected || explicitMpvSelected;
        final boolean useDecoderFallback =
                !mpvSelected
                        && useAutomaticDecoderFallback(
                                decoderPreference, ep.media.optBoolean("_softwareFallback"));
        final boolean useAudioSoftwareFallback =
                !mpvSelected && ep.media.optBoolean("_audioSoftwareFallback");
        boolean softwareVideoActive =
                !mpvSelected
                        && (decoderPreference == 2
                                || (useDecoderFallback
                                        && ep.media.optInt("_fallbackMode", 2) == 2));
        boolean useCompatibleOutput =
                (!mpvSelected
                                && (a.prefs.getInt(Prefs.VIDEO_OUTPUT, 0) == 1
                                        || softwareVideoActive))
                        || ep.media.optBoolean("_videoOutputFallback");
        final boolean reuseLiveSurfaceHierarchy =
                a.preservePlayerSurfaceOnSwitch
                        && !mpvSelected
                        && !"live".equals(s.key)
                        && a.root != null
                        && "player-surface".equals(a.root.getTag())
                        && a.root.isAttachedToWindow()
                        && a.playbackLayer != null
                        && a.playbackLayer.getParent() == a.root
                        && a.playbackLayer.getChildCount() > 0
                        && a.playbackLayer.getChildAt(0) instanceof VideoOutput
                        && ((VideoOutput) a.playbackLayer.getChildAt(0)).supportsPicture()
                                == useCompatibleOutput
                        && ((VideoOutput) a.playbackLayer.getChildAt(0)).currentSurface() != null;
        a.preservePlayerSurfaceOnSwitch = false;
        final VideoOutput surface;
        if (reuseLiveSurfaceHierarchy) {
            clearPlaybackLoading(a);
            if (a.playerRootLayoutListener != null) {
                a.root.removeOnLayoutChangeListener(a.playerRootLayoutListener);
                a.playerRootLayoutListener = null;
            }
            surface = (VideoOutput) a.playbackLayer.getChildAt(0);
            surface.setHdrContent(false);
            VideoOutput.setWindowHdrMode(a, false);
            for (int ci = a.playbackLayer.getChildCount() - 1; ci >= 1; ci--) {
                a.playbackLayer.removeViewAt(ci);
            }
            for (int ri = a.root.getChildCount() - 1; ri >= 0; ri--) {
                if (a.root.getChildAt(ri) != a.playbackLayer) {
                    a.root.removeViewAt(ri);
                }
            }
            a.playbackLayer.setKeepScreenOn(true);
            surface.setLayoutParams(new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        } else {
            detachParkedKernelSurface(a);
            a.root = new FrameLayout(a);
            // Disable Android API 26+ defaultFocusHighlight and attach an explicit state_focused
            // pure-black background so a.root.requestFocus() when hiding TV controls never paints a
            // full-screen translucent gray highlight over letterbox bars or the video SurfaceView.
            UiCompat.setBackground(a.root, UiCompat.createFocusSafeColorBackground(Color.BLACK));
            UiCompat.setDefaultFocusHighlightEnabled(a.root, false);
            a.root.setFocusable(true);
            a.root.setFocusableInTouchMode(true);
            a.root.setTag("player-surface");
            surface = new VideoOutput(a, useCompatibleOutput);
            VideoOutput.setWindowHdrMode(a, false);
            a.playbackLayer = new FrameLayout(a);
            a.playbackLayer.setKeepScreenOn(true);
            UiCompat.setDefaultFocusHighlightEnabled(a.playbackLayer, false);
            a.playbackLayer.setTag("playback-layer");
            a.root.addView(a.playbackLayer, new FrameLayout.LayoutParams(-1, -1));
            a.playbackLayer.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        }
        a.playerChrome =
                new PlayerChrome(
                        a,
                        v,
                        ep,
                        "live".equals(s.key) && !ep.media.optBoolean("catchupReplay", false),
                        s.key,
                        quiet);
        if (!a.isTvDevice()) {
            final PlayerChrome chrome = a.playerChrome;
            a.root.setOnApplyWindowInsetsListener(
                    (view, insets) -> {
                        int left = insets.getSystemWindowInsetLeft();
                        int top = insets.getSystemWindowInsetTop();
                        int right = insets.getSystemWindowInsetRight();
                        int bottom = insets.getSystemWindowInsetBottom();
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
                            right = Math.max(right, cutout.getSafeInsetRight());
                            bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                        }
                        chrome.safeInsets(left, top, right, bottom);
                        return insets;
                    });
            a.root.requestApplyInsets();
        }
        a.playbackControls =
                new PlaybackControls(
                        a, a.playerChrome.dock, a.playerChrome.progress, surface, s, v, ep);
        if (!a.isTvDevice()) {
            TouchPlayerGesture.attach(a, surface);
        } else {
            a.playerChrome.enableTvTouch(a.playbackLayer);
        }
        final PlaybackControls controls = a.playbackControls;
        controls.playWhenPrepared = playWhenPrepared;
        final View.OnLayoutChangeListener rootLayoutListener =
                (view, l, t, r, b, ol, ot, or, ob) -> {
                    if (ticket != a.generation || a.isFinishing()) return;
                    int w = r - l, h = b - t;
                    if (w > 0 && h > 0) {
                        if (w != a.usableWidth || h != a.usableHeight) {
                            a.usableWidth = w;
                            a.usableHeight = h;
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
                };
        if (a.playerRootLayoutListener != null) {
            a.root.removeOnLayoutChangeListener(a.playerRootLayoutListener);
        }
        a.playerRootLayoutListener = rootLayoutListener;
        a.root.addOnLayoutChangeListener(rootLayoutListener);
        if (!reuseLiveSurfaceHierarchy) {
            a.presentRoot(a.root, false);
        }
        final boolean tvLiveOsd =
                a.isTvDevice()
                        && a.liveSession != null
                        && "live".equals(s.key)
                        && ep.media.optBoolean("live");
        if (tvLiveOsd && TvLiveChannelDrawer.isShowing()) a.playbackControls.dialogOpen = true;
        LiveController.attachLiveOsd(a, tvLiveOsd);
        final TvLiveWatchdog liveWatchdog =
                tvLiveOsd ? new TvLiveWatchdog(a, ticket, sessionId, s, v, ep) : null;
        if (liveWatchdog != null) {
            a.liveWatchdog = liveWatchdog;
            String resolveFailure = ep.media.optString("_liveResolveFailure", "");
            if (!resolveFailure.isEmpty()) {
                liveWatchdog.stop();
                showLivePlaybackFailure(a, resolveFailure);
                return;
            }
            liveWatchdog.start();
        }
        if ("live".equals(s.key) && ep.media.optBoolean("live")) {
            a.ui.post(
                    () -> {
                        if (sessionId == a.playbackSessionId) TvLiveChannelDrawer.prepare(a);
                    });
        }
        if (!a.isTvDevice()) a.root.requestApplyInsets();
        final String resolvedMime = MediaOptions.mime(ep.media);
        final boolean systemContainerUnsupported =
                MoviePlayer.isSystemPlayerUnsupportedContainer(ep.url, ep.name, resolvedMime)
                        || (!ep.media.optBoolean("live") && BlurayIsoProxy.isIsoTarget(ep.url, ep));
        final boolean useSystemBackend =
                !ep.media.optBoolean("_systemErrorFallback")
                        && !ep.media.optBoolean("_dvMpvFallback")
                        && !ep.media.optBoolean("_dvProfile5Detected")
                        && !systemContainerUnsupported
                        && (ep.media.optBoolean("_systemFallback")
                                || a.prefs.getInt(Prefs.PLAYER_ENGINE, 0) == 1);
        final Surface[] activeSurface = new Surface[1];
        final boolean[] initDispatched = new boolean[1];
        final boolean[] seamlessReopenScheduled = new boolean[1];
        final int[] latestVideoWidth = new int[1];
        final int[] latestVideoHeight = new int[1];
        final boolean[] liveSuccessRecorded = new boolean[1];
        final Runnable launchPlayerInit =
                () -> {
                    if (initDispatched[0]
                            || ticket != a.generation
                            || sessionId != a.playbackSessionId) return;
                    initDispatched[0] = true;
                    final boolean foregroundVod =
                            a.foreground
                                    && a.isTvDevice()
                                    && !"live".equals(s.key)
                                    && !ep.media.optBoolean("live");
                    PLAYER_INIT.execute(
                            () -> {
                                MoviePlayer candidate = null;
                                final String[] mountedIsoLease = new String[1];
                                final boolean[] mpvBusyFallback = new boolean[1];
                                final MpvPlayer.CancelCheck mpvCancelled =
                                        () ->
                                                ticket != a.generation
                                                        || sessionId != a.playbackSessionId
                                                        || a.isFinishing();
                                try {
                                    if (mpvCancelled.isCancelled()) return;
                                    Map<String, String> mediaHeaders =
                                            Cms.inheritedHeaders(s.api, ep.url, s.headers);
                                    Cms.mergeHeaders(mediaHeaders, ep.headers);
                                    try {
                                        String epNameForMeta =
                                                (ep.name != null && !ep.name.isEmpty())
                                                        ? ep.name
                                                        : (a.activeEpisode != null
                                                                        && a.activeEpisode.name
                                                                                != null
                                                                ? a.activeEpisode.name
                                                                : "");
                                        if (!epNameForMeta.isEmpty()
                                                && ep.media
                                                        .optString("_episodeName", "")
                                                        .isEmpty()) {
                                            ep.media.put("_episodeName", epNameForMeta);
                                        }
                                        if (a.activeLine != null
                                                && a.activeLine.name != null
                                                && !a.activeLine.name.isEmpty()
                                                && ep.media.optString("_lineName", "").isEmpty()) {
                                            ep.media.put("_lineName", a.activeLine.name);
                                        }
                                    } catch (Exception ignored) {
                                    }
                                    boolean isLiveStream = ep.media.optBoolean("live");
                                    if (!isLiveStream && BlurayIsoProxy.isIsoTarget(ep.url, ep)) {
                                        a.ui.post(
                                                () -> {
                                                    if (ticket == a.generation
                                                            && sessionId == a.playbackSessionId
                                                            && !a.isFinishing()) {
                                                        if (a.playStatus != null) {
                                                            a.playStatus.setText(
                                                                    "正在解析蓝光/DVD 原盘目录…");
                                                        }
                                                        if (a.playerChrome != null) {
                                                            a.playerChrome.setLoadingStatus(
                                                                    "正在解析蓝光/DVD 原盘目录…", null);
                                                        }
                                                    }
                                                });
                                    }
                                    final String playUrl =
                                            preparePlayUrl(
                                                    a,
                                                    s,
                                                    ep,
                                                    mediaHeaders,
                                                    embySession != null,
                                                    mountedIsoLease,
                                                    mpvCancelled::isCancelled);
                                    if (mpvCancelled.isCancelled()) {
                                        BlurayIsoProxy.releaseLeaseIfActive(mountedIsoLease[0]);
                                        return;
                                    }
                                    int engPref = a.prefs.getInt(Prefs.PLAYER_ENGINE, 0);
                                    JSONObject drmObj = ep.media.optJSONObject("drm");
                                    String drmScheme =
                                            drmObj == null
                                                    ? ep.media.optString("drmScheme", "")
                                                    : drmObj.optString(
                                                            "scheme", drmObj.optString("type", ""));
                                    int decoderModePref = a.prefs.getInt(Prefs.DECODER_MODE, 0);
                                    boolean useDv5GlMedia3 =
                                            drmScheme.isEmpty()
                                                    && decoderModePref != 2
                                                    && !ep.media.optBoolean("_dvGlFallback")
                                                    && !ep.media.optBoolean("_dvMpvFallback")
                                                    && !ep.media.optBoolean(
                                                            "_embyTranscodeFallback")
                                                    && (ep.media.optBoolean("_dvGlToneMap")
                                                            || (ep.media.optBoolean(
                                                                            "_dvProfile5Detected")
                                                                    && engPref != 3));
                                    boolean preferMpvForMountedDisc =
                                            requiresMpvForMountedDisc(
                                                            playUrl,
                                                            BlurayIsoProxy
                                                                    .resolveLeasePrimaryVideoCodingType(
                                                                            playUrl))
                                                    && drmScheme.isEmpty()
                                                    && !ep.media.optBoolean("_mpvFallback")
                                                    && MpvPlayer.isAvailable();
                                    probeLoopbackScriptProxyMimeIfNeeded(playUrl, ep.media);
                                    boolean preferMedia3ForMountedDolbyVision =
                                            drmScheme.isEmpty()
                                                    && decoderModePref != 2
                                                    && BlurayIsoProxy.resolveLeaseHasDolbyVision(
                                                            playUrl)
                                                    && DecoderRenderersFactory
                                                            .hasDisplayDolbyVisionSupport(a)
                                                    && DecoderRenderersFactory
                                                            .hasNativeDolbyVisionDecoder();
                                    boolean dashIncompatibleWithMpv =
                                            requiresMedia3ForMpvIncompatibleDash(ep.url, ep.media)
                                                    || requiresMedia3ForMpvIncompatibleDash(
                                                            playUrl, ep.media);
                                    try {
                                        if (dashIncompatibleWithMpv) {
                                            ep.media.put("_mpvIncompatibleDash", true);
                                        } else {
                                            ep.media.remove("_mpvIncompatibleDash");
                                        }
                                    } catch (Exception ignored) {
                                    }
                                    boolean useMpv =
                                            !dashIncompatibleWithMpv
                                                    && !preferMedia3ForMountedDolbyVision
                                                    && (preferMpvForMountedDisc
                                                            || shouldUseMpvEngine(
                                                                    useDv5GlMedia3,
                                                                    ep.media.optBoolean(
                                                                            "_systemFallback"),
                                                                    useDecoderFallback,
                                                                    ep.media.optBoolean(
                                                                            "_mpvFallback"),
                                                                    drmScheme,
                                                                    engPref,
                                                                    ep.media.optBoolean(
                                                                            "_dvMpvFallback"),
                                                                    ep.media.optBoolean(
                                                                            "_autoMpvFallback"),
                                                                    MpvPlayer::isAvailable));
                                    String mediaCodecsHint =
                                            ep.media
                                                    .optString("codecs", "")
                                                    .toLowerCase(java.util.Locale.ROOT);
                                    boolean explicitDv5Hint =
                                            ep.media.optBoolean("_dvProfile5Detected")
                                                    || ep.media.optInt("dvProfile", 0) == 5
                                                    || mediaCodecsHint.contains("dvhe.05")
                                                    || mediaCodecsHint.contains("dvh1.05")
                                                    || mediaCodecsHint.contains("dvav.05");
                                    boolean forceDvToneMapMpv =
                                            ep.media.optBoolean("_dvMpvFallback")
                                                    || ep.media.optBoolean("_dvToneMapMpv")
                                                    || (useMpv
                                                            && explicitDv5Hint
                                                            && !ep.media.optBoolean(
                                                                    "_embyTranscodeFallback"));
                                    boolean preferIjk =
                                            engPref == 2
                                                    || (engPref == 0
                                                            && ep.media.optInt("playerType", 0)
                                                                    == 2);
                                    final String playbackPrefsSig =
                                            a.prefs.getInt(Prefs.BUFFER_SECONDS, 60)
                                                    + "|"
                                                    + a.prefs.getBoolean(
                                                            Prefs.TUNNELED_PLAYBACK, false)
                                                    + "|"
                                                    + a.prefs.getBoolean(Prefs.PREFER_AAC, true)
                                                    + "|"
                                                    + a.prefs.getInt(
                                                            Prefs.AUDIO_TRACK_PREFERENCE, 0);
                                    final TvKernelReusePolicy.SessionSpec targetKernelSpec =
                                            new TvKernelReusePolicy.SessionSpec(
                                                    s != null ? s.key : "",
                                                    v != null ? v.id : "",
                                                    "live".equals(s != null ? s.key : "")
                                                            || ep.media.optBoolean("live"),
                                                    preferIjk,
                                                    decoderModePref,
                                                    useDv5GlMedia3,
                                                    useCompatibleOutput,
                                                    useDecoderFallback,
                                                    useAudioSoftwareFallback,
                                                    drmScheme,
                                                    BlurayIsoProxy.isBlurayProxyUrl(playUrl),
                                                    playbackPrefsSig);
                                    boolean reusedKernel = false;
                                    final boolean[] createdViaMpvFallback = {false};
                                    if (useDv5GlMedia3) {
                                        releaseParkedKernelPlayer(a);
                                        if (foregroundVod)
                                            TvPlatformCodecList.onForegroundVodSelected(a);
                                        candidate =
                                                MoviePlayer.createDv5Gl(
                                                        a, useAudioSoftwareFallback ? 3 : -1);
                                    } else if (!ep.media.optBoolean("_systemErrorFallback")
                                            && !ep.media.optBoolean("_dvMpvFallback")
                                            && !ep.media.optBoolean("_dvProfile5Detected")
                                            && !systemContainerUnsupported
                                            && !BlurayIsoProxy.isBlurayProxyUrl(playUrl)
                                            && (ep.media.optBoolean("_systemFallback")
                                                    || engPref == 1)) {
                                        releaseParkedKernelPlayer(a);
                                        candidate = new SystemPlayer(a);
                                    } else if (useMpv) {
                                        releaseParkedKernelPlayer(a);
                                        try {
                                            candidate =
                                                    MpvPlayer.createWithBudget(
                                                            a,
                                                            MpvPlayer
                                                                    .DEFAULT_DESTROY_WAIT_BUDGET_MS,
                                                            mpvCancelled,
                                                            forceDvToneMapMpv);
                                        } catch (InterruptedException cancelled) {
                                            Thread.currentThread().interrupt();
                                            BlurayIsoProxy.releaseLeaseIfActive(mountedIsoLease[0]);
                                            return;
                                        } catch (MpvPlayer.MpvBusyTimeoutException busyTimeout) {
                                            AppLog.w(
                                                    "PlaybackController",
                                                    "MPV destroy timed out, single fallback to"
                                                            + " Media3",
                                                    busyTimeout);
                                            try {
                                                ep.media.put("_mpvFallback", true);
                                            } catch (Exception ignored) {
                                            }
                                            mpvBusyFallback[0] = true;
                                            createdViaMpvFallback[0] = true;
                                            candidate = new MoviePlayer(a);
                                        } catch (Throwable mpvInitErr) {
                                            AppLog.w(
                                                    "PlaybackController",
                                                    "MPV init failed, falling back to Media3",
                                                    mpvInitErr);
                                            try {
                                                ep.media.put("_mpvFallback", true);
                                            } catch (Exception ignored) {
                                            }
                                            createdViaMpvFallback[0] = true;
                                            candidate = new MoviePlayer(a);
                                        }
                                    } else if (useDecoderFallback) {
                                        releaseParkedKernelPlayer(a);
                                        candidate =
                                                new MoviePlayer(
                                                        a,
                                                        ep.media.optInt("_fallbackMode", 2),
                                                        preferIjk);
                                    } else if (useAudioSoftwareFallback) {
                                        MoviePlayer reclaimed =
                                                claimParkedKernelIfCompatible(a, targetKernelSpec);
                                        if (reclaimed != null) {
                                            candidate = reclaimed;
                                            reusedKernel = true;
                                        } else {
                                            if (foregroundVod)
                                                TvPlatformCodecList.onForegroundVodSelected(a);
                                            candidate = new MoviePlayer(a, 3, preferIjk);
                                        }
                                    } else if (preferIjk) {
                                        MoviePlayer reclaimed =
                                                claimParkedKernelIfCompatible(a, targetKernelSpec);
                                        if (reclaimed != null) {
                                            candidate = reclaimed;
                                            reusedKernel = true;
                                        } else {
                                            candidate = MoviePlayer.createIjk(a);
                                        }
                                    } else {
                                        MoviePlayer reclaimed =
                                                claimParkedKernelIfCompatible(a, targetKernelSpec);
                                        if (reclaimed != null) {
                                            candidate = reclaimed;
                                            reusedKernel = true;
                                        } else {
                                            if (foregroundVod)
                                                TvPlatformCodecList.onForegroundVodSelected(a);
                                            candidate = new MoviePlayer(a);
                                        }
                                    }
                                    AppLog.i(
                                            "PlaybackController",
                                            "player_open engine="
                                                    + (candidate instanceof MpvPlayer
                                                            ? "mpv"
                                                            : candidate instanceof SystemPlayer
                                                                    ? "system"
                                                                    : reusedKernel
                                                                            ? (preferIjk
                                                                                    ? "ijk_reused"
                                                                                    : "exo_reused")
                                                                            : (preferIjk
                                                                                    ? "ijk"
                                                                                    : "exo"))
                                                    + " decPref="
                                                    + decoderModePref
                                                    + " audioSw="
                                                    + useAudioSoftwareFallback
                                                    + " swFb="
                                                    + useDecoderFallback);
                                    if (mpvCancelled.isCancelled()) {
                                        safeReleasePlayer(candidate);
                                        BlurayIsoProxy.releaseLeaseIfActive(mountedIsoLease[0]);
                                        return;
                                    }
                                    candidate.configureDefaultAudio();
                                    candidate.setDataSource(a, Uri.parse(playUrl), mediaHeaders);
                                    candidate.setOptions(ep.media);
                                    final MoviePlayer ready = candidate;
                                    final boolean notifiedMpvFallback = mpvBusyFallback[0];
                                    final Map<String, String> previewHeadersSnapshot =
                                            mediaHeaders != null
                                                    ? new java.util.LinkedHashMap<>(mediaHeaders)
                                                    : java.util.Collections.emptyMap();
                                    a.ui.post(
                                            () -> {
                                                if (ticket != a.generation
                                                        || sessionId != a.playbackSessionId
                                                        || (liveWatchdog != null
                                                                && !liveWatchdog.isCurrent())
                                                        || a.isFinishing()) {
                                                    safeReleasePlayer(ready);
                                                    BlurayIsoProxy.releaseLeaseIfActive(
                                                            mountedIsoLease[0]);
                                                    return;
                                                }
                                                if (a.playbackControls != null) {
                                                    a.playbackControls.onPreparedPlayUrl(
                                                            playUrl, previewHeadersSnapshot);
                                                }
                                                if (useSystemBackend
                                                        && (activeSurface[0] == null
                                                                || !activeSurface[0].isValid())) {
                                                    initDispatched[0] = false;
                                                    safeReleasePlayer(ready);
                                                    BlurayIsoProxy.releaseLeaseIfActive(
                                                            mountedIsoLease[0]);
                                                    return;
                                                }
                                                final PlaybackOutputState outputState =
                                                        new PlaybackOutputState(
                                                                sessionId,
                                                                ready instanceof MpvPlayer,
                                                                a.foreground);
                                                a.player = ready;
                                                synchronized (a) {
                                                    a.reusableKernelSpec =
                                                            (!createdViaMpvFallback[0]
                                                                            && !(ready
                                                                                    instanceof
                                                                                    MpvPlayer)
                                                                            && !(ready
                                                                                    instanceof
                                                                                    SystemPlayer))
                                                                    ? targetKernelSpec
                                                                    : null;
                                                }
                                                CrashReportStore.notePlayerOpeningStage(
                                                        a, "ATTACH_PREPARE");
                                                if (a.isTvDevice()) {
                                                    ready.setOnPlayIntentListener(
                                                            wantsPlayback -> {
                                                                if (a.player == ready
                                                                        && a.playbackSessionId
                                                                                == sessionId) {
                                                                    updatePlaybackScreenOn(
                                                                            a, wantsPlayback);
                                                                    if (liveWatchdog != null) {
                                                                        liveWatchdog.playIntent(
                                                                                wantsPlayback);
                                                                    }
                                                                }
                                                            });
                                                }
                                                a.playbackOutputState = outputState;
                                                if (notifiedMpvFallback) {
                                                    a.toast("旧 MPV 释放较慢，本次已自动切换 Media3 续播");
                                                }
                                                try {
                                                    surface.setExternalNativeRenderer(
                                                            ready instanceof MpvPlayer);
                                                    if (activeSurface[0] != null
                                                            && activeSurface[0].isValid()) {
                                                        outputState.onSurfaceAttached(
                                                                System.identityHashCode(
                                                                        activeSurface[0]),
                                                                true,
                                                                SystemClock.elapsedRealtime());
                                                        if (surface.getWidth() > 0
                                                                && surface.getHeight() > 0) {
                                                            ready.setSurfaceSize(
                                                                    surface.getWidth(),
                                                                    surface.getHeight());
                                                        }
                                                        ready.setSurface(activeSurface[0]);
                                                    }
                                                    ready.bindSubtitles(
                                                            controls.subtitle,
                                                            text -> {
                                                                if (ticket == a.generation
                                                                        && sessionId
                                                                                == a.playbackSessionId
                                                                        && a.player == ready) {
                                                                    controls.lastSubtitle =
                                                                            String.valueOf(text);
                                                                }
                                                            });
                                                    ready.setOnTextTracksChangedListener(
                                                            () -> {
                                                                if (ticket == a.generation
                                                                        && sessionId
                                                                                == a.playbackSessionId
                                                                        && a.player == ready
                                                                        && a.playbackControls
                                                                                == controls) {
                                                                    controls
                                                                            .onPlayerTextTracksChanged();
                                                                }
                                                            });
                                                    ready.setOnAudioTracksChangedListener(
                                                            () -> {
                                                                if (ticket == a.generation
                                                                        && sessionId
                                                                                == a.playbackSessionId
                                                                        && a.player == ready
                                                                        && a.playbackControls
                                                                                == controls) {
                                                                    controls
                                                                            .onPlayerAudioTracksChanged();
                                                                }
                                                            });
                                                    ready.setOnHdrChangedListener(
                                                            hdr -> {
                                                                if (ticket != a.generation
                                                                        || sessionId
                                                                                != a.playbackSessionId
                                                                        || a.player != ready
                                                                        || a.isFinishing()) return;
                                                                boolean hdrSurface =
                                                                        hdr
                                                                                && surface
                                                                                        .usesSurfaceView();
                                                                surface.setHdrContent(hdr);
                                                                VideoOutput.setWindowHdrMode(
                                                                        a, hdrSurface);
                                                                if (a.playerChrome != null) {
                                                                    a.playerChrome
                                                                            .setHdrSurfaceActive(
                                                                                    hdrSurface);
                                                                }
                                                            });
                                                    ready.setOnBufferingListener(
                                                            (buf, pct) -> {
                                                                if (ticket != a.generation
                                                                        || sessionId
                                                                                != a.playbackSessionId
                                                                        || a.player != ready
                                                                        || a.isFinishing()) return;
                                                                outputState.onBufferingChanged(
                                                                        buf,
                                                                        SystemClock
                                                                                .elapsedRealtime());
                                                                if (a.playerChrome != null) {
                                                                    a.playerChrome.setBuffering(
                                                                            buf, pct);
                                                                }
                                                                if (tvLiveOsd
                                                                        && a.liveOsd != null
                                                                        && (!buf || a.prepared)) {
                                                                    a.liveOsd.onBuffering(buf);
                                                                }
                                                                if (liveWatchdog != null
                                                                        && (!buf || a.prepared)) {
                                                                    liveWatchdog.buffering(buf);
                                                                }
                                                                if (a.playbackControls != null) {
                                                                    a.playbackControls
                                                                            .onDanmuBufferingChanged(
                                                                                    buf);
                                                                }
                                                                if (a.nextEpisodePreloader
                                                                        != null) {
                                                                    a.nextEpisodePreloader
                                                                            .onMainPlayerBuffering(
                                                                                    buf);
                                                                }
                                                            });
                                                    ready.setOnIsPlayingChangedListener(
                                                            playingNow -> {
                                                                if (ticket != a.generation
                                                                        || sessionId
                                                                                != a.playbackSessionId
                                                                        || a.player != ready
                                                                        || a.isFinishing()) return;
                                                                if (a.playbackControls != null) {
                                                                    a.playbackControls
                                                                            .onDanmuPlayerIsPlayingChanged(
                                                                                    playingNow);
                                                                }
                                                            });
                                                    ready.setOnVideoOutputListener(
                                                            new MoviePlayer
                                                                    .OnVideoOutputListener() {
                                                                @Override
                                                                public void onFileOpened(
                                                                        MoviePlayer mp) {
                                                                    if (ticket != a.generation
                                                                            || sessionId
                                                                                    != a.playbackSessionId
                                                                            || a.player != ready
                                                                            || a.isFinishing())
                                                                        return;
                                                                    outputState.onFileOpened();
                                                                }

                                                                @Override
                                                                public void onVideoTrackPresence(
                                                                        MoviePlayer mp,
                                                                        boolean hasVideoTrack) {
                                                                    if (ticket != a.generation
                                                                            || sessionId
                                                                                    != a.playbackSessionId
                                                                            || a.player != ready
                                                                            || a.isFinishing())
                                                                        return;
                                                                    if (liveWatchdog != null
                                                                            && a.prepared
                                                                            && !hasVideoTrack) {
                                                                        liveWatchdog.ready();
                                                                    }
                                                                    outputState
                                                                            .onVideoTrackPresence(
                                                                                    hasVideoTrack,
                                                                                    SystemClock
                                                                                            .elapsedRealtime());
                                                                    final Cms.Episode trackEp =
                                                                            currentPlayerEpisode(
                                                                                    a, ep);
                                                                    if (!hasVideoTrack
                                                                            && !(ready
                                                                                    instanceof
                                                                                    MpvPlayer)
                                                                            && !trackEp.media
                                                                                    .optString(
                                                                                            "_blurayLeaseId",
                                                                                            "")
                                                                                    .isEmpty()
                                                                            && MpvPlayer
                                                                                    .isAvailable()
                                                                            && !trackEp.media
                                                                                    .optBoolean(
                                                                                            "_autoMpvFallback")
                                                                            && !trackEp.media
                                                                                    .optBoolean(
                                                                                            "_mpvFallback")) {
                                                                        try {
                                                                            trackEp.media.put(
                                                                                    "_autoMpvFallback",
                                                                                    true);
                                                                        } catch (
                                                                                Exception ignored) {
                                                                        }
                                                                        a.toast(
                                                                                "当前原盘视频轨需兼容内核，正在切换 MPV 播放…");
                                                                        a.ui.post(
                                                                                () -> {
                                                                                    if (ticket
                                                                                                    == a.generation
                                                                                            && sessionId
                                                                                                    == a.playbackSessionId
                                                                                            && !a
                                                                                                    .isFinishing()) {
                                                                                        playerPage(
                                                                                                a,
                                                                                                s,
                                                                                                v,
                                                                                                trackEp);
                                                                                    }
                                                                                });
                                                                        return;
                                                                    }
                                                                    syncChromeLoadingForOutputState(
                                                                            a,
                                                                            ready,
                                                                            outputState,
                                                                            activeSurface[0]);
                                                                    maybeRecordLiveSuccess(
                                                                            a,
                                                                            ticket,
                                                                            sessionId,
                                                                            s,
                                                                            trackEp,
                                                                            ready,
                                                                            outputState,
                                                                            activeSurface[0],
                                                                            latestVideoWidth[0],
                                                                            latestVideoHeight[0],
                                                                            liveSuccessRecorded);
                                                                }

                                                                @Override
                                                                public void onFirstFrameRendered(
                                                                        MoviePlayer mp,
                                                                        Surface renderedSurface,
                                                                        long firstFrameMs) {
                                                                    if (ticket != a.generation
                                                                            || sessionId
                                                                                    != a.playbackSessionId
                                                                            || a.player != ready
                                                                            || a.isFinishing())
                                                                        return;
                                                                    if (liveWatchdog != null)
                                                                        liveWatchdog.ready();
                                                                    if (a.playerChrome != null)
                                                                        a.playerChrome
                                                                                        .quietStartup =
                                                                                false;
                                                                    TvWatchedEpisodeStill
                                                                            .afterFirstFrame(
                                                                                    a,
                                                                                    s,
                                                                                    v,
                                                                                    currentPlayerEpisode(
                                                                                            a, ep),
                                                                                    surface,
                                                                                    mp,
                                                                                    sessionId);
                                                                    int surfId =
                                                                            renderedSurface == null
                                                                                    ? 0
                                                                                    : System
                                                                                            .identityHashCode(
                                                                                                    renderedSurface);
                                                                    outputState
                                                                            .onFirstFrameRendered(
                                                                                    surfId,
                                                                                    firstFrameMs);
                                                                    syncChromeLoadingForOutputState(
                                                                            a,
                                                                            ready,
                                                                            outputState,
                                                                            activeSurface[0]);
                                                                    maybeRecordLiveSuccess(
                                                                            a,
                                                                            ticket,
                                                                            sessionId,
                                                                            s,
                                                                            ep,
                                                                            ready,
                                                                            outputState,
                                                                            activeSurface[0],
                                                                            latestVideoWidth[0],
                                                                            latestVideoHeight[0],
                                                                            liveSuccessRecorded);
                                                                }

                                                                @Override
                                                                public void
                                                                        onVideoDecoderStartupStalled(
                                                                                MoviePlayer mp) {
                                                                    if (ticket != a.generation
                                                                            || sessionId
                                                                                    != a.playbackSessionId
                                                                            || a.player != ready
                                                                            || a.prepared
                                                                            || a.isFinishing()
                                                                            || "live".equals(s.key)
                                                                            || a.playerChrome
                                                                                    == null) return;
                                                                    a.playerChrome.setTerminalError(
                                                                            "硬件解码启动失败，切换软解后仍未出画。请切换解码或换线。");
                                                                    showControls(a, true);
                                                                }

                                                                @Override
                                                                public void
                                                                        onVideoOutputUnconfirmed(
                                                                                MoviePlayer mp,
                                                                                String reason) {
                                                                    if (ticket != a.generation
                                                                            || sessionId
                                                                                    != a.playbackSessionId
                                                                            || a.player != ready
                                                                            || a.isFinishing())
                                                                        return;
                                                                    outputState
                                                                            .onVideoOutputUnconfirmed();
                                                                    syncChromeLoadingForOutputState(
                                                                            a,
                                                                            ready,
                                                                            outputState,
                                                                            activeSurface[0]);
                                                                }

                                                                @Override
                                                                public void onVideoOutputConfigured(
                                                                        MoviePlayer mp,
                                                                        Surface surf,
                                                                        boolean configured) {
                                                                    if (ticket != a.generation
                                                                            || sessionId
                                                                                    != a.playbackSessionId
                                                                            || a.player != ready
                                                                            || a.isFinishing())
                                                                        return;
                                                                    int surfId =
                                                                            surf == null
                                                                                    ? 0
                                                                                    : System
                                                                                            .identityHashCode(
                                                                                                    surf);
                                                                    outputState.onMpvVoConfigured(
                                                                            surfId,
                                                                            configured,
                                                                            SystemClock
                                                                                    .elapsedRealtime());
                                                                    if (liveWatchdog != null
                                                                            && a.prepared
                                                                            && configured
                                                                            && surf != null
                                                                            && surf
                                                                                    == activeSurface[
                                                                                            0]) {
                                                                        liveWatchdog.ready();
                                                                    }
                                                                    syncChromeLoadingForOutputState(
                                                                            a,
                                                                            ready,
                                                                            outputState,
                                                                            activeSurface[0]);
                                                                    if (configured) {
                                                                        maybeRecordLiveSuccess(
                                                                                a,
                                                                                ticket,
                                                                                sessionId,
                                                                                s,
                                                                                ep,
                                                                                ready,
                                                                                outputState,
                                                                                activeSurface[0],
                                                                                latestVideoWidth[0],
                                                                                latestVideoHeight[
                                                                                        0],
                                                                                liveSuccessRecorded);
                                                                    }
                                                                }
                                                            });
                                                    ready.setOnPreparedListener(
                                                            mp -> {
                                                                if (ticket != a.generation
                                                                        || sessionId
                                                                                != a.playbackSessionId
                                                                        || a.player != ready
                                                                        || a.isFinishing()) return;
                                                                if (liveWatchdog != null
                                                                        && !liveWatchdog
                                                                                .isCurrent())
                                                                    return;
                                                                a.prepared = true;
                                                                if (tvLiveOsd
                                                                        && a.liveOsd != null) {
                                                                    a.liveOsd.prepared(
                                                                            mp.mediaBadges(),
                                                                            latestVideoWidth[0],
                                                                            latestVideoHeight[0]);
                                                                }
                                                                CrashReportStore.notePlayerState(
                                                                        a,
                                                                        CrashReportStore.ExitPhase
                                                                                .PLAYER_PREPARED);
                                                                a.historyFallbackInFlight = false;
                                                                a.historyFallbackBookmark = null;
                                                                boolean hdr = mp.isHdrVideo();
                                                                boolean hdrSurface =
                                                                        hdr
                                                                                && surface
                                                                                        .usesSurfaceView();
                                                                surface.setHdrContent(hdr);
                                                                VideoOutput.setWindowHdrMode(
                                                                        a, hdrSurface);
                                                                outputState.setHighResolutionOrHdr(
                                                                        a.isTvDevice()
                                                                                && (hdr
                                                                                        || mp
                                                                                                        .getVideoWidth()
                                                                                                >= 3840
                                                                                        || mp
                                                                                                        .getVideoHeight()
                                                                                                >= 2160));
                                                                outputState.onForegroundChanged(
                                                                        a.foreground,
                                                                        SystemClock
                                                                                .elapsedRealtime());
                                                                outputState.onDecoderPrepared(
                                                                        SystemClock
                                                                                .elapsedRealtime(),
                                                                        a.foreground
                                                                                && playWhenPrepared);
                                                                Boolean knownVideoTrack =
                                                                        mp.hasConfirmedVideoTrack();
                                                                if (liveWatchdog != null
                                                                        && (Boolean.FALSE.equals(
                                                                                        knownVideoTrack)
                                                                                || mp
                                                                                                instanceof
                                                                                                MpvPlayer
                                                                                        && isMpvVoConfigured(
                                                                                                mp,
                                                                                                activeSurface[
                                                                                                        0]))) {
                                                                    liveWatchdog.ready();
                                                                }
                                                                if (knownVideoTrack != null) {
                                                                    outputState
                                                                            .onVideoTrackPresence(
                                                                                    knownVideoTrack
                                                                                            .booleanValue(),
                                                                                    SystemClock
                                                                                            .elapsedRealtime());
                                                                }
                                                                if (a.playerChrome != null) {
                                                                    a.playerChrome
                                                                            .setHdrSurfaceActive(
                                                                                    hdrSurface);
                                                                }
                                                                syncChromeLoadingForOutputState(
                                                                        a,
                                                                        ready,
                                                                        outputState,
                                                                        activeSurface[0]);
                                                                maybeRecordLiveSuccess(
                                                                        a,
                                                                        ticket,
                                                                        sessionId,
                                                                        s,
                                                                        ep,
                                                                        ready,
                                                                        outputState,
                                                                        activeSurface[0],
                                                                        latestVideoWidth[0],
                                                                        latestVideoHeight[0],
                                                                        liveSuccessRecorded);
                                                                a.playing =
                                                                        a.foreground
                                                                                && playWhenPrepared;
                                                                try {
                                                                    if (a.playing) mp.start();
                                                                    else {
                                                                        mp.pause();
                                                                        updatePlaybackScreenOn(
                                                                                a, false);
                                                                    }
                                                                } catch (Exception startErr) {
                                                                    handleRecoverablePlaybackException(
                                                                            a,
                                                                            ticket,
                                                                            sessionId,
                                                                            ready,
                                                                            s,
                                                                            v,
                                                                            ep,
                                                                            "onPrepared.start",
                                                                            startErr);
                                                                    return;
                                                                }
                                                                controls.prepared();
                                                                if (!"live".equals(s.key)
                                                                        && a.foreground
                                                                        && !ep.media.optBoolean(
                                                                                "_dvColorWarned")) {
                                                                    String dvEpName =
                                                                            ep.media.optString(
                                                                                    "_episodeName",
                                                                                    ep.name != null
                                                                                            ? ep.name
                                                                                            : "");
                                                                    String dvLineName =
                                                                            ep.media.optString(
                                                                                    "_lineName",
                                                                                    a.activeLine
                                                                                                            != null
                                                                                                    && a.activeLine
                                                                                                                    .name
                                                                                                            != null
                                                                                            ? a.activeLine
                                                                                                    .name
                                                                                            : "");
                                                                    if (MoviePlayer
                                                                            .looksLikeTranscodedDolbyVisionColorRisk(
                                                                                    dvEpName,
                                                                                    dvLineName,
                                                                                    mp
                                                                                            .activeVideoMimeType())) {
                                                                        try {
                                                                            ep.media.put(
                                                                                    "_dvColorWarned",
                                                                                    true);
                                                                        } catch (
                                                                                Exception ignored) {
                                                                        }
                                                                        a.toast(
                                                                                "纯杜比视界片源经转码易偏色，建议选"
                                                                                        + " HDR10 / SDR"
                                                                                        + " / DV+HDR"
                                                                                        + " 片源");
                                                                    }
                                                                }
                                                                savePlaybackHistoryOnPrepared(a);
                                                                a.playStatus.setText(
                                                                        a.playing
                                                                                ? ("live"
                                                                                                .equals(
                                                                                                        s.key)
                                                                                        ? (a
                                                                                                        .isTvDevice()
                                                                                                ? LiveController
                                                                                                        .TV_LIVE_PLAY_STATUS
                                                                                                : "正在直播 ·"
                                                                                                        + " 单击显示选台工具栏")
                                                                                        : (a
                                                                                                        .isTvDevice()
                                                                                                ? "正在播放 ·"
                                                                                                        + " 确认暂停"
                                                                                                        + " · 上下键显示工具条"
                                                                                                : "正在播放 ·"
                                                                                                        + " 双击暂停"
                                                                                                        + " · 左右滑快进"
                                                                                                        + " · 上下滑调亮度音量"))
                                                                                : (a.isTvDevice()
                                                                                        ? "已暂停 ·"
                                                                                                + " 按确认继续"
                                                                                        : "已暂停 ·"
                                                                                                + " 双击继续"));
                                                                clock(
                                                                        a,
                                                                        ticket,
                                                                        sessionId,
                                                                        surface,
                                                                        activeSurface,
                                                                        s,
                                                                        v,
                                                                        ep);
                                                                if (a.changingMiniEpisode) {
                                                                    a.changingMiniEpisode = false;
                                                                    minimizePlayback(a);
                                                                } else if (a.playing) {
                                                                    if (a.playerLocked) {
                                                                        showControls(a, false);
                                                                    } else if ("live"
                                                                            .equals(s.key)) {
                                                                        showControls(a, false);
                                                                    } else scheduleHide(a);
                                                                }
                                                            });
                                                    ready.setOnVideoSizeChangedListener(
                                                            (mp, w, h) -> {
                                                                if (ticket == a.generation
                                                                        && sessionId
                                                                                == a.playbackSessionId
                                                                        && a.player == ready) {
                                                                    latestVideoWidth[0] = w;
                                                                    latestVideoHeight[0] = h;
                                                                    if (w > 0 && h > 0) {
                                                                        outputState
                                                                                .onVideoTrackPresence(
                                                                                        true,
                                                                                        SystemClock
                                                                                                .elapsedRealtime());
                                                                        if (a.isTvDevice()
                                                                                && !a.miniMode
                                                                                && !(mp
                                                                                        instanceof
                                                                                        MpvPlayer)) {
                                                                            // Never switch physical
                                                                            // HDMI Display.Mode
                                                                            // mid-stream while
                                                                            // MpvPlayer's vo=gpu
                                                                            // EGL swapchain is
                                                                            // bound to SurfaceView:
                                                                            // HDMI mode resets tear
                                                                            // down ANativeWindow
                                                                            // and deadlock GLES
                                                                            // eglSwapBuffers on TV
                                                                            // boxes.
                                                                            VideoOutput
                                                                                    .applyPreferredDisplayModeForVideo(
                                                                                            a,
                                                                                            w,
                                                                                            h,
                                                                                            mp
                                                                                                    .videoFrameRate());
                                                                        }
                                                                    }
                                                                    if (w > 0
                                                                            && h > 0
                                                                            && mp.isHdrVideo()) {
                                                                        boolean hdrSurface =
                                                                                surface
                                                                                        .usesSurfaceView();
                                                                        surface.setHdrContent(true);
                                                                        VideoOutput
                                                                                .setWindowHdrMode(
                                                                                        a,
                                                                                        hdrSurface);
                                                                        if (a.playerChrome
                                                                                != null) {
                                                                            a.playerChrome
                                                                                    .setHdrSurfaceActive(
                                                                                            hdrSurface);
                                                                        }
                                                                    }
                                                                    controls.resize(w, h);
                                                                    if (tvLiveOsd
                                                                            && a.liveOsd != null
                                                                            && a.prepared) {
                                                                        a.liveOsd.prepared(
                                                                                mp.mediaBadges(),
                                                                                w,
                                                                                h);
                                                                    }
                                                                    maybeRecordLiveSuccess(
                                                                            a,
                                                                            ticket,
                                                                            sessionId,
                                                                            s,
                                                                            ep,
                                                                            ready,
                                                                            outputState,
                                                                            activeSurface[0],
                                                                            w,
                                                                            h,
                                                                            liveSuccessRecorded);
                                                                }
                                                            });
                                                    ready.setOnCompletionListener(
                                                            mp -> {
                                                                if (ticket != a.generation
                                                                        || sessionId
                                                                                != a.playbackSessionId
                                                                        || a.player != ready)
                                                                    return;
                                                                outputState.onCompleted();
                                                                updatePlaybackScreenOn(a, false);
                                                                if (a.markerHost != null)
                                                                    a.markerHost.abort();
                                                                int curPos =
                                                                        ready.getCurrentPosition();
                                                                int curDur = ready.getDuration();
                                                                if (curDur <= 0
                                                                        && a.playingBookmark != null
                                                                        && a.playingBookmark
                                                                                        .duration
                                                                                > 0) {
                                                                    curDur =
                                                                            a.playingBookmark
                                                                                    .duration;
                                                                }
                                                                final Cms.Episode completedEp =
                                                                        currentPlayerEpisode(a, ep);
                                                                int eofRetries =
                                                                        Math.max(
                                                                                completedEp.media
                                                                                        .optInt(
                                                                                                "_eofReconnectCount",
                                                                                                0),
                                                                                a.activeEpisode
                                                                                                        != null
                                                                                                && a.activeEpisode
                                                                                                                .media
                                                                                                        != null
                                                                                        ? a
                                                                                                .activeEpisode
                                                                                                .media
                                                                                                .optInt(
                                                                                                        "_eofReconnectCount",
                                                                                                        0)
                                                                                        : 0);
                                                                if (MoviePlayer
                                                                                .isPrematureProgressiveEnd(
                                                                                        "live"
                                                                                                .equals(
                                                                                                        s.key),
                                                                                        curPos,
                                                                                        curDur)
                                                                        && eofRetries < 3
                                                                        && a.activeLine != null
                                                                        && a.activeEpisode
                                                                                != null) {
                                                                    try {
                                                                        completedEp.media.put(
                                                                                "_eofReconnectCount",
                                                                                eofRetries + 1);
                                                                        if (a.activeEpisode.media
                                                                                != null) {
                                                                            a.activeEpisode.media
                                                                                    .put(
                                                                                            "_eofReconnectCount",
                                                                                            eofRetries
                                                                                                    + 1);
                                                                        }
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    a.resumeAt = curPos;
                                                                    a.toast("网络波动，正在断点续连…");
                                                                    a.playStatus.setText(
                                                                            "网络中断，正在断点续连…");
                                                                    final Cms.Line retryLine =
                                                                            a.activeLine;
                                                                    final Cms.Episode retryEp =
                                                                            a.activeEpisode;
                                                                    a.ui.postDelayed(
                                                                            () -> {
                                                                                if (ticket
                                                                                                == a.generation
                                                                                        && sessionId
                                                                                                == a.playbackSessionId
                                                                                        && !a
                                                                                                .isFinishing()) {
                                                                                    resolveWithinPlayRequest(
                                                                                            a, s, v,
                                                                                            retryLine,
                                                                                            retryEp);
                                                                                }
                                                                            },
                                                                            450L);
                                                                    return;
                                                                }
                                                                if (a.playingBookmark != null) {
                                                                    if (curDur > 0) {
                                                                        a.playingBookmark.duration =
                                                                                curDur;
                                                                        a.playingBookmark.position =
                                                                                Math.max(
                                                                                        a.playingBookmark
                                                                                                .position,
                                                                                        curDur);
                                                                    } else if (a.playingBookmark
                                                                                    .position
                                                                            <= 0) {
                                                                        a.playingBookmark.position =
                                                                                1000;
                                                                    }
                                                                }
                                                                if (a.pendingHistoryMigration
                                                                                != null
                                                                        && a.pendingHistoryMigration
                                                                                .matchesSavedBookmark(
                                                                                        a.playingBookmark)) {
                                                                    tryCommitPendingHistoryMigration(
                                                                            a, true);
                                                                } else {
                                                                    savePlaybackHistory(a, true);
                                                                }
                                                                a.playing = false;
                                                                stopEmbySession(a);
                                                                stopFnosSession(a);
                                                                a.playStatus.setText("播放结束");
                                                                controls.completed();
                                                            });
                                                    ready.setOnErrorListener(
                                                            (mp, what, extra) -> {
                                                                if (ticket != a.generation
                                                                        || sessionId
                                                                                != a.playbackSessionId
                                                                        || a.player != ready)
                                                                    return true;
                                                                if (liveWatchdog != null) {
                                                                    liveWatchdog.fail(
                                                                            mp.getFailureMessage(
                                                                                    what));
                                                                    return true;
                                                                }
                                                                if (a.markerHost != null)
                                                                    a.markerHost.abort();
                                                                int currentPos =
                                                                        mp.getCurrentPosition();
                                                                int preservedResumePos =
                                                                        currentPos > 0
                                                                                ? currentPos
                                                                                : Math.max(
                                                                                        0,
                                                                                        a.resumeAt);
                                                                final Cms.Episode activeErrEp =
                                                                        currentPlayerEpisode(a, ep);
                                                                if (activeErrEp != ep) {
                                                                    if (seamlessReopenScheduled[
                                                                            0]) {
                                                                        return true;
                                                                    }
                                                                    seamlessReopenScheduled[0] =
                                                                            true;
                                                                    int seamlessHttp =
                                                                            mp.getLastHttpStatus();
                                                                    boolean expiredPrefetchUrl =
                                                                            seamlessHttp == 401
                                                                                    || seamlessHttp
                                                                                            == 403
                                                                                    || seamlessHttp
                                                                                            == 404
                                                                                    || seamlessHttp
                                                                                            == 410
                                                                                    || seamlessHttp
                                                                                            == 412;
                                                                    if (expiredPrefetchUrl
                                                                            && a.activeLine != null
                                                                            && a.activeEpisode
                                                                                    != null) {
                                                                        final Cms.Line retryLine =
                                                                                a.activeLine;
                                                                        final Cms.Episode retryEp =
                                                                                a.activeEpisode;
                                                                        a.resumeAt =
                                                                                preservedResumePos;
                                                                        a.ui.post(
                                                                                () -> {
                                                                                    if (ticket
                                                                                                    == a.generation
                                                                                            && sessionId
                                                                                                    == a.playbackSessionId
                                                                                            && !a
                                                                                                    .isFinishing()) {
                                                                                        resolveWithinPlayRequest(
                                                                                                a,
                                                                                                s,
                                                                                                v,
                                                                                                retryLine,
                                                                                                retryEp);
                                                                                    }
                                                                                });
                                                                        return true;
                                                                    }
                                                                    try {
                                                                        activeErrEp.media.put(
                                                                                "_seamlessReopened",
                                                                                true);
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    a.resumeAt = preservedResumePos;
                                                                    a.ui.post(
                                                                            () -> {
                                                                                if (ticket
                                                                                                == a.generation
                                                                                        && sessionId
                                                                                                == a.playbackSessionId
                                                                                        && !a
                                                                                                .isFinishing()) {
                                                                                    playerPage(
                                                                                            a,
                                                                                            s,
                                                                                            v,
                                                                                            activeErrEp,
                                                                                            playWhenPrepared);
                                                                                }
                                                                            });
                                                                    return true;
                                                                }
                                                                int failedExtLoopPort =
                                                                        extractExternalLoopbackPort(
                                                                                ep.url);
                                                                if (failedExtLoopPort > 0
                                                                        && what >= 2000
                                                                        && what < 3000) {
                                                                    markLoopbackPortUnreachable(
                                                                            failedExtLoopPort);
                                                                    if (tryAdvanceQualityOrLiveStream(
                                                                            a, ticket, s, v, ep)) {
                                                                        return true;
                                                                    }
                                                                }
                                                                int failedHttpStatus =
                                                                        mp.getLastHttpStatus();
                                                                int prevLocalProxyRetries =
                                                                        Math.max(
                                                                                ep.media.optInt(
                                                                                        "_localProxyRetryCount",
                                                                                        0),
                                                                                a.activeEpisode
                                                                                                        != null
                                                                                                && a.activeEpisode
                                                                                                                .media
                                                                                                        != null
                                                                                        ? a
                                                                                                .activeEpisode
                                                                                                .media
                                                                                                .optInt(
                                                                                                        "_localProxyRetryCount",
                                                                                                        0)
                                                                                        : 0);
                                                                if (TvPlaybackRetryPolicy
                                                                        .shouldRetryLocalProxyServerError(
                                                                                "live"
                                                                                        .equals(
                                                                                                s.key),
                                                                                playUrl,
                                                                                failedHttpStatus,
                                                                                prevLocalProxyRetries)) {
                                                                    try {
                                                                        int nextProxyRetry =
                                                                                prevLocalProxyRetries
                                                                                        + 1;
                                                                        ep.media.put(
                                                                                "_localProxyRetryCount",
                                                                                nextProxyRetry);
                                                                        if (a.activeEpisode != null
                                                                                && a.activeEpisode
                                                                                                .media
                                                                                        != null) {
                                                                            a.activeEpisode.media
                                                                                    .put(
                                                                                            "_localProxyRetryCount",
                                                                                            nextProxyRetry);
                                                                        }
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    a.resumeAt = preservedResumePos;
                                                                    if (a.playStatus != null) {
                                                                        a.playStatus.setText(
                                                                                "本地代理波动，正在自动重试…");
                                                                    }
                                                                    a.ui.postDelayed(
                                                                            () -> {
                                                                                if (ticket
                                                                                                == a.generation
                                                                                        && sessionId
                                                                                                == a.playbackSessionId
                                                                                        && !a
                                                                                                .isFinishing()) {
                                                                                    playerPage(
                                                                                            a,
                                                                                            s,
                                                                                            v,
                                                                                            ep,
                                                                                            playWhenPrepared);
                                                                                }
                                                                            },
                                                                            300L);
                                                                    return true;
                                                                }
                                                                int prevManifestRefresh =
                                                                        Math.max(
                                                                                ep.media.optInt(
                                                                                        "_manifestRefreshCount",
                                                                                        0),
                                                                                a.activeEpisode
                                                                                                        != null
                                                                                                && a.activeEpisode
                                                                                                                .media
                                                                                                        != null
                                                                                        ? a
                                                                                                .activeEpisode
                                                                                                .media
                                                                                                .optInt(
                                                                                                        "_manifestRefreshCount",
                                                                                                        0)
                                                                                        : 0);
                                                                if (a.activeLine != null
                                                                        && a.activeEpisode != null
                                                                        && !shouldProbeIsoOnPlaybackError(
                                                                                "live"
                                                                                        .equals(
                                                                                                s.key),
                                                                                mp
                                                                                        instanceof
                                                                                        MpvPlayer,
                                                                                what,
                                                                                a.prepared,
                                                                                ep)
                                                                        && TvPlaybackRetryPolicy
                                                                                .shouldRefreshUrlOnManifestMalformed(
                                                                                        "live"
                                                                                                .equals(
                                                                                                        s.key),
                                                                                        what,
                                                                                        prevManifestRefresh)) {
                                                                    try {
                                                                        int nextCnt =
                                                                                prevManifestRefresh
                                                                                        + 1;
                                                                        ep.media.put(
                                                                                "_manifestRefreshCount",
                                                                                nextCnt);
                                                                        ep.media.put(
                                                                                "_freshReResolve",
                                                                                true);
                                                                        if (a.activeEpisode.media
                                                                                != null) {
                                                                            a.activeEpisode.media
                                                                                    .put(
                                                                                            "_manifestRefreshCount",
                                                                                            nextCnt);
                                                                            a.activeEpisode.media
                                                                                    .put(
                                                                                            "_freshReResolve",
                                                                                            true);
                                                                        }
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    a.resumeAt = preservedResumePos;
                                                                    if (a.playStatus != null) {
                                                                        a.playStatus.setText(
                                                                                "播放清单已过期，正在刷新地址…");
                                                                    }
                                                                    final Cms.Line retryLine =
                                                                            a.activeLine;
                                                                    final Cms.Episode retryEp =
                                                                            a.activeEpisode;
                                                                    a.ui.postDelayed(
                                                                            () -> {
                                                                                if (ticket
                                                                                                == a.generation
                                                                                        && sessionId
                                                                                                == a.playbackSessionId
                                                                                        && !a
                                                                                                .isFinishing()) {
                                                                                    resolveWithinPlayRequest(
                                                                                            a, s, v,
                                                                                            retryLine,
                                                                                            retryEp);
                                                                                }
                                                                            },
                                                                            250L);
                                                                    return true;
                                                                }
                                                                if (a.activeLine != null
                                                                        && a.activeEpisode != null
                                                                        && !mp
                                                                                .isUnsupportedDolbyVisionProfile5()
                                                                        && !ep.media.optBoolean(
                                                                                "_dvProfile5Detected")
                                                                        && !shouldProbeIsoOnPlaybackError(
                                                                                "live"
                                                                                        .equals(
                                                                                                s.key),
                                                                                mp
                                                                                        instanceof
                                                                                        MpvPlayer,
                                                                                what,
                                                                                a.prepared,
                                                                                ep)
                                                                        && shouldFreshReResolveOriginalLine(
                                                                                s,
                                                                                a.activeLine,
                                                                                ep,
                                                                                a.prepared,
                                                                                currentPos,
                                                                                a.historyFallbackBookmark,
                                                                                failedHttpStatus)
                                                                        && (a.activeEpisode.media
                                                                                        == null
                                                                                || !a.activeEpisode
                                                                                        .media
                                                                                        .optBoolean(
                                                                                                "_freshReResolve",
                                                                                                false))) {
                                                                    try {
                                                                        ep.media.put(
                                                                                "_freshReResolve",
                                                                                true);
                                                                        if (a.activeEpisode.media
                                                                                != null) {
                                                                            a.activeEpisode.media
                                                                                    .put(
                                                                                            "_freshReResolve",
                                                                                            true);
                                                                        }
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    triggerFreshOriginalLineReResolve(
                                                                            a,
                                                                            ticket,
                                                                            s,
                                                                            v,
                                                                            a.activeLine,
                                                                            a.activeEpisode,
                                                                            ep != null
                                                                                    ? ep.url
                                                                                    : "",
                                                                            preservedResumePos,
                                                                            failedHttpStatus);
                                                                    return true;
                                                                }
                                                                boolean stuckTimeout =
                                                                        what == 1003
                                                                                || mp
                                                                                        .isLastErrorStuckPlayer();
                                                                if (mp instanceof MoviePlayer
                                                                        && shouldUseAudioSoftwareFallback(
                                                                                what,
                                                                                mp
                                                                                        .getLastErrorTrack(),
                                                                                ep.media.optBoolean(
                                                                                        "_audioSoftwareFallback"),
                                                                                false,
                                                                                stuckTimeout,
                                                                                mp
                                                                                        .isUsingFfmpegAudio(),
                                                                                currentPos)) {
                                                                    try {
                                                                        ep.media.put(
                                                                                "_audioSoftwareFallback",
                                                                                true);
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    AppLog.w(
                                                                            "PlaybackController",
                                                                            "audio_sw_fallback"
                                                                                    + " code="
                                                                                    + what
                                                                                    + " track="
                                                                                    + mp
                                                                                            .getLastErrorTrack(),
                                                                            null);
                                                                    a.resumeAt = preservedResumePos;
                                                                    if (a.playStatus != null) {
                                                                        a.playStatus.setText(
                                                                                "音频解码兼容切换中…");
                                                                    }
                                                                    a.ui.post(
                                                                            () -> {
                                                                                if (ticket
                                                                                                == a.generation
                                                                                        && sessionId
                                                                                                == a.playbackSessionId
                                                                                        && !a
                                                                                                .isFinishing()) {
                                                                                    playerPage(
                                                                                            a,
                                                                                            s,
                                                                                            v,
                                                                                            ep,
                                                                                            playWhenPrepared);
                                                                                }
                                                                            });
                                                                    return true;
                                                                }
                                                                if (!"live".equals(s.key)
                                                                        && ((what >= 2000
                                                                                        && what
                                                                                                < 3000)
                                                                                || stuckTimeout)
                                                                        && (currentPos > 0
                                                                                || preservedResumePos
                                                                                        > 0)
                                                                        && a.activeLine != null
                                                                        && a.activeEpisode
                                                                                != null) {
                                                                    int ioRetries =
                                                                            Math.max(
                                                                                    ep.media.optInt(
                                                                                            "_ioReconnectCount",
                                                                                            0),
                                                                                    a.activeEpisode
                                                                                                            .media
                                                                                                    != null
                                                                                            ? a
                                                                                                    .activeEpisode
                                                                                                    .media
                                                                                                    .optInt(
                                                                                                            "_ioReconnectCount",
                                                                                                            0)
                                                                                            : 0);
                                                                    if (ioRetries < 2) {
                                                                        try {
                                                                            ep.media.put(
                                                                                    "_ioReconnectCount",
                                                                                    ioRetries + 1);
                                                                            if (a.activeEpisode
                                                                                            .media
                                                                                    != null) {
                                                                                a.activeEpisode
                                                                                        .media.put(
                                                                                        "_ioReconnectCount",
                                                                                        ioRetries
                                                                                                + 1);
                                                                            }
                                                                        } catch (
                                                                                Exception ignored) {
                                                                        }
                                                                        int targetResumePos =
                                                                                stuckTimeout
                                                                                                && ioRetries
                                                                                                        >= 1
                                                                                        ? Math.max(
                                                                                                0,
                                                                                                preservedResumePos
                                                                                                        - 5000)
                                                                                        : preservedResumePos;
                                                                        a.resumeAt =
                                                                                targetResumePos;
                                                                        a.toast(
                                                                                stuckTimeout
                                                                                        ? "跳转缓冲较慢，正在重新定位续播…"
                                                                                        : "连接波动，正在刷新播放链接并续播…");
                                                                        a.playStatus.setText(
                                                                                stuckTimeout
                                                                                        ? "正在重新定位续播…"
                                                                                        : "连接波动，正在刷新播放链接…");
                                                                        final Cms.Line retryLine =
                                                                                a.activeLine;
                                                                        final Cms.Episode retryEp =
                                                                                a.activeEpisode;
                                                                        final boolean directReopen =
                                                                                stuckTimeout
                                                                                        && ioRetries
                                                                                                == 0
                                                                                        && ep.url
                                                                                                != null
                                                                                        && Cms
                                                                                                .isMedia(
                                                                                                        ep.url);
                                                                        a.ui.postDelayed(
                                                                                () -> {
                                                                                    if (ticket
                                                                                                    == a.generation
                                                                                            && sessionId
                                                                                                    == a.playbackSessionId
                                                                                            && !a
                                                                                                    .isFinishing()) {
                                                                                        if (directReopen) {
                                                                                            playerPage(
                                                                                                    a,
                                                                                                    s,
                                                                                                    v,
                                                                                                    ep,
                                                                                                    playWhenPrepared);
                                                                                        } else {
                                                                                            resolveWithinPlayRequest(
                                                                                                    a,
                                                                                                    s,
                                                                                                    v,
                                                                                                    retryLine,
                                                                                                    retryEp);
                                                                                        }
                                                                                    }
                                                                                },
                                                                                500L);
                                                                        return true;
                                                                    }
                                                                }
                                                                if (mp instanceof SystemPlayer
                                                                        && !ep.media.optBoolean(
                                                                                "_systemErrorFallback")) {
                                                                    try {
                                                                        ep.media.put(
                                                                                "_systemErrorFallback",
                                                                                true);
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    a.resumeAt = preservedResumePos;
                                                                    a.playStatus.setText(
                                                                            "系统播放器不支持该格式，正在切换内置解码内核…");
                                                                    a.ui.post(
                                                                            () -> {
                                                                                if (ticket
                                                                                                == a.generation
                                                                                        && sessionId
                                                                                                == a.playbackSessionId
                                                                                        && !a
                                                                                                .isFinishing()) {
                                                                                    playerPage(
                                                                                            a,
                                                                                            s,
                                                                                            v,
                                                                                            ep,
                                                                                            playWhenPrepared);
                                                                                }
                                                                            });
                                                                    return true;
                                                                }
                                                                if (mp instanceof MpvPlayer
                                                                        && !ep.media.optBoolean(
                                                                                "_mpvFallback")) {
                                                                    boolean autoEnteredMpv =
                                                                            ep.media.optBoolean(
                                                                                            "_dvMpvFallback")
                                                                                    || ep.media
                                                                                            .optBoolean(
                                                                                                    "_autoMpvFallback");
                                                                    try {
                                                                        ep.media.put(
                                                                                "_mpvFallback",
                                                                                true);
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    if (!autoEnteredMpv) {
                                                                        a.resumeAt =
                                                                                preservedResumePos;
                                                                        a.playStatus.setText(
                                                                                "MPV 播放异常，正在切换 Media3"
                                                                                        + " 内核…");
                                                                        a.ui.post(
                                                                                () -> {
                                                                                    if (ticket
                                                                                                    == a.generation
                                                                                            && sessionId
                                                                                                    == a.playbackSessionId)
                                                                                        playerPage(
                                                                                                a,
                                                                                                s,
                                                                                                v,
                                                                                                ep,
                                                                                                playWhenPrepared);
                                                                                });
                                                                        return true;
                                                                    }
                                                                    boolean dvP5Marked =
                                                                            ep.media.optBoolean(
                                                                                    "_dvProfile5Detected");
                                                                    if (dvP5Marked
                                                                            && tryEmbyLegacyTranscodeFallback(
                                                                                    a,
                                                                                    ticket,
                                                                                    sessionId,
                                                                                    s,
                                                                                    v,
                                                                                    ep,
                                                                                    preservedResumePos,
                                                                                    playWhenPrepared)) {
                                                                        return true;
                                                                    }
                                                                    if (!dvP5Marked
                                                                            && !ep.media.optBoolean(
                                                                                    "_systemFallback")
                                                                            && !shouldBlockSystemPlayerFallback(
                                                                                    false,
                                                                                    false,
                                                                                    a.prefs.getInt(
                                                                                            Prefs
                                                                                                    .PLAYER_ENGINE,
                                                                                            0))) {
                                                                        try {
                                                                            ep.media.put(
                                                                                    "_systemFallback",
                                                                                    true);
                                                                        } catch (
                                                                                Exception ignored) {
                                                                        }
                                                                        a.resumeAt =
                                                                                preservedResumePos;
                                                                        a.playStatus.setText(
                                                                                "正在切换至系统硬件播放器…");
                                                                        a.ui.post(
                                                                                () -> {
                                                                                    if (ticket
                                                                                                    == a.generation
                                                                                            && sessionId
                                                                                                    == a.playbackSessionId)
                                                                                        playerPage(
                                                                                                a,
                                                                                                s,
                                                                                                v,
                                                                                                ep,
                                                                                                playWhenPrepared);
                                                                                });
                                                                        return true;
                                                                    }
                                                                }
                                                                boolean isLiveForIso =
                                                                        "live".equals(s.key)
                                                                                || ep.media
                                                                                        .optBoolean(
                                                                                                "live");
                                                                if (shouldFallbackMountedIsoToMpv(
                                                                        isLiveForIso,
                                                                        mp instanceof MpvPlayer,
                                                                        what,
                                                                        ep,
                                                                        MpvPlayer.isAvailable())) {
                                                                    try {
                                                                        ep.media.put(
                                                                                "_autoMpvFallback",
                                                                                true);
                                                                        ep.media.remove(
                                                                                "_softwareFallback");
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    a.resumeAt = preservedResumePos;
                                                                    if (a.playStatus != null) {
                                                                        a.playStatus.setText(
                                                                                "蓝光/DVD 原盘切换 MPV 内核播放…");
                                                                    }
                                                                    a.ui.post(
                                                                            () -> {
                                                                                if (ticket
                                                                                                == a.generation
                                                                                        && sessionId
                                                                                                == a.playbackSessionId
                                                                                        && !a
                                                                                                .isFinishing()) {
                                                                                    playerPage(
                                                                                            a,
                                                                                            s,
                                                                                            v,
                                                                                            ep,
                                                                                            playWhenPrepared);
                                                                                }
                                                                            });
                                                                    return true;
                                                                }
                                                                boolean unsupportedDvP5Early =
                                                                        mp
                                                                                .isUnsupportedDolbyVisionProfile5();
                                                                boolean dvP5AnyMode =
                                                                        unsupportedDvP5Early
                                                                                || ep.media
                                                                                        .optBoolean(
                                                                                                "_dvProfile5Detected");
                                                                if (PlaybackFailure.decoderFallback(
                                                                                what)
                                                                        && (dvP5AnyMode
                                                                                || a.prefs.getInt(
                                                                                                Prefs
                                                                                                        .DECODER_MODE,
                                                                                                0)
                                                                                        == 0)) {
                                                                    boolean unsupportedDvP5 =
                                                                            unsupportedDvP5Early;
                                                                    if (unsupportedDvP5) {
                                                                        try {
                                                                            ep.media.put(
                                                                                    "_dvProfile5Detected",
                                                                                    true);
                                                                        } catch (
                                                                                Exception ignored) {
                                                                        }
                                                                    }
                                                                    boolean dvP5Marked =
                                                                            unsupportedDvP5
                                                                                    || ep.media
                                                                                            .optBoolean(
                                                                                                    "_dvProfile5Detected");
                                                                    JSONObject drmForFallback =
                                                                            ep.media.optJSONObject(
                                                                                    "drm");
                                                                    String drmSchemeForFallback =
                                                                            drmForFallback == null
                                                                                    ? ep.media
                                                                                            .optString(
                                                                                                    "drmScheme",
                                                                                                    "")
                                                                                    : drmForFallback
                                                                                            .optString(
                                                                                                    "scheme",
                                                                                                    drmForFallback
                                                                                                            .optString(
                                                                                                                    "type",
                                                                                                                    ""));
                                                                    if (dvP5Marked
                                                                            && tryEmbyLegacyTranscodeFallback(
                                                                                    a,
                                                                                    ticket,
                                                                                    sessionId,
                                                                                    s,
                                                                                    v,
                                                                                    ep,
                                                                                    preservedResumePos,
                                                                                    playWhenPrepared)) {
                                                                        return true;
                                                                    }
                                                                    if (dvP5Marked
                                                                            && drmSchemeForFallback
                                                                                    .isEmpty()
                                                                            && a.prefs.getInt(
                                                                                            Prefs
                                                                                                    .DECODER_MODE,
                                                                                            0)
                                                                                    != 2
                                                                            && !ep.media.optBoolean(
                                                                                    "_dvGlToneMap")
                                                                            && !ep.media.optBoolean(
                                                                                    "_dvGlFallback")) {
                                                                        try {
                                                                            ep.media.put(
                                                                                    "_dvGlToneMap",
                                                                                    true);
                                                                            ep.media.remove(
                                                                                    "_softwareFallback");
                                                                        } catch (
                                                                                Exception ignored) {
                                                                        }
                                                                        a.resumeAt =
                                                                                preservedResumePos;
                                                                        a.playStatus.setText(
                                                                                "检测到杜比视界 Profile 5，正在启用"
                                                                                        + " GPU 零拷贝色彩映射…");
                                                                        a.ui.post(
                                                                                () -> {
                                                                                    if (ticket
                                                                                                    == a.generation
                                                                                            && sessionId
                                                                                                    == a.playbackSessionId)
                                                                                        playerPage(
                                                                                                a,
                                                                                                s,
                                                                                                v,
                                                                                                ep,
                                                                                                playWhenPrepared);
                                                                                });
                                                                        return true;
                                                                    }
                                                                    if (mp.isDv5GlToneMapActive()) {
                                                                        try {
                                                                            ep.media.put(
                                                                                    "_dvGlFallback",
                                                                                    true);
                                                                        } catch (
                                                                                Exception ignored) {
                                                                        }
                                                                    }
                                                                    if (shouldRouteUnsupportedDvToMpv(
                                                                            dvP5Marked,
                                                                            ep.media.optBoolean(
                                                                                    "_dvMpvFallback"),
                                                                            ep.media.optBoolean(
                                                                                    "_mpvFallback"),
                                                                            drmSchemeForFallback
                                                                                    .isEmpty(),
                                                                            MpvPlayer
                                                                                    .isAvailable())) {
                                                                        try {
                                                                            ep.media.put(
                                                                                    "_dvMpvFallback",
                                                                                    true);
                                                                            ep.media.put(
                                                                                    "_dvToneMapMpv",
                                                                                    true);
                                                                            ep.media.remove(
                                                                                    "_softwareFallback");
                                                                        } catch (
                                                                                Exception ignored) {
                                                                        }
                                                                        a.resumeAt =
                                                                                preservedResumePos;
                                                                        a.playStatus.setText(
                                                                                "检测到杜比视界 Profile 5，正在切换"
                                                                                        + " MPV 色彩映射内核…");
                                                                        a.ui.post(
                                                                                () -> {
                                                                                    if (ticket
                                                                                                    == a.generation
                                                                                            && sessionId
                                                                                                    == a.playbackSessionId)
                                                                                        playerPage(
                                                                                                a,
                                                                                                s,
                                                                                                v,
                                                                                                ep,
                                                                                                playWhenPrepared);
                                                                                });
                                                                        return true;
                                                                    }
                                                                    if (a.prefs.getInt(
                                                                                    Prefs
                                                                                            .DECODER_MODE,
                                                                                    0)
                                                                            != 0) {
                                                                        // Non-auto decoder modes
                                                                        // only run DV5 recovery;
                                                                        // skip generic SW/System
                                                                        // decoder fallbacks.
                                                                    } else if (currentPos >= 5000
                                                                            && !ep.media.optBoolean(
                                                                                    "_hwRetry")
                                                                            && !ep.media.optBoolean(
                                                                                    "_softwareFallback")
                                                                            && !ep.media.optBoolean(
                                                                                    "_systemFallback")
                                                                            && !dvP5Marked) {
                                                                        try {
                                                                            ep.media.put(
                                                                                    "_hwRetry",
                                                                                    true);
                                                                        } catch (
                                                                                Exception ignored) {
                                                                        }
                                                                        a.resumeAt = currentPos;
                                                                        a.playStatus.setText(
                                                                                "解码器波动，正在重新初始化硬件解码…");
                                                                        a.ui.postDelayed(
                                                                                () -> {
                                                                                    if (ticket
                                                                                                    == a.generation
                                                                                            && sessionId
                                                                                                    == a.playbackSessionId
                                                                                            && !a
                                                                                                    .isFinishing()) {
                                                                                        playerPage(
                                                                                                a,
                                                                                                s,
                                                                                                v,
                                                                                                ep,
                                                                                                playWhenPrepared);
                                                                                    }
                                                                                },
                                                                                250L);
                                                                        return true;
                                                                    }
                                                                    if (a.prefs.getInt(
                                                                                    Prefs
                                                                                            .DECODER_MODE,
                                                                                    0)
                                                                            == 0) {
                                                                        boolean skipRedundantSw =
                                                                                TvPlaybackRetryPolicy
                                                                                        .shouldSkipRedundantSoftwareFallback(
                                                                                                mp
                                                                                                        .activeVideoDecoderName(),
                                                                                                a
                                                                                                        .prefs
                                                                                                        .getInt(
                                                                                                                Prefs
                                                                                                                        .DECODER_MODE,
                                                                                                                0),
                                                                                                ep
                                                                                                        .media
                                                                                                        .optBoolean(
                                                                                                                "_softwareFallback"),
                                                                                                mp
                                                                                                                .softFallbackMode()
                                                                                                        == 3);
                                                                        if (!skipRedundantSw
                                                                                && !dvP5Marked) {
                                                                            try {
                                                                                ep.media.put(
                                                                                        "_softwareFallback",
                                                                                        true);
                                                                                ep.media.put(
                                                                                        "_fallbackMode",
                                                                                        mp
                                                                                                .softFallbackMode());
                                                                            } catch (
                                                                                    Exception
                                                                                            ignored) {
                                                                            }
                                                                            a.resumeAt =
                                                                                    preservedResumePos;
                                                                            a.playStatus.setText(
                                                                                    "正在尝试内置软解码…");
                                                                            a.ui.post(
                                                                                    () -> {
                                                                                        if (ticket
                                                                                                        == a.generation
                                                                                                && sessionId
                                                                                                        == a.playbackSessionId)
                                                                                            playerPage(
                                                                                                    a,
                                                                                                    s,
                                                                                                    v,
                                                                                                    ep,
                                                                                                    playWhenPrepared);
                                                                                    });
                                                                            return true;
                                                                        }
                                                                        if (shouldAutoFallbackToMpvBeforeSystem(
                                                                                ep.media.optBoolean(
                                                                                                "_softwareFallback")
                                                                                        || skipRedundantSw,
                                                                                ep.media.optBoolean(
                                                                                        "_autoMpvFallback"),
                                                                                ep.media.optBoolean(
                                                                                        "_mpvFallback"),
                                                                                drmSchemeForFallback
                                                                                        .isEmpty(),
                                                                                MpvPlayer
                                                                                        .isAvailable())) {
                                                                            try {
                                                                                ep.media.put(
                                                                                        "_autoMpvFallback",
                                                                                        true);
                                                                                if (mp
                                                                                                .isDolbyVisionTrackDetected()
                                                                                        || mp
                                                                                                .isHdrVideo()
                                                                                        || dvP5Marked) {
                                                                                    ep.media.put(
                                                                                            "_dvToneMapMpv",
                                                                                            true);
                                                                                }
                                                                                ep.media.remove(
                                                                                        "_softwareFallback");
                                                                            } catch (
                                                                                    Exception
                                                                                            ignored) {
                                                                            }
                                                                            a.resumeAt =
                                                                                    preservedResumePos;
                                                                            a.playStatus.setText(
                                                                                    "正在切换 MPV"
                                                                                            + " 高兼容色彩内核…");
                                                                            a.ui.post(
                                                                                    () -> {
                                                                                        if (ticket
                                                                                                        == a.generation
                                                                                                && sessionId
                                                                                                        == a.playbackSessionId)
                                                                                            playerPage(
                                                                                                    a,
                                                                                                    s,
                                                                                                    v,
                                                                                                    ep,
                                                                                                    playWhenPrepared);
                                                                                    });
                                                                            return true;
                                                                        }
                                                                        if (!ep.media.optBoolean(
                                                                                        "_systemFallback")
                                                                                && !shouldBlockSystemPlayerFallback(
                                                                                        unsupportedDvP5,
                                                                                        dvP5Marked,
                                                                                        a.prefs
                                                                                                .getInt(
                                                                                                        Prefs
                                                                                                                .PLAYER_ENGINE,
                                                                                                        0))) {
                                                                            try {
                                                                                ep.media.put(
                                                                                        "_systemFallback",
                                                                                        true);
                                                                            } catch (
                                                                                    Exception
                                                                                            ignored) {
                                                                            }
                                                                            a.resumeAt =
                                                                                    preservedResumePos;
                                                                            a.playStatus.setText(
                                                                                    "正在切换至系统硬件播放器…");
                                                                            a.ui.post(
                                                                                    () -> {
                                                                                        if (ticket
                                                                                                        == a.generation
                                                                                                && sessionId
                                                                                                        == a.playbackSessionId)
                                                                                            playerPage(
                                                                                                    a,
                                                                                                    s,
                                                                                                    v,
                                                                                                    ep,
                                                                                                    playWhenPrepared);
                                                                                    });
                                                                            return true;
                                                                        }
                                                                    }
                                                                }
                                                                final Runnable
                                                                        continueTerminalError =
                                                                                () -> {
                                                                                    if (tryAdvanceQualityOrLiveStream(
                                                                                            a,
                                                                                            ticket,
                                                                                            s, v,
                                                                                            ep)) {
                                                                                        return;
                                                                                    }
                                                                                    FreshOriginalTarget
                                                                                            next =
                                                                                                    nextLineAfterPlaybackFailure(
                                                                                                            s,
                                                                                                            v,
                                                                                                            a.activeLine,
                                                                                                            a.activeEpisode,
                                                                                                            ep);
                                                                                    if (next
                                                                                            != null) {
                                                                                        a.resumeAt =
                                                                                                preservedResumePos;
                                                                                        a.playStatus
                                                                                                .setText(
                                                                                                        "当前线路异常，正在切换至 "
                                                                                                                + next.line
                                                                                                                        .name
                                                                                                                + "…");
                                                                                        a.ui.post(
                                                                                                () -> {
                                                                                                    if (ticket
                                                                                                                    == a.generation
                                                                                                            && sessionId
                                                                                                                    == a.playbackSessionId) {
                                                                                                        rememberEpisodeOnBackStack(
                                                                                                                a,
                                                                                                                next.line,
                                                                                                                next.episode);
                                                                                                        resolveWithinPlayRequest(
                                                                                                                a,
                                                                                                                s,
                                                                                                                v,
                                                                                                                next.line,
                                                                                                                next.episode);
                                                                                                    }
                                                                                                });
                                                                                        return;
                                                                                    }
                                                                                    if (tryHistoryCrossSourceFailover(
                                                                                            a,
                                                                                            s,
                                                                                            v,
                                                                                            Math
                                                                                                    .max(
                                                                                                            0,
                                                                                                            mp
                                                                                                                    .getCurrentPosition()),
                                                                                            "原片源播放失败")) {
                                                                                        return;
                                                                                    }
                                                                                    stopEmbySession(
                                                                                            a);
                                                                                    clearPendingHistoryMigration(
                                                                                            a);
                                                                                    a.prepared =
                                                                                            false;
                                                                                    a.playing =
                                                                                            false;
                                                                                    updatePlaybackScreenOn(
                                                                                            a,
                                                                                            false);
                                                                                    String failMsg =
                                                                                            mp
                                                                                                            .getFailureMessage(
                                                                                                                    what)
                                                                                                    + "（"
                                                                                                    + what
                                                                                                    + "）";
                                                                                    if (a.playerChrome
                                                                                            != null) {
                                                                                        a
                                                                                                .playerChrome
                                                                                                .setTerminalError(
                                                                                                        failMsg);
                                                                                    } else if (a.playStatus
                                                                                            != null) {
                                                                                        a.playStatus
                                                                                                .setText(
                                                                                                        failMsg);
                                                                                    }
                                                                                    showControls(
                                                                                            a,
                                                                                            true);
                                                                                };
                                                                if (shouldProbeIsoOnPlaybackError(
                                                                        isLiveForIso,
                                                                        mp instanceof MpvPlayer,
                                                                        what,
                                                                        a.prepared,
                                                                        ep)) {
                                                                    try {
                                                                        ep.media.put(
                                                                                MEDIA_KEY_ISO_PROBE_ATTEMPTED,
                                                                                true);
                                                                    } catch (Exception ignored) {
                                                                    }
                                                                    String normProbeUrl = ep.url;
                                                                    if (Cms.isHttp(ep.url)) {
                                                                        try {
                                                                            normProbeUrl =
                                                                                    ProxyAddress
                                                                                            .normalizeMediaHttpUrl(
                                                                                                    Cms
                                                                                                            .normalizeHttp(
                                                                                                                    ep.url));
                                                                        } catch (
                                                                                Exception ignored) {
                                                                            normProbeUrl = ep.url;
                                                                        }
                                                                    }
                                                                    final String probeTarget =
                                                                            normProbeUrl;
                                                                    final Map<String, String>
                                                                            probeHeaders =
                                                                                    Cms
                                                                                            .inheritedHeaders(
                                                                                                    s.api,
                                                                                                    ep.url,
                                                                                                    s.headers);
                                                                    Cms.mergeHeaders(
                                                                            probeHeaders,
                                                                            ep.headers);
                                                                    if (a.playStatus != null) {
                                                                        a.playStatus.setText(
                                                                                "正在识别媒体格式…");
                                                                    }
                                                                    a.pageRequests.add(
                                                                            RequestScope.submit(
                                                                                    PLAYER_RESOLVE,
                                                                                    () -> {
                                                                                        boolean
                                                                                                detectedIso =
                                                                                                        false;
                                                                                        try {
                                                                                            detectedIso =
                                                                                                    BlurayIsoProxy
                                                                                                            .probeIsIsoStream(
                                                                                                                    probeTarget,
                                                                                                                    probeHeaders);
                                                                                        } catch (
                                                                                                Throwable
                                                                                                        ignored) {
                                                                                        }
                                                                                        final
                                                                                        boolean
                                                                                                isIso =
                                                                                                        detectedIso;
                                                                                        a.ui.post(
                                                                                                () -> {
                                                                                                    if (ticket
                                                                                                                    != a.generation
                                                                                                            || sessionId
                                                                                                                    != a.playbackSessionId
                                                                                                            || a.player
                                                                                                                    != ready
                                                                                                            || a
                                                                                                                    .isFinishing()) {
                                                                                                        return;
                                                                                                    }
                                                                                                    if (isIso) {
                                                                                                        try {
                                                                                                            ep
                                                                                                                    .media
                                                                                                                    .put(
                                                                                                                            "_isoHint",
                                                                                                                            true);
                                                                                                            ep
                                                                                                                    .media
                                                                                                                    .remove(
                                                                                                                            "_mpvFallback");
                                                                                                            ep
                                                                                                                    .media
                                                                                                                    .remove(
                                                                                                                            "_autoMpvFallback");
                                                                                                            ep
                                                                                                                    .media
                                                                                                                    .remove(
                                                                                                                            "_systemErrorFallback");
                                                                                                            ep
                                                                                                                    .media
                                                                                                                    .remove(
                                                                                                                            "_softwareFallback");
                                                                                                        } catch (
                                                                                                                Exception
                                                                                                                        ignored) {
                                                                                                        }
                                                                                                        a.resumeAt =
                                                                                                                preservedResumePos;
                                                                                                        if (a.playStatus
                                                                                                                != null) {
                                                                                                            a
                                                                                                                    .playStatus
                                                                                                                    .setText(
                                                                                                                            "检测到蓝光/DVD 原盘镜像，正在挂载正片流…");
                                                                                                        }
                                                                                                        playerPage(
                                                                                                                a,
                                                                                                                s,
                                                                                                                v,
                                                                                                                ep,
                                                                                                                playWhenPrepared);
                                                                                                    } else {
                                                                                                        continueTerminalError
                                                                                                                .run();
                                                                                                    }
                                                                                                });
                                                                                    }));
                                                                    return true;
                                                                }
                                                                continueTerminalError.run();
                                                                return true;
                                                            });
                                                    a.playStatus.setText("正在加载播放…");
                                                    if (ready.getClass() == MoviePlayer.class) {
                                                        ready.setSpeed(
                                                                controls.effectivePlaybackSpeed());
                                                    }
                                                    ready.prepareForForegroundVod(
                                                            playWhenPrepared
                                                                    && a.foreground
                                                                    && !a.isLive()
                                                                    && !a.isCast()
                                                                    && controls
                                                                            .startsFromBeginning());
                                                    if (liveWatchdog == null
                                                            && "live".equals(s.key)) {
                                                        JSONArray liveQs =
                                                                ep.media.optJSONArray("qualities");
                                                        int curQIdx =
                                                                ep.media.optInt("_qualityIdx", 0);
                                                        if (liveQs != null
                                                                && curQIdx + 1 < liveQs.length()) {
                                                            a.ui.postDelayed(
                                                                    () -> {
                                                                        if (ticket == a.generation
                                                                                && sessionId
                                                                                        == a.playbackSessionId
                                                                                && !a.prepared
                                                                                && a.current != null
                                                                                && a.current
                                                                                        .player) {
                                                                            tryAdvanceQualityOrLiveStream(
                                                                                    a, ticket, s, v,
                                                                                    ep);
                                                                        }
                                                                    },
                                                                    7500L);
                                                        }
                                                    }
                                                } catch (Throwable attachErr) {
                                                    if (attachErr instanceof ThreadDeath)
                                                        throw (ThreadDeath) attachErr;
                                                    handleRecoverablePlaybackException(
                                                            a,
                                                            ticket,
                                                            sessionId,
                                                            ready,
                                                            s,
                                                            v,
                                                            ep,
                                                            "uiAttach",
                                                            attachErr);
                                                }
                                            });
                                } catch (Throwable ex) {
                                    AppLog.w("PlaybackController", "player init failed", ex);
                                    safeReleasePlayer(candidate);
                                    BlurayIsoProxy.releaseLeaseIfActive(mountedIsoLease[0]);
                                    a.ui.post(
                                            () -> {
                                                if (ticket == a.generation
                                                        && sessionId == a.playbackSessionId) {
                                                    String failMsg =
                                                            ex
                                                                                    instanceof
                                                                                    BlurayIsoProxy
                                                                                            .BlurayIsoException
                                                                            && ex.getMessage()
                                                                                    != null
                                                                            && !ex.getMessage()
                                                                                    .trim()
                                                                                    .isEmpty()
                                                                    ? ex.getMessage().trim()
                                                                    : a.message(ex);
                                                    if (liveWatchdog != null) {
                                                        liveWatchdog.fail(failMsg);
                                                        return;
                                                    }
                                                    clearPendingHistoryMigration(a);
                                                    if (a.playerChrome != null) {
                                                        a.playerChrome.setTerminalError(failMsg);
                                                    } else if (a.playStatus != null) {
                                                        a.playStatus.setText(failMsg);
                                                    }
                                                    showControls(a, true);
                                                }
                                            });
                                }
                            });
                };
        surface.listen(
                new VideoOutput.Listener() {
                    public void available(Surface value) {
                        activeSurface[0] = value;
                        if (ticket != a.generation || sessionId != a.playbackSessionId) return;
                        if (a.playbackOutputState != null
                                && a.playbackOutputState.sessionId == sessionId) {
                            a.playbackOutputState.onSurfaceAttached(
                                    value == null ? 0 : System.identityHashCode(value),
                                    value != null && value.isValid(),
                                    SystemClock.elapsedRealtime());
                        }
                        if (a.player != null) {
                            final MoviePlayer currentPlayer = a.player;
                            try {
                                if (surface.getWidth() > 0 && surface.getHeight() > 0) {
                                    currentPlayer.setSurfaceSize(
                                            surface.getWidth(), surface.getHeight());
                                }
                                currentPlayer.setSurface(value);
                                currentPlayer.setVideoOutputInvalid(false);
                            } catch (Exception surfaceErr) {
                                handleRecoverablePlaybackException(
                                        a,
                                        ticket,
                                        sessionId,
                                        currentPlayer,
                                        s,
                                        v,
                                        currentPlayerEpisode(a, ep),
                                        "surface.available",
                                        surfaceErr);
                            }
                            return;
                        }
                        launchPlayerInit.run();
                    }

                    public void resized(int width, int height) {
                        if (ticket == a.generation
                                && sessionId == a.playbackSessionId
                                && a.player != null) {
                            final MoviePlayer currentPlayer = a.player;
                            try {
                                currentPlayer.setSurfaceSize(width, height);
                            } catch (Exception resizeErr) {
                                handleRecoverablePlaybackException(
                                        a,
                                        ticket,
                                        sessionId,
                                        currentPlayer,
                                        s,
                                        v,
                                        currentPlayerEpisode(a, ep),
                                        "surface.resized",
                                        resizeErr);
                            }
                        }
                    }

                    public void destroyed() {
                        activeSurface[0] = null;
                        // Detach any parked reusable kernel bound to this destroyed Surface even
                        // if playbackSessionId has already bumped during an in-flight resolve.
                        detachParkedKernelSurface(a);
                        a.preservePlayerSurfaceOnSwitch = false;
                        if (ticket != a.generation || sessionId != a.playbackSessionId) return;
                        if (a.playbackOutputState != null
                                && a.playbackOutputState.sessionId == sessionId) {
                            a.playbackOutputState.onSurfaceDestroyed(SystemClock.elapsedRealtime());
                        }
                        if (a.player != null) {
                            try {
                                if (a.player instanceof MpvPlayer
                                        || a.player instanceof SystemPlayer) {
                                    a.player.setSurface(null);
                                } else {
                                    a.player.setVideoOutputInvalid(true);
                                }
                            } catch (Exception detachErr) {
                                AppLog.w(
                                        "PlaybackController",
                                        "surface.destroyed setSurface(null) failed",
                                        detachErr);
                            }
                        }
                    }
                });
        if (!useSystemBackend) {
            launchPlayerInit.run();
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
        } else if (quiet) {
            showControls(a, false);
        } else {
            a.playbackControls.timeline.requestFocus();
            if ("live".equals(s.key)) showControls(a, false);
        }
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
            pill.animate().cancel();
            pill.setAlpha(1f);
            pill.setVisibility(visible && a.playerLocked ? View.VISIBLE : View.GONE);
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
                        && a.playerChrome.unlockPill.getVisibility() == View.VISIBLE;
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
        if (visible && LiveController.isTvLivePlayback(a)) {
            visible = false;
        }
        if (!visible) finishSeek(a, false);
        if (visible && !progressOnly) {
            a.seekGestureSerial++;
            if (a.playerChrome != null) a.playerChrome.hideLightSeekCapsuleNow();
        }
        if (visible && a.playerChrome != null) a.playerChrome.cancelEpisodeHoldSwitch();
        if (a.miniMode && visible) return;
        if (a.playerLocked && visible) {
            setUnlockButtonVisible(a, true, true);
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
        if (a.playerChrome != null) {
            a.playerChrome.setProgressOnlyMode(visible && progressOnly);
        }
        if (a.playbackControls != null) a.playbackControls.visible(visible);
        if (a.playerChrome != null) a.playerChrome.update();
        if (a.playerOverlay != null) {
            a.playerOverlay.animate().cancel();
            if (visible) {
                a.playerOverlay.setAlpha(1f);
                a.playerOverlay.setTranslationY(0f);
                a.playerOverlay.setVisibility(View.VISIBLE);
                if (changed && !a.reduced && !a.isTvDevice()) {
                    a.playerOverlay.setAlpha(0f);
                    a.playerOverlay.animate().alpha(1f).setDuration(150).start();
                }
            } else {
                if (a.reduced || a.isTvDevice()) {
                    a.playerOverlay.setAlpha(0f);
                    a.playerOverlay.setVisibility(View.GONE);
                } else {
                    long hideDur = 140;
                    UiCompat.startWithEndAction(
                            a.playerOverlay.animate().alpha(0f).setDuration(hideDur),
                            a.playerOverlay,
                            hideDur,
                            () -> {
                                if (!a.controlsVisible && a.playerOverlay != null)
                                    a.playerOverlay.setVisibility(View.GONE);
                            });
                }
                a.root.requestFocus();
            }
        }
        if (visible) {
            if (a.playerChrome != null && a.playerChrome.terminalError && a.isTvDevice()) {
                a.playerChrome.focusPrimaryErrorAction();
            } else if (changed && a.playbackControls != null && a.isTvDevice()) {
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
                            && (a.playbackOutputState == null
                                    || !a.playbackOutputState.reportedStalled)
                            && (a.playerChrome == null || !a.playerChrome.terminalError)
                            && (a.playbackControls == null || !a.playbackControls.dialogOpen))
                        showControls(a, false);
                };
        a.ui.postDelayed(a.hideControls, 5000);
    }

    static final String STALLED_NO_PICTURE_MESSAGE = "检测到视频流未正常出画，请切换播放器内核或输出方式后重试";

    private static void safeReleasePlayer(MoviePlayer mp) {
        if (mp == null) return;
        try {
            mp.release();
        } catch (Exception ignored) {
        }
    }

    private static int safeCurrentPosition(MoviePlayer mp) {
        if (mp == null) return 0;
        try {
            return Math.max(0, mp.getCurrentPosition());
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static boolean safeIsPlaying(MoviePlayer mp) {
        if (mp == null) return false;
        try {
            return mp.isPlaying();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isMpvVoConfigured(MoviePlayer mp, Surface currentSurface) {
        if (!(mp instanceof MpvPlayer)) return false;
        MpvPlayer mpv = (MpvPlayer) mp;
        return currentSurface != null
                ? mpv.isVoConfiguredForSurface(currentSurface)
                : mpv.isVoConfigured();
    }

    /**
     * Pure-JVM production bridge from the 1Hz playback clock into {@link PlayerChrome.OverlayState}
     * so unit tests execute the exact same clock-to-overlay contract as Android runtime.
     */
    static PlaybackOutputState.WatchdogAction stepClockOutputOverlay(
            PlaybackOutputState outputState,
            PlayerChrome.OverlayState overlayState,
            long nowMs,
            boolean foreground,
            boolean mpvVoConfigured,
            boolean prepared) {
        outputState.onForegroundChanged(foreground, nowMs);
        PlaybackOutputState.WatchdogAction action =
                outputState.evaluateWatchdog(nowMs, mpvVoConfigured);
        PlaybackOutputState.UiOverlayMode mode = outputState.resolveOverlayMode(mpvVoConfigured);
        overlayState.applyOutputOverlayMode(mode, STALLED_NO_PICTURE_MESSAGE, prepared);
        return action;
    }

    private static void syncChromeLoadingForOutputState(
            MainActivity a,
            MoviePlayer ready,
            PlaybackOutputState outputState,
            Surface currentSurface) {
        if (a == null || a.playerChrome == null || outputState == null || !a.prepared) return;
        boolean mpvVoOk = isMpvVoConfigured(ready, currentSurface);
        PlaybackOutputState.UiOverlayMode mode = outputState.resolveOverlayMode(mpvVoOk);
        if (a.liveWatchdog != null
                && mode == PlaybackOutputState.UiOverlayMode.RECOVERY_STALLED_ERROR) {
            a.liveWatchdog.fail(STALLED_NO_PICTURE_MESSAGE);
            return;
        }
        a.playerChrome.applyOutputOverlayMode(mode, STALLED_NO_PICTURE_MESSAGE);
        if (mode == PlaybackOutputState.UiOverlayMode.RECOVERY_STALLED_ERROR
                && !a.controlsVisible) {
            showControls(a, true);
        }
    }

    private static void maybeRecordLiveSuccess(
            MainActivity a,
            int ticket,
            int sessionId,
            Cms.Site s,
            Cms.Episode ep,
            MoviePlayer mp,
            PlaybackOutputState outputState,
            Surface activeSurface,
            int w,
            int h,
            boolean[] recordedFlag) {
        if (recordedFlag == null || recordedFlag[0]) return;
        if (a == null || s == null || ep == null || mp == null || outputState == null) return;
        if (!"live".equals(s.key) || a.prefs == null) return;
        if (ep.media != null && ep.media.optBoolean("catchupReplay", false)) return;
        boolean mpvVoOk = mp instanceof MpvPlayer && isMpvVoConfigured(mp, activeSurface);
        boolean outputConfirmed = outputState.shouldRecordLiveSuccess(mpvVoOk);
        if (!outputConfirmed) return;
        if (outputState.videoTrack == PlaybackOutputState.VideoTrackPresence.PRESENT
                && (w <= 0 || h <= 0)) {
            w = mp.getVideoWidth();
            h = mp.getVideoHeight();
            if (w <= 0 || h <= 0) return;
        }
        if (a.privateMode) {
            recordedFlag[0] = true;
            return;
        }
        boolean committed =
                LiveController.commitConfirmedLiveSuccess(
                        a, s, ep, ticket, sessionId, outputConfirmed);
        if (!committed) return;
        recordedFlag[0] = true;
        String updated =
                LiveQualityPolicy.recordStreamSuccess(
                        a.prefs.getString(Prefs.LIVE_STREAM_METRICS, ""),
                        ep.url,
                        Math.max(0, w),
                        Math.max(0, h),
                        (int) Math.max(-1L, mp.getFirstFrameMs()),
                        System.currentTimeMillis());
        a.prefs.edit().putString(Prefs.LIVE_STREAM_METRICS, updated).apply();
    }

    interface AvailabilityCheck {
        boolean isAvailable();
    }

    static final int PRE_PLAYBACK_TRIM_NONE = 0;
    static final int PRE_PLAYBACK_TRIM_SOFT = 1;
    static final int PRE_PLAYBACK_TRIM_FULL = 2;

    static int prePlaybackCacheTrimMode(boolean lowRamDevice, int memoryClassMb) {
        if (lowRamDevice || (memoryClassMb > 0 && memoryClassMb <= 192)) {
            return PRE_PLAYBACK_TRIM_FULL;
        }
        if (memoryClassMb > 0 && memoryClassMb <= 256) {
            return PRE_PLAYBACK_TRIM_SOFT;
        }
        return PRE_PLAYBACK_TRIM_NONE;
    }

    /** Short-circuits fallback flags before probing {@link MpvPlayer#isAvailable()} so engine=0 never loads libmpv. */
    static boolean shouldSelectAutoMpv(
            boolean systemFallback,
            boolean mpvFallback,
            boolean dvMpvFallback,
            boolean autoMpvFallback,
            AvailabilityCheck mpvAvailable) {
        return !systemFallback
                && !mpvFallback
                && (dvMpvFallback || autoMpvFallback)
                && mpvAvailable != null
                && mpvAvailable.isAvailable();
    }

    /** Short-circuits engine/fallback predicates before loading libmpv native libraries. */
    static boolean shouldUseMpvEngine(
            boolean useDv5GlMedia3,
            boolean systemFallback,
            boolean useDecoderFallback,
            boolean mpvFallback,
            String drmScheme,
            int engPref,
            boolean dvMpvFallback,
            boolean autoMpvFallback,
            AvailabilityCheck mpvAvailable) {
        return !useDv5GlMedia3
                && !systemFallback
                && !useDecoderFallback
                && !mpvFallback
                && (drmScheme == null || drmScheme.isEmpty())
                && (engPref == 3 || dvMpvFallback || autoMpvFallback)
                && mpvAvailable != null
                && mpvAvailable.isAvailable();
    }

    private static void handleRecoverablePlaybackException(
            MainActivity a,
            int ticket,
            int sessionId,
            MoviePlayer failedPlayer,
            Cms.Site s,
            Cms.Video v,
            Cms.Episode ep,
            String phase,
            Throwable error) {
        AppLog.w("PlaybackController", "recoverable playback exception at " + phase, error);
        if (a == null
                || ticket != a.generation
                || sessionId != a.playbackSessionId
                || a.isFinishing()) {
            safeReleasePlayer(failedPlayer);
            return;
        }
        if (a.player != null && failedPlayer != null && a.player != failedPlayer) {
            safeReleasePlayer(failedPlayer);
            return;
        }
        int savedPos = safeCurrentPosition(failedPlayer);
        if (savedPos > 0) a.resumeAt = savedPos;
        if (a.player == failedPlayer) {
            a.player = null;
        }
        safeReleasePlayer(failedPlayer);
        a.prepared = false;
        a.playing = false;
        updatePlaybackScreenOn(a, false);
        if (a.liveWatchdog != null) {
            a.liveWatchdog.fail(a.message(error));
            return;
        }
        if (failedPlayer instanceof MpvPlayer
                && !ep.media.optBoolean("_mpvFallback")
                && !ep.media.optBoolean("_dvMpvFallback")
                && !ep.media.optBoolean("_autoMpvFallback")) {
            try {
                ep.media.put("_mpvFallback", true);
            } catch (Exception ignored) {
            }
            if (a.playStatus != null) a.playStatus.setText("MPV 启动异常，正在切换 Media3 内核…");
            a.ui.post(
                    () -> {
                        if (ticket == a.generation
                                && sessionId == a.playbackSessionId
                                && !a.isFinishing()) {
                            playerPage(a, s, v, ep);
                        }
                    });
            return;
        }
        if (failedPlayer instanceof SystemPlayer && !ep.media.optBoolean("_systemErrorFallback")) {
            try {
                ep.media.put("_systemErrorFallback", true);
                ep.media.remove("_systemFallback");
            } catch (Exception ignored) {
            }
            if (a.playStatus != null) a.playStatus.setText("系统播放器异常，正在切换 Media3 内核…");
            a.ui.post(
                    () -> {
                        if (ticket == a.generation
                                && sessionId == a.playbackSessionId
                                && !a.isFinishing()) {
                            playerPage(a, s, v, ep);
                        }
                    });
            return;
        }
        clearPendingHistoryMigration(a);
        if (ep != null && ep.media != null) {
            BlurayIsoProxy.releaseLeaseIfActive(ep.media.optString("_blurayLeaseId", ""));
        }
        String failMsg = "播放器启动异常，请重试或切换内核";
        if (a.playerChrome != null) {
            a.playerChrome.setTerminalError(failMsg);
        } else if (a.playStatus != null) {
            a.playStatus.setText(failMsg);
        }
        showControls(a, true);
    }

    static void clock(
            MainActivity a,
            int ticket,
            int sessionId,
            VideoOutput surface,
            Surface[] activeSurface,
            Cms.Site s,
            Cms.Video v,
            Cms.Episode ep) {
        if (ticket != a.generation
                || sessionId != a.playbackSessionId
                || a.player == null
                || !a.prepared) return;
        final Cms.Episode curEp = currentPlayerEpisode(a, ep);
        updateInMemoryBookmark(a);
        savePlaybackHistory(a, false);
        PlaybackOutputState outputState = a.playbackOutputState;
        if (outputState != null && outputState.sessionId == sessionId) {
            long nowMs = SystemClock.elapsedRealtime();
            Surface curSurface =
                    activeSurface != null && activeSurface.length > 0 ? activeSurface[0] : null;
            boolean mpvVoOk = isMpvVoConfigured(a.player, curSurface);
            boolean uhdOrHdrTv =
                    a.isTvDevice()
                            && a.player != null
                            && (a.player.isHdrVideo()
                                    || a.player.getVideoWidth() >= 3840
                                    || a.player.getVideoHeight() >= 2160);
            outputState.setHighResolutionOrHdr(uhdOrHdrTv);
            outputState.onForegroundChanged(a.foreground, nowMs);
            PlaybackOutputState.WatchdogAction action =
                    outputState.evaluateWatchdog(nowMs, mpvVoOk);
            boolean dvMpvSwDecode =
                    a.player instanceof MpvPlayer && curEp.media.optBoolean("_dvMpvFallback");
            if (action == PlaybackOutputState.WatchdogAction.NONE
                    && a.player instanceof MpvPlayer
                    && ((MpvPlayer) a.player)
                            .checkAndRecoverPlaybackStall(a.foreground, curSurface, nowMs)) {
                action = PlaybackOutputState.WatchdogAction.FALLBACK_ONCE;
            }
            if (action == PlaybackOutputState.WatchdogAction.REBIND_SURFACE && !dvMpvSwDecode) {
                a.blackScreenRecoveryCount++;
                AppLog.w(
                        "PlaybackDiag",
                        "black_screen_rebind session="
                                + sessionId
                                + " attempt="
                                + outputState.recoveryAttempts);
                if (curSurface != null && curSurface.isValid()) {
                    try {
                        if (a.player instanceof MpvPlayer) {
                            outputState.onMpvVoConfigured(
                                    System.identityHashCode(curSurface), false, nowMs);
                        }
                        a.player.setSurface(null);
                        if (surface != null && surface.getWidth() > 0 && surface.getHeight() > 0) {
                            a.player.setSurfaceSize(surface.getWidth(), surface.getHeight());
                        }
                        a.player.setSurface(curSurface);
                    } catch (Exception rebindErr) {
                        handleRecoverablePlaybackException(
                                a,
                                ticket,
                                sessionId,
                                a.player,
                                s,
                                v,
                                curEp,
                                "watchdog.rebind",
                                rebindErr);
                        return;
                    }
                }
            } else if (action == PlaybackOutputState.WatchdogAction.FALLBACK_ONCE) {
                a.blackScreenRecoveryCount++;
                boolean canFallback = false;
                try {
                    if (a.player instanceof MpvPlayer
                            && !dvMpvSwDecode
                            && !curEp.media.optBoolean("_mpvFallback")) {
                        curEp.media.put("_mpvFallback", true);
                        canFallback = true;
                    } else if (!(a.player instanceof MpvPlayer)
                            && !curEp.media.optString("_blurayLeaseId", "").isEmpty()
                            && MpvPlayer.isAvailable()
                            && !curEp.media.optBoolean("_autoMpvFallback")
                            && !curEp.media.optBoolean("_mpvFallback")) {
                        curEp.media.put("_autoMpvFallback", true);
                        canFallback = true;
                    } else if (surface != null
                            && surface.usesSurfaceView()
                            && !dvMpvSwDecode
                            && !curEp.media.optBoolean("_videoOutputFallback")
                            && shouldAllowBlackScreenTextureViewFallback(
                                    a.isTvDevice(),
                                    a.player != null && a.player.isHdrVideo(),
                                    a.player != null ? a.player.getVideoWidth() : 0,
                                    a.player != null ? a.player.getVideoHeight() : 0)) {
                        curEp.media.put("_videoOutputFallback", true);
                        canFallback = true;
                    } else if (a.player instanceof SystemPlayer
                            && !curEp.media.optBoolean("_systemErrorFallback")) {
                        curEp.media.put("_systemErrorFallback", true);
                        curEp.media.remove("_systemFallback");
                        canFallback = true;
                    }
                    curEp.media.put("_blackScreenRecoveryCount", a.blackScreenRecoveryCount);
                } catch (Exception ignored) {
                }
                if (canFallback) {
                    int pos = safeCurrentPosition(a.player);
                    if (pos > 0) a.resumeAt = pos;
                    AppLog.w(
                            "PlaybackDiag",
                            "black_screen_fallback session="
                                    + sessionId
                                    + " count="
                                    + a.blackScreenRecoveryCount);
                    a.toast("检测到视频未出画，正在切换兼容输出续播…");
                    if (a.playStatus != null) a.playStatus.setText("正在切换兼容输出续播…");
                    a.ui.post(
                            () -> {
                                if (ticket == a.generation
                                        && sessionId == a.playbackSessionId
                                        && !a.isFinishing()) {
                                    playerPage(a, s, v, curEp);
                                }
                            });
                    return;
                }
                outputState.markReportedStalled();
                action = PlaybackOutputState.WatchdogAction.REPORT_STALLED;
            }
            syncChromeLoadingForOutputState(a, a.player, outputState, curSurface);
            if (action == PlaybackOutputState.WatchdogAction.REPORT_STALLED) {
                AppLog.w(
                        "PlaybackDiag",
                        "black_screen_stalled session="
                                + sessionId
                                + " state="
                                + outputState.diagnosticStateName());
                showControls(a, true);
            }
        }
        try {
            if (a.embyReporter != null)
                a.embyReporter.update(a.player.getCurrentPosition(), !a.player.isPlaying());
            if (a.fnosReporter != null)
                a.fnosReporter.update(
                        a.player.getCurrentPosition(),
                        a.player.getDuration(),
                        !a.player.isPlaying());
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
            }
            if (a.playerChrome != null) a.playerChrome.update();
        } catch (Exception ignored) {
        }
        a.ui.postDelayed(() -> clock(a, ticket, sessionId, surface, activeSurface, s, v, ep), 1000);
    }

    static void togglePlayback(MainActivity a) {
        if (a.player == null || !a.prepared) return;
        if (a.embyReporter == null
                && a.playbackControls != null
                && a.playbackControls.site != null
                && a.playbackControls.site.api != null
                && a.playbackControls.site.api.startsWith(com.pilipala.emby.EmbyLibrary.PREFIX)) {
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
                observePendingHistoryMigration(a);
                a.player.pause();
                a.playing = false;
                if (a.playbackOutputState != null) {
                    a.playbackOutputState.onPlayStateChanged(
                            false, false, SystemClock.elapsedRealtime());
                }
                savePlaybackHistory(a, true);
                a.playStatus.setText(a.isTvDevice() ? "已暂停 · 按确认继续" : "已暂停 · 双击继续");
            } else {
                if (a.player.getDuration() > 0
                        && a.player.getCurrentPosition() >= a.player.getDuration() - 300) {
                    if (a.playbackControls != null) {
                        a.playbackControls.recordUserSeek(0);
                    } else {
                        notifyPendingHistoryMigrationSeek(a, 0);
                    }
                    a.player.seekTo(0);
                }
                a.player.start();
                a.playing = true;
                observePendingHistoryMigration(a);
                if (a.playbackOutputState != null) {
                    a.playbackOutputState.onPlayStateChanged(
                            true, true, SystemClock.elapsedRealtime());
                }
                a.playStatus.setText(
                        LiveController.isTvLivePlayback(a)
                                ? LiveController.TV_LIVE_PLAY_STATUS
                                : a.isTvDevice()
                                        ? "正在播放 · 确认暂停 · 上下键显示工具条"
                                        : "正在播放 · 双击暂停 · 左右滑快进 · 上下滑调亮度音量");
            }
            if (a.playerChrome != null) a.playerChrome.update();
            if (a.embyReporter != null)
                a.embyReporter.update(a.player.getCurrentPosition(), !a.playing);
            if (a.fnosReporter != null)
                a.fnosReporter.update(
                        a.player.getCurrentPosition(), a.player.getDuration(), !a.playing);
        } catch (Exception error) {
            AppLog.w("PlaybackController", "togglePlayback failed", error);
        }
    }

    /**
     * Pure-JVM policy: in Modern TV Floating Card style with controls collapsed, left/right seek
     * uses ONLY the light directional time capsule without popping the full dock/timeline or moving
     * focus.
     */
    static boolean shouldUseLightSeekCapsule(
            boolean tvDevice, boolean modernTv, boolean controlsVisible, boolean progressOnlyMode) {
        return tvDevice && modernTv && (!controlsVisible || progressOnlyMode);
    }

    static boolean isDedicatedSeekKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                || keyCode == KeyEvent.KEYCODE_MEDIA_REWIND;
    }

    static void beginSeek(MainActivity a, int direction) {
        if (a.player == null || !a.prepared || a.player.getDuration() <= 0 || a.isLive()) return;
        boolean startingNew = !a.seekGesture.active;
        int position = a.seekGesture.active ? a.seekGesture.target : a.player.getCurrentPosition();
        if (startingNew) {
            a.seekStatus = a.playStatus != null ? a.playStatus.getText().toString() : "";
            a.seekLightCapsuleMode =
                    shouldUseLightSeekCapsule(
                            a.isTvDevice(),
                            a.playerChrome != null && a.playerChrome.modernTv,
                            a.controlsVisible,
                            a.playerChrome != null && a.playerChrome.progressOnlyMode);
        } else if (a.playbackControls != null) {
            a.playbackControls.onRemoteSeekDirectionReversed();
        }
        a.seekGestureSerial++;
        if (a.playerChrome != null) {
            a.playerChrome.cancelLightSeekCapsuleHide();
        }
        a.seekGesture.begin(
                direction, position, a.player.getDuration(), SystemClock.uptimeMillis());
        if (!a.seekLightCapsuleMode) {
            showControls(a, true, a.isTvDevice() && !a.controlsVisible);
            if (a.playbackControls != null && a.isTvDevice()) {
                a.playbackControls.timeline.requestFocus();
            }
        }
        previewSeek(a);
        a.ui.removeCallbacks(a.seekPulse);
        a.ui.postDelayed(a.seekPulse, 50);
    }

    static void previewSeek(MainActivity a) {
        if (!a.seekGesture.active) return;
        if (a.playbackControls != null) a.playbackControls.updateRemoteSeekPreview(a.seekGesture);
        if (a.seekLightCapsuleMode) {
            if (a.playerChrome != null) {
                a.playerChrome.showLightSeekCapsule(
                        a.seekGesture.direction,
                        a.seekGesture.target,
                        a.seekGestureSerial,
                        a.generation);
            }
            return;
        }
        if (a.playbackControls == null) return;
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
        finishSeek(a, commit, false);
    }

    private static void finishSeek(MainActivity a, boolean commit, boolean releasedRemoteKey) {
        if (!a.seekGesture.active) return;
        boolean settle =
                releasedRemoteKey && commit && a.isTvDevice() && a.player != null && a.prepared;
        if (!settle && a.playbackControls != null) a.playbackControls.cancelSeekPreview();
        int dir = a.seekGesture.direction;
        a.seekGesture.advance(SystemClock.uptimeMillis());
        int target = a.seekGesture.target;
        a.seekGesture.cancel();
        a.ui.removeCallbacks(a.seekPulse);
        if (commit && a.player != null && a.prepared) {
            if (a.playbackControls != null) a.playbackControls.recordUserSeek(target);
            else notifyPendingHistoryMigrationSeek(a, target);
            a.player.seekTo(target);
            if (settle && a.playbackControls != null) {
                a.playbackControls.settleSeekPreview(target, a.seekGesture.duration);
            }
            if (a.playingBookmark != null) a.playingBookmark.position = Math.max(0, target);
            savePlaybackHistory(a, true);
        }
        boolean light = a.seekLightCapsuleMode;
        int ser = a.seekGestureSerial;
        a.seekLightCapsuleMode = false;
        a.activeSeekKeyCode = 0;
        if (light) {
            if (a.player != null && a.prepared && a.playbackControls != null) {
                int position = commit ? target : a.player.getCurrentPosition();
                int dur = a.player.getDuration();
                a.playbackControls.timeline.setProgress(position);
                if (a.playClock != null) {
                    a.playClock.setText(formatTime(position) + " / " + formatTime(dur));
                }
                if (a.playerChrome != null) {
                    a.playerChrome.updatePlaybackHud(
                            a.playbackControls.displayPosition(position), dur, a.isLive());
                }
            }
            if (a.playerChrome != null) {
                if (commit) {
                    a.playerChrome.showLightSeekCapsule(dir, target, ser, a.generation);
                    a.playerChrome.scheduleLightSeekCapsuleHide(ser, a.generation, 1100L);
                } else {
                    a.playerChrome.hideLightSeekCapsuleNow();
                }
            }
            return;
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
        boolean tvLive = a.isTvDevice() && "live".equals(s.key) && ep.media.optBoolean("live");
        JSONArray qualities = ep.media.optJSONArray("qualities");
        int qIdx =
                tvLive
                        ? LiveQualityPolicy.checkedQualityIndex(
                                ep.media, qualities == null ? 0 : qualities.length())
                        : ep.media.optInt("_qualityIdx", 0);
        JSONObject currentQ = qualities == null ? null : qualities.optJSONObject(qIdx);
        String failedUrl = currentQ == null ? ep.url : currentQ.optString("url", ep.url);
        if ("live".equals(s.key) && a.prefs != null && failedUrl != null && !failedUrl.isEmpty()) {
            String failedMetrics =
                    LiveQualityPolicy.recordStreamFailure(
                            a.prefs.getString(Prefs.LIVE_STREAM_METRICS, ""),
                            failedUrl,
                            System.currentTimeMillis());
            a.prefs.edit().putString(Prefs.LIVE_STREAM_METRICS, failedMetrics).apply();
        }
        JSONArray tried = ep.media.optJSONArray("_liveTried");
        if (tvLive && qIdx >= 0) {
            if (tried == null) tried = new JSONArray();
            tried.put(qIdx);
            try {
                ep.media.put("_liveTried", tried);
            } catch (org.json.JSONException ignored) {
            }
        }
        if (qualities == null) return false;
        int nextIndex = tvLive ? LiveQualityPolicy.nextLiveQuality(ep.media) : qIdx + 1;
        if (nextIndex < 0 || nextIndex >= qualities.length()) return false;
        JSONObject nextQ = qualities.optJSONObject(nextIndex);
        String nextUrl = nextQ != null ? nextQ.optString("url", "") : "";
        if (nextUrl.isEmpty()) return false;
        try {
            ep.media.put("_qualityIdx", nextIndex);
            ep.media.remove("_liveReconnected");
            ep.media.remove("_livePreferredStart");
            ep.media.remove("_liveResolveFailure");
            ep.media.remove("_liveResolveStarted");
            if (tvLive) ep.media.remove("embySession");
            ep.media.remove("_softwareFallback");
            ep.media.remove("_audioSoftwareFallback");
            ep.media.remove("_systemFallback");
            ep.media.remove("_systemErrorFallback");
            ep.media.remove("_mpvFallback");
            ep.media.remove("_dvMpvFallback");
            ep.media.remove("_autoMpvFallback");
            ep.media.remove("_dvToneMapMpv");
            ep.media.remove("_dvProfile5Detected");
            ep.media.remove("_dvGlToneMap");
            ep.media.remove("_dvGlFallback");
            ep.media.remove("_embyTranscodeFallback");
            ep.media.remove("_videoOutputFallback");
            ep.media.remove("_blackScreenRecoveryCount");
            clearBlurayIsoTransientState(ep);
        } catch (Exception ignored) {
        }
        applyCandidateHeaders(s, ep, nextQ);
        if ("live".equals(s.key)) {
            LiveController.onLiveFailoverAdvanced(a, nextIndex);
        }
        if (tvLive && a.liveOsd != null) {
            a.liveOsd.status(
                    "线路 "
                            + LiveQualityPolicy.lineNumberLabel(qIdx)
                            + " 无响应，切换至线路 "
                            + (nextIndex + 1));
            a.liveOsd.restarting();
        }
        final long owner = a.playbackSessionId;
        if (tvLive) {
            a.ui.post(
                    () -> {
                        if (ticket == a.generation && owner == a.playbackSessionId) {
                            LiveController.openLiveLine(a, s, v, ep, nextUrl);
                        }
                    });
            return true;
        }
        if (LiveQualityPolicy.isEmbyLiveUrl(nextUrl)) {
            a.ui.post(
                    () -> {
                        if (ticket == a.generation && owner == a.playbackSessionId) {
                            LiveController.playEmbyLiveAsync(a, s, v, ep, nextUrl);
                        }
                    });
            return true;
        }
        ep.url = LocalProxy.rewrite(nextUrl);
        String qName = nextQ.optString("name", "备用线路");
        if (a.playStatus != null) {
            a.playStatus.setText("正在切换至 " + qName + "…");
        }
        if (a.playerChrome != null) {
            a.playerChrome.resetLoadingSpeedSession();
            a.playerChrome.setLoadingStatus("正在切换至 " + qName + "…", null);
        }
        a.ui.post(
                () -> {
                    if (ticket == a.generation && owner == a.playbackSessionId)
                        playerPage(a, s, v, ep);
                });
        return true;
    }

    static boolean shouldRouteUnsupportedDvToMpv(
            boolean unsupportedDvP5,
            boolean dvMpvAttempted,
            boolean mpvFallback,
            boolean drmEmpty,
            boolean mpvAvailable) {
        return unsupportedDvP5 && !dvMpvAttempted && !mpvFallback && drmEmpty && mpvAvailable;
    }

    static boolean shouldAutoFallbackToMpvBeforeSystem(
            boolean softwareFallbackTried,
            boolean autoMpvAttempted,
            boolean mpvFallback,
            boolean drmEmpty,
            boolean mpvAvailable) {
        return softwareFallbackTried
                && !autoMpvAttempted
                && !mpvFallback
                && drmEmpty
                && mpvAvailable;
    }

    static boolean shouldBlockSystemPlayerFallback(
            boolean unsupportedDvP5, boolean dvProfile5Marked, int enginePref) {
        return unsupportedDvP5 || dvProfile5Marked || enginePref == 1;
    }

    static String resolveEmbySourceEpisodeUrl(Cms.Episode ep, Cms.Episode activeEpisode) {
        if (ep != null
                && ep.url != null
                && ep.url.contains("/Videos/")
                && !ep.url.contains("/127.0.0.1:")) {
            return ep.url.trim();
        }
        if (activeEpisode != null
                && activeEpisode.url != null
                && !activeEpisode.url.trim().isEmpty()) {
            return activeEpisode.url.trim();
        }
        return ep != null && ep.url != null ? ep.url.trim() : "";
    }

    private static boolean tryEmbyLegacyTranscodeFallback(
            final MainActivity a,
            final int ticket,
            final int sessionId,
            final Cms.Site s,
            final Cms.Video v,
            final Cms.Episode ep,
            final int resumePos,
            final boolean playWhenPrepared) {
        if (a == null
                || s == null
                || ep == null
                || ep.media == null
                || s.api == null
                || !s.api.startsWith(com.pilipala.emby.EmbyLibrary.PREFIX)
                || ep.media.optJSONObject("embySession") == null
                || ep.media.optBoolean("_embyTranscodeFallback")
                || ep.media.optBoolean("_embyTranscodeUnavailable")) {
            return false;
        }
        final String origUrl = resolveEmbySourceEpisodeUrl(ep, a.activeEpisode);
        if (origUrl.isEmpty()) return false;
        try {
            ep.media.put("_embyTranscodeFallback", true);
        } catch (Exception ignored) {
        }
        a.resumeAt = resumePos;
        if (a.playStatus != null) {
            a.playStatus.setText("当前电视不支持杜比视界直解，正在请求 Emby 服务器兼容转码…");
        }
        final Cms.Episode templateEp = a.activeEpisode != null ? a.activeEpisode : ep;
        RequestScope.submit(
                PLAYER_RESOLVE,
                () -> {
                    try {
                        SourceEngine eng = a.engine(s);
                        if (eng instanceof QueuedSourceEngine) {
                            eng = ((QueuedSourceEngine) eng).delegate;
                        }
                        if (!(eng instanceof EmbyEngine)) {
                            throw new IllegalStateException("Emby engine unavailable");
                        }
                        JSONObject resp = new JSONObject(((EmbyEngine) eng).playerLegacy(origUrl));
                        JSONObject session = resp.optJSONObject("embySession");
                        String method = session != null ? session.optString("PlayMethod", "") : "";
                        AppLog.i("PlaybackController", "Emby legacy fallback PlayMethod=" + method);
                        if (!"Transcode".equalsIgnoreCase(method)) {
                            throw new IllegalStateException(
                                    "Emby server returned non-transcode PlayMethod=" + method);
                        }
                        Cms.Episode transcoded = pluginEpisode(s, templateEp, resp);
                        if (transcoded == null
                                || transcoded.url == null
                                || transcoded.url.trim().isEmpty()) {
                            throw new IllegalStateException("Emby legacy transcode empty URL");
                        }
                        try {
                            transcoded.media.put("_embyTranscodeFallback", true);
                            transcoded.media.put("_dvProfile5Detected", true);
                            transcoded.media.put("_mpvFallback", true);
                        } catch (Exception ignored) {
                        }
                        a.ui.post(
                                () -> {
                                    if (ticket == a.generation
                                            && sessionId == a.playbackSessionId
                                            && !a.isFinishing()) {
                                        playerPage(a, s, v, transcoded, playWhenPrepared);
                                    }
                                });
                    } catch (Throwable err) {
                        AppLog.w(
                                "PlaybackController", "Emby legacy transcode fallback failed", err);
                        a.ui.post(
                                () -> {
                                    if (ticket != a.generation
                                            || sessionId != a.playbackSessionId
                                            || a.isFinishing()) {
                                        return;
                                    }
                                    try {
                                        ep.media.put("_embyTranscodeUnavailable", true);
                                    } catch (Exception ignored) {
                                    }
                                    if (!ep.media.optBoolean("_dvGlToneMap")
                                            && !ep.media.optBoolean("_dvGlFallback")
                                            && a.prefs.getInt(Prefs.DECODER_MODE, 0) != 2) {
                                        try {
                                            ep.media.put("_dvGlToneMap", true);
                                            ep.media.remove("_softwareFallback");
                                        } catch (Exception ignored) {
                                        }
                                        a.resumeAt = resumePos;
                                        if (a.playStatus != null) {
                                            a.playStatus.setText(
                                                    "Emby 服务器未开启转码，正在启用 GPU 零拷贝杜比视界色彩映射…");
                                        }
                                        playerPage(a, s, v, ep, playWhenPrepared);
                                        return;
                                    }
                                    if (!ep.media.optBoolean("_dvMpvFallback")
                                            && MpvPlayer.isAvailable()) {
                                        try {
                                            ep.media.put("_dvMpvFallback", true);
                                            ep.media.put("_dvToneMapMpv", true);
                                            ep.media.remove("_mpvFallback");
                                            ep.media.remove("_softwareFallback");
                                        } catch (Exception ignored) {
                                        }
                                        a.resumeAt = resumePos;
                                        if (a.playStatus != null) {
                                            a.playStatus.setText(
                                                    "Emby 服务器未开启转码，正在切换 MPV 杜比视界色彩映射…");
                                        }
                                        playerPage(a, s, v, ep, playWhenPrepared);
                                        return;
                                    }
                                    String msg =
                                            "此 Emby 片源为杜比视界 Profile 5，当前电视不支持原生解码且兼容转码不可用，请选择其他清晰度版本";
                                    if (a.playerChrome != null) {
                                        a.playerChrome.setTerminalError(msg);
                                    } else if (a.playStatus != null) {
                                        a.playStatus.setText(msg);
                                    }
                                    showControls(a, true);
                                });
                    }
                });
        return true;
    }

    static void reconnectTvLiveLine(
            MainActivity a, Cms.Site site, Cms.Video video, Cms.Episode episode) {
        JSONArray qualities = episode.media.optJSONArray("qualities");
        JSONObject line =
                qualities == null
                        ? null
                        : qualities.optJSONObject(episode.media.optInt("_qualityIdx", 0));
        String url = line == null ? episode.url : line.optString("url", episode.url);
        LiveController.openLiveLine(a, site, video, episode, url);
    }

    /**
     * Guards TV 4K UHD and HDR hardware streams from auto-downgrading from {@code SurfaceView} to
     * {@code TextureView} during black-screen watchdog recovery: on TV SoCs (MStar/OPPO/Amlogic/
     * MediaTek), {@code TextureView} drops HDR10 hardware dataspace and forces 4K frames through
     * GPU composition, causing severe frame drops (Issue #352).
     */
    static boolean shouldAllowBlackScreenTextureViewFallback(
            boolean tvDevice, boolean hdrVideo, int videoWidth, int videoHeight) {
        if (!tvDevice) return true;
        if (hdrVideo) return false;
        return videoWidth < 3840 && videoHeight < 2160;
    }

    static void showLivePlaybackFailure(MainActivity a, String reason) {
        CrashReportStore.notePlayerState(a, CrashReportStore.ExitPhase.PLAYER_RELEASE);
        if (a.liveWatchdog != null) a.liveWatchdog.stop();
        Cms.Episode activeEp = a.playbackControls != null ? a.playbackControls.resolved : null;
        if (LiveController.handleAutoPlayTerminalFailure(a, activeEp)) {
            return;
        }
        MoviePlayer failed = a.player;
        a.player = null;
        safeReleasePlayer(failed);
        a.prepared = false;
        a.playing = false;
        updatePlaybackScreenOn(a, false);
        stopEmbySession(a);
        stopFnosSession(a);
        clearPendingHistoryMigration(a);
        showControls(a, false);
        if (a.playStatus != null) a.playStatus.setText(reason);
        if (a.liveOsd != null) a.liveOsd.showTerminal(reason);
    }

    static void applyCandidateHeaders(Cms.Site s, Cms.Episode ep, JSONObject qObj) {
        if (ep == null || qObj == null) return;
        clearBlurayIsoTransientState(ep);
        ep.headers.clear();
        if (s != null && !"live".equals(s.key)) {
            ep.headers.putAll(s.headers);
            if (ep.media != null) {
                Object topHeader = ep.media.opt("header");
                if (topHeader instanceof String) {
                    try {
                        topHeader = new JSONObject((String) topHeader);
                    } catch (Throwable ignored) {
                    }
                }
                if (topHeader instanceof JSONObject) {
                    JSONObject topObj = (JSONObject) topHeader;
                    java.util.Iterator<String> topKeys = topObj.keys();
                    while (topKeys.hasNext()) {
                        String tk = topKeys.next();
                        String tv = topObj.optString(tk, "");
                        if (!tv.isEmpty()) ep.headers.put(tk, tv);
                    }
                }
                for (String uaKey : new String[] {"User-Agent", "UA", "ua"}) {
                    String uaVal = ep.media.optString(uaKey, "");
                    if (!uaVal.isEmpty()) ep.headers.put("User-Agent", uaVal);
                }
                for (String refKey : new String[] {"Referer", "referer"}) {
                    String refVal = ep.media.optString(refKey, "");
                    if (!refVal.isEmpty()) ep.headers.put("Referer", refVal);
                }
            }
        }
        JSONObject hs = qObj.optJSONObject("headers");
        if (hs != null) {
            java.util.Iterator<String> keys = hs.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String val = hs.optString(k, "");
                if (!val.isEmpty()) ep.headers.put(k, val);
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
        JSONObject drm = qObj.optJSONObject("drm");
        int candPlayerType = qObj.optInt("playerType", 0);
        String candClick = qObj.optString("click", "").trim();
        try {
            if (!mime.isEmpty()) ep.media.put("mimeType", mime);
            else ep.media.remove("mimeType");
            if (drm != null) ep.media.put("drm", new JSONObject(drm.toString()));
            else ep.media.remove("drm");
            if (candPlayerType > 0) ep.media.put("playerType", candPlayerType);
            else if (s != null && "live".equals(s.key)) ep.media.remove("playerType");
            if (!candClick.isEmpty()) ep.media.put("click", candClick);
            else if (s != null && "live".equals(s.key)) ep.media.remove("click");
        } catch (Exception ignored) {
        }
    }

    static void notifyPendingHistoryMigrationSeek(MainActivity a, int targetPosMs) {
        if (a == null || a.pendingHistoryMigration == null) return;
        if (a.playingBookmark != null
                && !a.pendingHistoryMigration.matchesSavedBookmark(a.playingBookmark)) {
            return;
        }
        a.pendingHistoryMigration.resetProgressBaselineForSeek(
                targetPosMs, safeCurrentPosition(a.player));
    }

    static float safePlaybackSpeed(MoviePlayer player) {
        if (player == null) return 1.0f;
        try {
            float speed = player.getSpeed();
            return (Float.isNaN(speed) || Float.isInfinite(speed) || speed <= 0f) ? 1.0f : speed;
        } catch (Exception ignored) {
            return 1.0f;
        }
    }

    static boolean observePendingHistoryMigration(MainActivity a) {
        if (a == null
                || a.privateMode
                || a.player == null
                || !a.prepared
                || a.playingBookmark == null
                || a.pendingHistoryMigration == null
                || !a.pendingHistoryMigration.matchesSavedBookmark(a.playingBookmark)) {
            return false;
        }
        a.pendingHistoryMigration.syncPlayerSeekGeneration(
                a.player.seekGeneration(),
                a.player.lastSeekTargetMs(),
                a.player.lastSeekPrePosMs());
        int seekTargetMs =
                Math.max(
                        Math.max(0, a.playingBookmark.position),
                        a.playbackControls != null
                                ? Math.max(0, a.playbackControls.pendingResumeMs)
                                : 0);
        return a.pendingHistoryMigration.observePlaybackProgress(
                a.foreground,
                a.playing,
                safeIsPlaying(a.player),
                safeCurrentPosition(a.player),
                seekTargetMs,
                a.player.supportsSeekConfirmation(),
                a.player.isSeekInFlight(),
                safePlaybackSpeed(a.player),
                SystemClock.elapsedRealtime());
    }

    static boolean tryCommitPendingHistoryMigration(MainActivity a, boolean completedInForeground) {
        if (a == null) return false;
        WatchHistory.PendingMigration pending = a.pendingHistoryMigration;
        if (pending == null) return false;
        if (a.privateMode) {
            a.pendingHistoryMigration = null;
            return false;
        }
        if (a.player == null || !a.prepared || a.playingBookmark == null) return false;
        if (!pending.matchesSavedBookmark(a.playingBookmark)) {
            a.pendingHistoryMigration = null;
            return false;
        }
        if (completedInForeground) {
            pending.markCompletedInForeground(a.foreground, a.playing);
        }
        observePendingHistoryMigration(a);
        if (!pending.isProgressConfirmed()) {
            return false;
        }
        updateInMemoryBookmark(a);
        a.lastBookmarkSave = a.playingBookmark.updated;
        final WatchHistory.Entry snapshot = cloneBookmark(a.playingBookmark);
        if (a.prefs == null || !WatchHistory.isValidEntry(snapshot)) {
            return false;
        }
        a.pendingHistoryMigration = null;
        a.deferPlayingBookmarkUntilMigrationCommit = false;
        WatchHistory.enqueueUpsertAndMigrate(a.historyPersistence(), snapshot, pending.oldKey);
        CloudSyncDialog.scheduleAutoPush(a, completedInForeground);
        return true;
    }

    static void savePlaybackHistoryOnPrepared(MainActivity a) {
        if (a == null) return;
        if (a.privateMode) {
            a.pendingHistoryMigration = null;
            return;
        }
        if (a.player == null || !a.prepared || a.playingBookmark == null) return;
        WatchHistory.PendingMigration pending = a.pendingHistoryMigration;
        if (pending != null) {
            if (pending.matchesSavedBookmark(a.playingBookmark)) {
                tryCommitPendingHistoryMigration(a, false);
                return;
            }
            a.pendingHistoryMigration = null;
        }
        if (a.deferPlayingBookmarkUntilMigrationCommit) return;
        updateInMemoryBookmark(a);
        a.lastBookmarkSave = a.playingBookmark.updated;
        final WatchHistory.Entry snapshot = cloneBookmark(a.playingBookmark);
        if (a.prefs == null || snapshot == null) return;
        WatchHistory.enqueueUpsert(a.historyPersistence(), snapshot);
        CloudSyncDialog.scheduleAutoPush(a, false);
    }

    static void savePlaybackHistory(MainActivity a, boolean force) {
        if (a.privateMode) {
            a.pendingHistoryMigration = null;
            return;
        }
        if (a.player == null || !a.prepared || a.playingBookmark == null) return;
        WatchHistory.PendingMigration pending = a.pendingHistoryMigration;
        if (pending != null) {
            if (pending.matchesSavedBookmark(a.playingBookmark)) {
                tryCommitPendingHistoryMigration(a, false);
                return;
            }
            a.pendingHistoryMigration = null;
        }
        if (a.deferPlayingBookmarkUntilMigrationCommit) return;
        updateInMemoryBookmark(a);
        if (a.playingBookmark.position < 1000 && a.playingBookmark.position == 0) return;
        long now = System.currentTimeMillis();
        if (!force && now - a.lastBookmarkSave < DISK_SAVE_INTERVAL_MS) return;
        a.lastBookmarkSave = now;
        final WatchHistory.Entry snapshot = cloneBookmark(a.playingBookmark);
        if (a.prefs != null && snapshot != null) {
            WatchHistory.enqueueUpsert(a.historyPersistence(), snapshot);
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

    static void stopFnosSession(MainActivity a) {
        if (a.fnosReporter == null) return;
        int position = 0;
        int duration = 0;
        try {
            if (a.player != null && a.prepared) {
                position = a.player.getCurrentPosition();
                duration = a.player.getDuration();
            }
        } catch (Exception ignored) {
        }
        a.fnosReporter.stop(position, duration);
        a.fnosReporter = null;
    }

    static void releasePlayer(MainActivity a) {
        releasePlayer(a, false);
    }

    private static void updatePlaybackScreenOn(MainActivity a, boolean wantsPlayback) {
        if (a.playbackLayer != null) {
            a.playbackLayer.setKeepScreenOn(
                    wantsPlayback || !a.prefs.getBoolean(Prefs.TV_PAUSE_SCREENSAVER, true));
        }
    }

    static void releasePlayer(MainActivity a, boolean preserveDanmuScope) {
        a.playbackSessionId++;
        clearArmedSeamlessNext(a);
        if (a.liveWatchdog != null) {
            a.liveWatchdog.stop();
            a.liveWatchdog = null;
        }
        a.playbackOutputState = null;
        if (!preserveDanmuScope) {
            a.preservePlayerSurfaceOnSwitch = false;
            HlsStreamProxy.clearPrefetchCache();
            stopWeb(a);
            a.playRequestSequencer.invalidate();
            if (a.nextEpisodePreloader != null) {
                a.nextEpisodePreloader.cancelAll();
            }
            releaseParkedKernelPlayer(a);
            DanmuOwnership.GLOBAL.clearActiveScope();
            a.activeDanmuContext = null;
            a.activeLine = null;
            a.activeEpisode = null;
            a.pendingLiveAttempt = null;
            a.restoredLiveLine = null;
            a.clearLiveAutoPlayRecovery();
        }
        if (a.markerHost != null) a.markerHost.abort();
        a.seekGestureSerial++;
        a.suppressBackUpAfterSeekCancel = false;
        a.activeSeekKeyCode = 0;
        if (a.playerChrome != null) {
            a.playerChrome.cancelEpisodeHoldSwitch();
            a.playerChrome.hideLightSeekCapsuleNow();
            if (a.playerChrome.loadingSpeedMonitor != null) {
                a.playerChrome.loadingSpeedMonitor.stop();
            }
        }
        finishSeek(a, false);
        if (a.hideLockButton != null) {
            a.ui.removeCallbacks(a.hideLockButton);
            a.hideLockButton = null;
        }
        a.playerLocked = false;
        if (a.touchPlayerGesture != null) {
            a.touchPlayerGesture.detach();
            a.touchPlayerGesture = null;
        }
        if (!preserveDanmuScope && a.playerRootLayoutListener != null && a.root != null) {
            a.root.removeOnLayoutChangeListener(a.playerRootLayoutListener);
            a.playerRootLayoutListener = null;
        }
        LiveController.cancelLiveStep(a);
        a.clearLiveNumber();
        if (!preserveDanmuScope) LiveController.attachLiveOsd(a, false);
        savePlaybackHistory(a, true);
        a.deferPlayingBookmarkUntilMigrationCommit = false;
        stopEmbySession(a);
        stopFnosSession(a);
        a.miniMode = false;
        a.miniDetails = null;
        if (!preserveDanmuScope) {
            VideoOutput.clearPreferredDisplayMode(a);
        }
        if (a.playbackControls != null) a.playbackControls.close();
        a.playbackControls = null;
        a.prepared = false;
        a.playing = false;
        CrashReportStore.notePlayerState(a, CrashReportStore.ExitPhase.PLAYER_RELEASE);
        if (a.player != null) {
            try {
                a.player.release();
            } catch (Exception error) {
                AppLog.w("PlaybackController", "player.release failed", error);
            }
            a.player = null;
        }
        VideoOutput.setWindowHdrMode(a, false);
        if (a.playbackLayer != null) a.playbackLayer.setKeepScreenOn(false);
        BlurayIsoProxy.releaseInactiveLeases(a, "");
    }

    static final String MEDIA_KEY_ISO_PROBE_ATTEMPTED = "_isoProbeAttempted";

    static void clearTransientFallbackFlags(JSONObject media) {
        if (media == null) return;
        media.remove("_mpvFallback");
        media.remove("_mpvIncompatibleDash");
        media.remove("_systemFallback");
        media.remove("_systemErrorFallback");
        media.remove("_fallbackMode");
        media.remove("_videoOutputFallback");
        media.remove("_eofReconnectCount");
        media.remove("_ioReconnectCount");
        media.remove("_manifestRefreshCount");
        media.remove("_localProxyRetryCount");
        media.remove("_hwRetry");
        media.remove("_audioSoftwareFallback");
        media.remove("_dvMpvFallback");
        media.remove("_autoMpvFallback");
        media.remove("_dvToneMapMpv");
        media.remove("_dvProfile5Detected");
        media.remove("_dvGlToneMap");
        media.remove("_dvGlFallback");
        media.remove("_embyTranscodeFallback");
    }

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

    static void clearBlurayIsoTransientState(Cms.Episode ep) {
        if (ep == null || ep.media == null) return;
        String prevLease = ep.media.optString("_blurayLeaseId", "").trim();
        ep.media.remove("_blurayLeaseId");
        ep.media.remove("_isoHint");
        ep.media.remove(MEDIA_KEY_ISO_PROBE_ATTEMPTED);
        if (!prevLease.isEmpty()) {
            BlurayIsoProxy.releaseLeaseIfActive(prevLease);
        }
    }

    static boolean requiresMpvForMountedDiscStream(String preparedUrl) {
        if (preparedUrl == null || preparedUrl.trim().isEmpty()) return false;
        String lowerNoQuery = preparedUrl.trim().split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        if (!lowerNoQuery.contains("/bluray/")) return false;
        return lowerNoQuery.endsWith(".vob")
                || lowerNoQuery.endsWith(".mpg")
                || lowerNoQuery.endsWith(".mpeg");
    }

    static boolean requiresMpvForMountedDisc(String preparedUrl, int primaryVideoCodingType) {
        if (requiresMpvForMountedDiscStream(preparedUrl)) return true;
        return BlurayIsoProxy.isBlurayProxyUrl(preparedUrl)
                && primaryVideoCodingType == BdavM2tsExtractor.STREAM_TYPE_VC1;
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
        return errorWhat == 3001 || errorWhat == 3002 || errorWhat == 3003 || errorWhat == 3004;
    }

    static boolean shouldFallbackMountedIsoToMpv(
            boolean isLive, boolean isMpv, int errorWhat, Cms.Episode ep, boolean mpvAvailable) {
        if (isLive || isMpv || !mpvAvailable || ep == null || ep.media == null) return false;
        if (ep.media.optBoolean("_mpvFallback", false)
                || ep.media.optBoolean("_autoMpvFallback", false)) {
            return false;
        }
        String leaseId = ep.media.optString("_blurayLeaseId", "").trim();
        if (leaseId.isEmpty()) return false;
        return errorWhat == 2000
                || (errorWhat >= 3000 && errorWhat < 4000)
                || PlaybackFailure.decoderFallback(errorWhat);
    }

    static String preparePlayUrl(
            MainActivity a,
            Cms.Site s,
            Cms.Episode ep,
            Map<String, String> mediaHeaders,
            boolean embyActive,
            String[] mountedLeaseOut)
            throws Exception {
        return preparePlayUrl(a, s, ep, mediaHeaders, embyActive, mountedLeaseOut, null);
    }

    static String preparePlayUrl(
            MainActivity a,
            Cms.Site s,
            Cms.Episode ep,
            Map<String, String> mediaHeaders,
            boolean embyActive,
            String[] mountedLeaseOut,
            BlurayIsoProxy.CancelCheck cancelled)
            throws Exception {
        String rawPlayUrl = ep.url;
        if (Cms.isHttp(ep.url)) {
            try {
                rawPlayUrl = ProxyAddress.normalizeMediaHttpUrl(Cms.normalizeHttp(ep.url));
            } catch (Exception ignored) {
                rawPlayUrl = ep.url;
            }
        }
        boolean isLiveStream = ep.media != null && ep.media.optBoolean("live");
        boolean isoTarget = !isLiveStream && BlurayIsoProxy.isIsoTarget(rawPlayUrl, ep);
        boolean isoMountFailed = false;
        if (isoTarget) {
            try {
                BlurayIsoProxy isoProxy = BlurayIsoProxy.shared();
                BlurayIsoProxy.Lease isoLease = isoProxy.open(rawPlayUrl, mediaHeaders, cancelled);
                if (isoLease != null) {
                    if (mountedLeaseOut != null && mountedLeaseOut.length > 0) {
                        mountedLeaseOut[0] = isoLease.id;
                    }
                    if (ep.media != null) {
                        String prevLeaseId = ep.media.optString("_blurayLeaseId", "").trim();
                        if (!prevLeaseId.isEmpty() && !prevLeaseId.equals(isoLease.id)) {
                            isoProxy.releaseLease(prevLeaseId);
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
        String playUrl = rawPlayUrl;
        String declaredMime = MediaOptions.mime(ep.media);
        // Negotiated Emby URLs already carry server session and range semantics.
        boolean proxyVod = !isLiveStream && !embyActive;
        if (proxyVod
                && a != null
                && a.prefs != null
                && a.prefs.getBoolean(Prefs.HLS_PROXY_ENABLED, true)
                && HlsStreamProxy.looksLikeHls(rawPlayUrl, declaredMime)) {
            try {
                SourceController.ensureProxy(a, a.config);
                playUrl =
                        HlsStreamProxy.register(
                                rawPlayUrl,
                                mediaHeaders,
                                a.prefs.getBoolean(Prefs.HLS_AD_STRIP, false));
                if (mediaHeaders != null && ProxyAddress.isInProcessMediaProxy(playUrl)) {
                    mediaHeaders.clear();
                }
            } catch (Exception proxyErr) {
                AppLog.w("PlaybackController", "HLS proxy fallback to direct URL", proxyErr);
            }
        } else if (proxyVod
                && !isoTarget
                && !isoMountFailed
                && !rawPlayUrl.toLowerCase(Locale.ROOT).split("[?#]", 2)[0].endsWith(".iso")
                && a != null
                && !a.privateMode
                && a.prefs != null) {
            int cacheMb = a.prefs.getInt(Prefs.MEDIA_CACHE_MB, 256);
            if (cacheMb > 0 && MediaDiskCache.isCacheableDirectUrl(rawPlayUrl, declaredMime)) {
                try {
                    SourceController.ensureProxy(a, a.config);
                    playUrl =
                            MediaDiskCache.getInstance(a.getCacheDir(), cacheMb)
                                    .register(rawPlayUrl, mediaHeaders);
                    if (mediaHeaders != null && ProxyAddress.isInProcessMediaProxy(playUrl)) {
                        mediaHeaders.clear();
                    }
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

    /**
     * Policy for HUD visibility on TV pause/resume toggle: clicking pause on TV keeps the frame
     * clean without popping up top/bottom toolbars or timeline HUD.
     */
    static boolean shouldShowHudOnPauseToggle(
            boolean tvDevice, boolean controlsAlreadyVisible, boolean nowPlaying) {
        if (!tvDevice) return true;
        return false;
    }

    static boolean dispatchPlaybackKey(MainActivity a, KeyEvent event) {
        if (a.current == null
                || !a.current.player
                || a.miniMode
                || (a.playbackControls != null && a.playbackControls.dialogOpen)) return false;
        if (a.liveOsd != null && a.liveOsd.terminalShowing()) return false;
        if (a.playbackControls != null && a.playbackControls.isFirstPlayGuideShowing()) {
            return a.playbackControls.handleFirstPlayGuideKey(event);
        }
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
        View focus = a.getCurrentFocus();
        if (a.playerChrome != null && a.playerChrome.isErrorCardFocused(focus)) {
            return false;
        }
        if (a.isTvDevice()
                && key == KeyEvent.KEYCODE_DPAD_UP
                && a.playbackControls != null
                && a.playbackControls.markers().open(event)) return true;
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        boolean up = event.getAction() == KeyEvent.ACTION_UP;
        if (key == KeyEvent.KEYCODE_BACK) {
            if (down) {
                if (a.seekGesture.active) {
                    finishSeek(a, false);
                    a.suppressBackUpAfterSeekCancel = true;
                    return true;
                }
                if (a.suppressBackUpAfterSeekCancel) {
                    if (event.getRepeatCount() > 0) {
                        return true;
                    }
                    a.suppressBackUpAfterSeekCancel = false;
                }
            } else if (up && a.suppressBackUpAfterSeekCancel) {
                a.suppressBackUpAfterSeekCancel = false;
                return true;
            }
        }
        boolean dedicatedSeek = isDedicatedSeekKey(key);
        boolean horizontal =
                key == KeyEvent.KEYCODE_DPAD_LEFT
                        || key == KeyEvent.KEYCODE_DPAD_RIGHT
                        || dedicatedSeek;
        if (a.seekGesture.active && !horizontal && down)
            finishSeek(a, key != KeyEvent.KEYCODE_BACK);
        boolean confirm = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER;
        if (confirm
                && (!a.controlsVisible
                        || focus == a.root
                        || a.playbackControls != null && focus == a.playbackControls.timeline)) {
            if (down && event.getRepeatCount() == 0) {
                if (!a.prepared
                        && a.playerChrome != null
                        && a.playerChrome.terminalError
                        && a.playbackControls != null) {
                    a.playbackControls.reload(false);
                    return true;
                }
                boolean wasVisible = a.controlsVisible;
                togglePlayback(a);
                if (shouldShowHudOnPauseToggle(a.isTvDevice(), wasVisible, a.playing)) {
                    showControls(a, true);
                } else {
                    if (wasVisible && !a.playing) {
                        showControls(a, false);
                    } else if (a.playerChrome != null) {
                        a.playerChrome.update();
                    }
                }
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
                        || dedicatedSeek
                        || !a.controlsVisible
                        || focus == a.root
                        || a.playbackControls != null && focus == a.playbackControls.timeline)) {
            int direction =
                    (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_MEDIA_REWIND)
                            ? -1
                            : 1;
            if (down) {
                if ((!a.seekGesture.active && event.getRepeatCount() == 0)
                        || (a.seekGesture.active
                                && a.seekGesture.direction != direction
                                && event.getRepeatCount() == 0)) {
                    a.activeSeekKeyCode = key;
                    beginSeek(a, direction);
                }
            } else if (up
                    && a.seekGesture.active
                    && a.seekGesture.direction == direction
                    && (a.activeSeekKeyCode == 0 || a.activeSeekKeyCode == key)) {
                finishSeek(a, !event.isCanceled(), true);
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || key == KeyEvent.KEYCODE_MEDIA_PLAY
                || key == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (down && event.getRepeatCount() == 0) {
                boolean wasVisible = a.controlsVisible;
                if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        || (key == KeyEvent.KEYCODE_MEDIA_PLAY && !a.playing)
                        || (key == KeyEvent.KEYCODE_MEDIA_PAUSE && a.playing)) togglePlayback(a);
                if (shouldShowHudOnPauseToggle(a.isTvDevice(), wasVisible, a.playing)) {
                    showControls(a, true);
                } else {
                    if (wasVisible && !a.playing) {
                        showControls(a, false);
                    } else if (a.playerChrome != null) {
                        a.playerChrome.update();
                    }
                }
            }
            return true;
        }
        if (a.controlsVisible && down) scheduleHide(a);
        return false;
    }
}
