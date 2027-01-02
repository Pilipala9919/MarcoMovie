package com.pilipala.marcomovie;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;

import java.net.URL;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Small Media3 adapter for the app's existing TV controls. All player access is marshalled to the
 * main looper, including reads made by device instrumentation.
 */
public class MoviePlayer {
    public interface OnPreparedListener {
        void onPrepared(MoviePlayer player);
    }

    public interface OnCompletionListener {
        void onCompletion(MoviePlayer player);
    }

    /** Optional TV marker observer, not a command or a seek request acknowledgement. */
    interface OnSeekPositionListener {
        void position(MoviePlayer player, long actualPosition);
    }

    private OnSeekPositionListener seekPositionListener;

    void setOnSeekPositionListener(OnSeekPositionListener listener) {
        onMain(
                () -> {
                    seekPositionListener = listener;
                    return null;
                });
    }

    protected final void observeSeekPosition(long actualPosition) {
        if (seekPositionListener != null) seekPositionListener.position(this, actualPosition);
    }

    public interface OnVideoSizeChangedListener {
        void onVideoSizeChanged(MoviePlayer player, int width, int height);
    }

    public interface OnErrorListener {
        boolean onError(MoviePlayer player, int what, int extra);
    }

    public interface OnTextTracksChangedListener {
        void onTextTracksChanged();
    }

    public interface OnAudioTracksChangedListener {
        void onAudioTracksChanged();
    }

    public interface OnBufferingListener {
        void onBufferingChanged(boolean buffering);
    }

    private OnTextTracksChangedListener textTracksChangedListener;
    private OnAudioTracksChangedListener audioTracksChangedListener;
    private OnBufferingListener bufferingListener;

    public void setOnTextTracksChangedListener(OnTextTracksChangedListener listener) {
        onMain(
                () -> {
                    textTracksChangedListener = listener;
                    return null;
                });
    }

    public void setOnAudioTracksChangedListener(OnAudioTracksChangedListener listener) {
        onMain(
                () -> {
                    audioTracksChangedListener = listener;
                    return null;
                });
    }

    public void setOnBufferingListener(OnBufferingListener listener) {
        onMain(
                () -> {
                    bufferingListener = listener;
                    return null;
                });
    }

    private volatile boolean bufferingState;

    public boolean isBuffering() {
        return bufferingState;
    }

    protected final void notifyBufferingChanged(final boolean buffering) {
        bufferingState = buffering;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            OnBufferingListener l = bufferingListener;
            if (l != null) l.onBufferingChanged(buffering);
        } else {
            main.post(
                    () -> {
                        OnBufferingListener l = bufferingListener;
                        if (l != null) l.onBufferingChanged(buffering);
                    });
        }
    }

    /** Called by {@link VideoOutput} whenever a video frame is actually presented to screen. */
    public void onSurfaceFramePresented() {}

    /** Called by {@link VideoOutput} or Activity lifecycle when rendering visibility changes. */
    public void onSurfaceVisibilityChanged(boolean visible) {}

    /** Returns {@code true} when live temporal motion frame interpolation is currently active. */
    public boolean isMotionInterpolationActive() {
        return false;
    }

    /** Returns active configured motion interpolation mode (0 = off). */
    public int activeMotionInterpolationMode() {
        return 0;
    }

    private static volatile String sDefaultUserAgent = null;
    private static volatile OkHttpClient sharedMediaHttp;
    private static final long MEDIA_DNS_TTL_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final java.util.concurrent.ConcurrentHashMap<String, CachedDnsEntry>
            MEDIA_DNS_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class CachedDnsEntry {
        final java.util.List<java.net.InetAddress> addresses;
        final long expiresAtNanos;

        CachedDnsEntry(java.util.List<java.net.InetAddress> addresses, long expiresAtNanos) {
            this.addresses = addresses;
            this.expiresAtNanos = expiresAtNanos;
        }
    }

    private static javax.net.SocketFactory createHighThroughputSocketFactory() {
        final javax.net.SocketFactory base = javax.net.SocketFactory.getDefault();
        return new javax.net.SocketFactory() {
            private java.net.Socket tune(java.net.Socket s) {
                if (s != null) {
                    try {
                        s.setReceiveBufferSize(512 * 1024);
                    } catch (Throwable ignored) {
                    }
                    try {
                        s.setTcpNoDelay(true);
                    } catch (Throwable ignored) {
                    }
                }
                return s;
            }

            @Override
            public java.net.Socket createSocket() throws java.io.IOException {
                return tune(base.createSocket());
            }

            @Override
            public java.net.Socket createSocket(String host, int port) throws java.io.IOException {
                return tune(base.createSocket(host, port));
            }

            @Override
            public java.net.Socket createSocket(
                    String host, int port, java.net.InetAddress localHost, int localPort)
                    throws java.io.IOException {
                return tune(base.createSocket(host, port, localHost, localPort));
            }

            @Override
            public java.net.Socket createSocket(java.net.InetAddress host, int port)
                    throws java.io.IOException {
                return tune(base.createSocket(host, port));
            }

            @Override
            public java.net.Socket createSocket(
                    java.net.InetAddress address,
                    int port,
                    java.net.InetAddress localAddress,
                    int localPort)
                    throws java.io.IOException {
                return tune(base.createSocket(address, port, localAddress, localPort));
            }
        };
    }

    static OkHttpClient mediaHttpClient() {
        Cms.ensureApi23RootTrust();
        OkHttpClient existing = sharedMediaHttp;
        if (existing != null) return existing;
        synchronized (MoviePlayer.class) {
            if (sharedMediaHttp == null) {
                okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
                dispatcher.setMaxRequests(64);
                dispatcher.setMaxRequestsPerHost(16);
                sharedMediaHttp =
                        new OkHttpClient.Builder()
                                .dispatcher(dispatcher)
                                .socketFactory(createHighThroughputSocketFactory())
                                .connectTimeout(12, TimeUnit.SECONDS)
                                .readTimeout(30, TimeUnit.SECONDS)
                                .followRedirects(true)
                                .followSslRedirects(true)
                                .retryOnConnectionFailure(true)
                                .connectionPool(new ConnectionPool(32, 5, TimeUnit.MINUTES))
                                .dns(
                                        hostname -> {
                                            if (ProxyAddress.isLoopbackHost(hostname)) {
                                                return okhttp3.Dns.SYSTEM.lookup(hostname);
                                            }
                                            String hostKey =
                                                    hostname == null
                                                            ? ""
                                                            : hostname.trim()
                                                                    .toLowerCase(Locale.ROOT);
                                            long nowNanos = System.nanoTime();
                                            CachedDnsEntry cached =
                                                    hostKey.isEmpty()
                                                            ? null
                                                            : MEDIA_DNS_CACHE.get(hostKey);
                                            if (cached != null
                                                    && nowNanos < cached.expiresAtNanos
                                                    && !cached.addresses.isEmpty()) {
                                                return cached.addresses;
                                            }
                                            java.net.UnknownHostException sysErr = null;
                                            try {
                                                java.util.List<java.net.InetAddress> raw =
                                                        okhttp3.Dns.SYSTEM.lookup(hostname);
                                                java.util.List<java.net.InetAddress> clean =
                                                        new java.util.ArrayList<>(raw.size());
                                                for (java.net.InetAddress addr : raw) {
                                                    if (addr == null
                                                            || addr.isAnyLocalAddress()
                                                            || addr.isLoopbackAddress()
                                                            || addr.isMulticastAddress()) {
                                                        continue;
                                                    }
                                                    byte[] bytes = addr.getAddress();
                                                    if (bytes.length == 4
                                                            && (bytes[0] & 0xff) == 255
                                                            && (bytes[1] & 0xff) == 255
                                                            && (bytes[2] & 0xff) == 255
                                                            && (bytes[3] & 0xff) == 255) {
                                                        continue;
                                                    }
                                                    clean.add(addr);
                                                }
                                                if (!clean.isEmpty()) {
                                                    if (!hostKey.isEmpty()) {
                                                        if (MEDIA_DNS_CACHE.size() > 512) {
                                                            MEDIA_DNS_CACHE.clear();
                                                        }
                                                        MEDIA_DNS_CACHE.put(
                                                                hostKey,
                                                                new CachedDnsEntry(
                                                                        java.util.Collections
                                                                                .unmodifiableList(
                                                                                        clean),
                                                                        nowNanos
                                                                                + MEDIA_DNS_TTL_NANOS));
                                                    }
                                                    return clean;
                                                }
                                            } catch (java.net.UnknownHostException e) {
                                                sysErr = e;
                                            }
                                            java.util.List<java.net.InetAddress> doh =
                                                    Cms.resolveViaDoh(hostname);
                                            if (!doh.isEmpty()) {
                                                if (!hostKey.isEmpty()) {
                                                    if (MEDIA_DNS_CACHE.size() > 512) {
                                                        MEDIA_DNS_CACHE.clear();
                                                    }
                                                    MEDIA_DNS_CACHE.put(
                                                            hostKey,
                                                            new CachedDnsEntry(
                                                                    java.util.Collections
                                                                            .unmodifiableList(doh),
                                                                    nowNanos
                                                                            + MEDIA_DNS_TTL_NANOS));
                                                }
                                                return doh;
                                            }
                                            if (sysErr != null) throw sysErr;
                                            throw new java.net.UnknownHostException(hostname);
                                        })
                                .addNetworkInterceptor(
                                        chain -> {
                                            okhttp3.Request req = chain.request();
                                            String urlStr = req.url().toString();
                                            if (isBilibiliCdnUrl(urlStr)) {
                                                okhttp3.Request.Builder rb = null;
                                                String ref = req.header("Referer");
                                                if (ref == null || ref.trim().isEmpty()) {
                                                    rb = req.newBuilder();
                                                    rb.header(
                                                            "Referer", "https://www.bilibili.com/");
                                                }
                                                String ua = req.header("User-Agent");
                                                if (isGenericAppUserAgent(ua)) {
                                                    if (rb == null) rb = req.newBuilder();
                                                    rb.header("User-Agent", BILI_BROWSER_UA);
                                                }
                                                if (rb != null) req = rb.build();
                                            }
                                            return chain.proceed(req);
                                        })
                                .addInterceptor(
                                        chain -> {
                                            okhttp3.Request req = chain.request();
                                            okhttp3.Response resp = chain.proceed(req);
                                            if (resp.code() == 403
                                                    && !(ProxyAddress.isLoopbackHost(
                                                                    req.url().host())
                                                            && req.url().port()
                                                                    == ProxyAddress.port)) {
                                                String ua = req.header("User-Agent");
                                                if (ua == null
                                                        || ua.isEmpty()
                                                        || ua.startsWith("okhttp/")
                                                        || ua.startsWith("MarcoMovie/")) {
                                                    resp.close();
                                                    okhttp3.Request retry =
                                                            req.newBuilder()
                                                                    .header(
                                                                            "User-Agent",
                                                                            Cms.MOBILE_USER_AGENT)
                                                                    .build();
                                                    return chain.proceed(retry);
                                                }
                                            }
                                            return resp;
                                        })
                                .build();
            }
            return sharedMediaHttp;
        }
    }

    static int safeBufferBytes(long maxHeapBytes) {
        long minBytes = 48L * 1024L * 1024L;
        long maxBytes = 256L * 1024L * 1024L;
        if (maxHeapBytes <= 0L) return (int) minBytes;
        long capInput = maxBytes * 3L;
        long clampedHeap = Math.min(maxHeapBytes, capInput);
        long scaled = (clampedHeap * 45L) / 100L;
        return (int) Math.max(minBytes, Math.min(maxBytes, scaled));
    }

    static boolean isPlatformSoftwareDecoder(String decoderName) {
        if (decoderName == null || decoderName.isEmpty()) return false;
        String lower = decoderName.toLowerCase(Locale.ROOT);
        return lower.startsWith("c2.android.")
                || lower.startsWith("omx.google.")
                || lower.contains("ffmpeg")
                || lower.contains("libvpx")
                || lower.contains("dav1d");
    }

    static String defaultUserAgent(Context context) {
        if (sDefaultUserAgent != null) return sDefaultUserAgent;
        String version = null;
        if (context != null) {
            try {
                version =
                        context.getPackageManager()
                                .getPackageInfo(context.getPackageName(), 0)
                                .versionName;
            } catch (Exception ignored) {
            }
        }
        if (version == null || version.isEmpty() || "未知".equals(version)) {
            version = "0.5.22";
        }
        sDefaultUserAgent = "MarcoMovie/" + version;
        return sDefaultUserAgent;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private ExoPlayer exo;
    private Uri uri;
    private Map<String, String> headers = Collections.emptyMap();
    private OnPreparedListener preparedListener;
    private OnCompletionListener completionListener;
    private OnVideoSizeChangedListener sizeListener;
    private OnErrorListener errorListener;
    private OnHdrChangedListener hdrChangedListener;
    private volatile boolean readySent;
    private boolean unsupportedVideo, hdrVideo, unsupportedDvProfile5;
    private volatile boolean released;
    private int preparation;
    private volatile RequestScope probeScope;
    private long prepareStarted, firstFrameMs = -1;
    private long pendingInitialStartPositionMs = 0L;
    private long appliedInitialStartPositionMs = 0L;
    private final VideoStallWatchdog videoStallWatchdog = new VideoStallWatchdog();
    private final FrozenPlaybackWatchdog frozenPlaybackWatchdog = new FrozenPlaybackWatchdog();

    /**
     * Pure-JVM frozen-clock watchdog detecting mid-playback stalls where Media3 remains in {@code
     * STATE_READY} with {@code playWhenReady == true} (no buffering spinner), yet BOTH playback
     * clock ({@code positionMs}) and video frame output freeze simultaneously (e.g. AudioTrack HAL
     * underrun deadlock or high-bitrate 4K HDR sample queue interleave wedge).
     *
     * <p>Stage 1 ({@link #ACTION_MICRO_FLUSH}) flushes renderers in place at the exact current
     * timestamp after 3 frozen ticks (~3s) so zero dialogue is skipped; Stage 2 ({@link
     * #ACTION_FALLBACK}) escalates to decoder/engine fallback only if the same position stays
     * wedged for another 5 ticks after flushing.
     */
    static final class FrozenPlaybackWatchdog {
        static final int ACTION_NONE = 0;
        static final int ACTION_MICRO_FLUSH = 1;
        static final int ACTION_FALLBACK = 2;
        static final int FREEZE_MICRO_FLUSH_TICKS = 3;
        static final int FREEZE_FALLBACK_TICKS = 5;

        private boolean baselineValid;
        private int lastPositionMs;
        private int lastRenderedFrames;
        private int frozenTicks;
        private boolean microFlushUsedNearSpot;
        private int lastFlushedPositionMs = -1;
        private long lastSampleElapsedMs = -1L;
        private boolean tripped;

        void reset() {
            baselineValid = false;
            lastPositionMs = 0;
            lastRenderedFrames = 0;
            frozenTicks = 0;
            microFlushUsedNearSpot = false;
            lastFlushedPositionMs = -1;
            lastSampleElapsedMs = -1L;
            tripped = false;
        }

        void clearBaseline() {
            baselineValid = false;
            frozenTicks = 0;
            lastSampleElapsedMs = -1L;
        }

        int onTick(
                boolean playing,
                boolean buffering,
                boolean foreground,
                boolean isLive,
                int positionMs,
                int durationMs,
                int renderedFrames) {
            return onTick(
                    playing,
                    buffering,
                    foreground,
                    isLive,
                    positionMs,
                    durationMs,
                    renderedFrames,
                    1.0f,
                    -1L);
        }

        int onTick(
                boolean playing,
                boolean buffering,
                boolean foreground,
                boolean isLive,
                int positionMs,
                int durationMs,
                int renderedFrames,
                float playbackSpeed,
                long nowElapsedMs) {
            if (tripped) return ACTION_NONE;
            if (!playing || buffering || !foreground || isLive || positionMs < 0) {
                clearBaseline();
                return ACTION_NONE;
            }
            if (durationMs > 0 && positionMs >= Math.max(0, durationMs - 1500)) {
                clearBaseline();
                return ACTION_NONE;
            }
            if (!baselineValid) {
                baselineValid = true;
                lastPositionMs = positionMs;
                lastRenderedFrames = renderedFrames;
                frozenTicks = 0;
                lastSampleElapsedMs = nowElapsedMs;
                return ACTION_NONE;
            }
            if (nowElapsedMs >= 0L && lastSampleElapsedMs >= 0L) {
                long dtWallMs = nowElapsedMs - lastSampleElapsedMs;
                if (dtWallMs >= 0L && dtWallMs < 750L) {
                    return ACTION_NONE;
                }
            }
            lastSampleElapsedMs = nowElapsedMs;
            int deltaPos = positionMs - lastPositionMs;
            int deltaFrames = renderedFrames - lastRenderedFrames;
            lastPositionMs = positionMs;
            lastRenderedFrames = renderedFrames;

            if (deltaPos < -250) {
                frozenTicks = 0;
                if (microFlushUsedNearSpot
                        && Math.abs((long) positionMs - (long) lastFlushedPositionMs) >= 15_000L) {
                    microFlushUsedNearSpot = false;
                }
                return ACTION_NONE;
            }
            float effSpeed =
                    (Float.isNaN(playbackSpeed) || playbackSpeed <= 0f) ? 1.0f : playbackSpeed;
            int minAdvanceMs = Math.max(25, Math.round(120f * Math.min(1.0f, effSpeed)));
            if (deltaFrames > 0 || deltaPos > minAdvanceMs) {
                frozenTicks = 0;
                if (microFlushUsedNearSpot
                        && ((positionMs - lastFlushedPositionMs) >= 2000
                                || Math.abs((long) positionMs - (long) lastFlushedPositionMs)
                                        >= 15_000L)) {
                    microFlushUsedNearSpot = false;
                }
                return ACTION_NONE;
            }

            frozenTicks++;
            boolean nearLastFlush =
                    microFlushUsedNearSpot
                            && lastFlushedPositionMs >= 0
                            && Math.abs((long) positionMs - (long) lastFlushedPositionMs) < 15_000L
                            && (positionMs - lastFlushedPositionMs) < 2000;
            if (!nearLastFlush && frozenTicks >= FREEZE_MICRO_FLUSH_TICKS) {
                microFlushUsedNearSpot = true;
                lastFlushedPositionMs = positionMs;
                clearBaseline();
                return ACTION_MICRO_FLUSH;
            }
            if (nearLastFlush && frozenTicks >= FREEZE_FALLBACK_TICKS) {
                tripped = true;
                return ACTION_FALLBACK;
            }
            return ACTION_NONE;
        }
    }

    /**
     * Pure-JVM audio-advancing / zero-rendered-frames watchdog detecting silent hardware MediaCodec
     * surface stalls (e.g. audio clock advancing &ge; 7s while video rendered frame delta stays 0).
     */
    static final class VideoStallWatchdog {
        static final int STALL_ADVANCE_THRESHOLD_MS = 7_000;
        static final int MAX_CONTINUOUS_STEP_MS = 12_000;

        private boolean baselineValid;
        private int lastPositionMs;
        private int lastRenderedFrames;
        private int accumulatedStallMs;
        private boolean tripped;

        void reset() {
            baselineValid = false;
            lastPositionMs = 0;
            lastRenderedFrames = 0;
            accumulatedStallMs = 0;
            tripped = false;
        }

        void clearBaseline() {
            baselineValid = false;
            accumulatedStallMs = 0;
        }

        boolean onTick(
                boolean playing,
                boolean buffering,
                boolean hasVideoTrack,
                boolean foreground,
                int positionMs,
                int renderedFrames) {
            if (tripped) return false;
            if (!playing || buffering || !hasVideoTrack || !foreground || positionMs < 0) {
                clearBaseline();
                return false;
            }
            if (!baselineValid) {
                baselineValid = true;
                lastPositionMs = positionMs;
                lastRenderedFrames = renderedFrames;
                accumulatedStallMs = 0;
                return false;
            }
            if (renderedFrames > lastRenderedFrames) {
                lastPositionMs = positionMs;
                lastRenderedFrames = renderedFrames;
                accumulatedStallMs = 0;
                return false;
            }
            int deltaPos = positionMs - lastPositionMs;
            lastPositionMs = positionMs;
            lastRenderedFrames = renderedFrames;
            if (deltaPos < -250 || deltaPos > MAX_CONTINUOUS_STEP_MS) {
                // Seek or large discontinuity — reset window without tripping.
                accumulatedStallMs = 0;
                return false;
            }
            if (deltaPos > 0) {
                accumulatedStallMs += deltaPos;
                if (accumulatedStallMs >= STALL_ADVANCE_THRESHOLD_MS) {
                    tripped = true;
                    return true;
                }
            }
            return false;
        }

        int accumulatedStallMsForTest() {
            return accumulatedStallMs;
        }
    }

    private String lastError = "";
    private String videoDecoder = "", audioDecoder = "";
    private androidx.media3.exoplayer.upstream.DefaultAllocator loadAllocator;
    private int targetBufferBytes;
    private volatile androidx.media3.common.Format selectedSourceVideoFormat;
    private volatile long liveBandwidthEstimateBps = -1L;
    private volatile long lastVideoOffsetUs = Long.MIN_VALUE;
    private volatile int lastVideoOffsetFrames;
    private volatile int audioOutEncoding = -1;
    private volatile int audioOutSampleRate = -1;
    private volatile int audioOutChannels = -1;
    private volatile boolean audioOutOffload;
    private volatile boolean audioOutTunneling;
    private volatile int audioOutBufferSize = -1;
    private int lastHttpStatus, lastErrorTrack;
    private org.json.JSONObject options = new org.json.JSONObject();
    private DefaultMediaSourceFactory mediaSourceFactory;
    private androidx.media3.datasource.DataSource.Factory subtitleDataSourceFactory;
    private final boolean televisionSubtitles;
    private String mediaMime;
    private boolean hlsFallbackAttempted;
    private final boolean ijkMode;
    private PendingSubtitleMount pendingSubtitleMount;
    private long subtitleMountSeq;

    static final class SubtitleTrackProbe {
        final int groupIndex;
        final int trackIndex;
        final String id;
        final String label;
        final boolean supported;
        final boolean selected;

        SubtitleTrackProbe(
                int groupIndex,
                int trackIndex,
                String id,
                String label,
                boolean supported,
                boolean selected) {
            this.groupIndex = groupIndex;
            this.trackIndex = trackIndex;
            this.id = id == null ? "" : id;
            this.label = label == null ? "" : label;
            this.supported = supported;
            this.selected = selected;
        }
    }

    static final class PendingSubtitleMount {
        final String targetId;
        final String targetLabel;
        final Runnable onMounted;
        boolean cancelled;
        boolean completed;

        PendingSubtitleMount(String targetId, String targetLabel, Runnable onMounted) {
            this.targetId = targetId == null ? "" : targetId;
            this.targetLabel = targetLabel == null ? "" : targetLabel;
            this.onMounted = onMounted;
        }
    }

    enum MountDecision {
        WAIT,
        SELECT_TARGET,
        CONFIRMED_CLEAR_OVERLAY,
        FAILED_GIVE_UP
    }

    static final class MountReconcileResult {
        final MountDecision decision;
        final int groupIndex;
        final int trackIndex;

        MountReconcileResult(MountDecision decision, int groupIndex, int trackIndex) {
            this.decision = decision;
            this.groupIndex = groupIndex;
            this.trackIndex = trackIndex;
        }
    }

    /**
     * Pure-JVM Media3 subtitle mount state machine: never clears the live AI overlay merely because
     * another pre-existing external track or an older same-label track is selected. When {@code
     * targetId} is set, matches EXCLUSIVELY by exact {@code targetId} (never falling back to label)
     * so stale same-label tracks stay in {@link MountDecision#WAIT}, requests {@link
     * MountDecision#SELECT_TARGET} when the target appears unselected, and fires {@link
     * MountDecision#CONFIRMED_CLEAR_OVERLAY} strictly once after Media3 confirms {@code selected ==
     * true} for that exact target.
     */
    static MountReconcileResult reconcilePendingSubtitleMount(
            PendingSubtitleMount pending, java.util.List<SubtitleTrackProbe> textTracks) {
        if (pending == null
                || pending.cancelled
                || pending.completed
                || textTracks == null
                || textTracks.isEmpty()) {
            return new MountReconcileResult(MountDecision.WAIT, -1, -1);
        }
        SubtitleTrackProbe matched = null;
        if (!pending.targetId.isEmpty()) {
            for (SubtitleTrackProbe p : textTracks) {
                if (p != null && pending.targetId.equals(p.id)) {
                    matched = p;
                    break;
                }
            }
        } else if (!pending.targetLabel.isEmpty()) {
            for (SubtitleTrackProbe p : textTracks) {
                if (p != null && pending.targetLabel.equals(p.label)) {
                    matched = p;
                    break;
                }
            }
        }
        if (matched == null) {
            return new MountReconcileResult(MountDecision.WAIT, -1, -1);
        }
        if (matched.selected) {
            pending.completed = true;
            return new MountReconcileResult(
                    MountDecision.CONFIRMED_CLEAR_OVERLAY, matched.groupIndex, matched.trackIndex);
        }
        if (matched.supported) {
            return new MountReconcileResult(
                    MountDecision.SELECT_TARGET, matched.groupIndex, matched.trackIndex);
        }
        pending.completed = true;
        return new MountReconcileResult(
                MountDecision.FAILED_GIVE_UP, matched.groupIndex, matched.trackIndex);
    }

    public interface OnHdrChangedListener {
        void onHdrChanged(boolean hdr);
    }

    public interface SubtitleListener {
        void text(CharSequence text);
    }

    private SubtitleListener subtitleListener;

    public interface CueListener {
        void cues(androidx.media3.common.text.CueGroup group);
    }

    private CueListener cueListener;
    private boolean hasValidVideoSurface;

    public static MoviePlayer createIjk(Context context) {
        return new MoviePlayer(context, true, -1, true);
    }

    public MoviePlayer(Context context) {
        this(context, true, -1, false);
    }

    public MoviePlayer(Context context, int decoderMode) {
        this(context, true, decoderMode, false);
    }

    public MoviePlayer(Context context, int decoderMode, boolean forceIjk) {
        this(context, true, decoderMode, forceIjk);
    }

    protected MoviePlayer(Context context, boolean initializeExo) {
        this(context, initializeExo, -1, false);
    }

    private MoviePlayer(
            Context context, boolean initializeExo, int requestedDecoder, boolean forceIjk) {
        this.context = context.getApplicationContext();
        televisionSubtitles =
                context instanceof MainActivity && ((MainActivity) context).isTvDevice();
        this.ijkMode = forceIjk;
        if (!initializeExo) return;
        onMain(
                () -> {
                    int userDecoder =
                            this.context
                                    .getSharedPreferences(Prefs.FILE, 0)
                                    .getInt(Prefs.DECODER_MODE, 0);
                    int decoderMode =
                            requestedDecoder >= 0
                                    ? requestedDecoder
                                    : (this.ijkMode && userDecoder == 0 ? 3 : userDecoder);
                    DefaultRenderersFactory renderers =
                            new DecoderRenderersFactory(this.context, decoderMode);
                    renderers.setMediaCodecSelector(
                            (mime, secure, tunneling) -> {
                                java.util.List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo>
                                        raw =
                                                new java.util.ArrayList<>(
                                                        androidx.media3.exoplayer.mediacodec
                                                                .MediaCodecUtil.getDecoderInfos(
                                                                mime, secure, tunneling));
                                if (MimeTypes.AUDIO_E_AC3_JOC.equals(mime)) {
                                    for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo eac3 :
                                            androidx.media3.exoplayer.mediacodec.MediaCodecUtil
                                                    .getDecoderInfos(
                                                            MimeTypes.AUDIO_E_AC3,
                                                            secure,
                                                            tunneling)) {
                                        boolean exists = false;
                                        for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo c :
                                                raw) {
                                            if (c.name.equals(eac3.name)) {
                                                exists = true;
                                                break;
                                            }
                                        }
                                        if (!exists) raw.add(eac3);
                                    }
                                }
                                if (mime.startsWith("video/") && decoderMode != 2) {
                                    raw = DecoderRenderersFactory.prioritizeHardwareDecoders(raw);
                                }
                                if (decoderMode == 0 || decoderMode == 3) return raw;
                                java.util.List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo>
                                        selected = new java.util.ArrayList<>();
                                for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo codec :
                                        raw)
                                    if (!mime.startsWith("video/")
                                            || (decoderMode == 2
                                                    ? DecoderRenderersFactory.isSoftwareCodec(codec)
                                                    : (!DecoderRenderersFactory.isSoftwareCodec(
                                                                    codec)
                                                            && codec.hardwareAccelerated)))
                                        selected.add(codec);
                                return selected.isEmpty() ? raw : selected;
                            });
                    int userBufferSec =
                            this.context
                                    .getSharedPreferences(Prefs.FILE, 0)
                                    .getInt(Prefs.BUFFER_SECONDS, 30);
                    int memoryClassMb = 256;
                    boolean lowRamDevice = false;
                    try {
                        android.app.ActivityManager am =
                                (android.app.ActivityManager)
                                        this.context.getSystemService(Context.ACTIVITY_SERVICE);
                        if (am != null) {
                            lowRamDevice =
                                    android.os.Build.VERSION.SDK_INT >= 19 && am.isLowRamDevice();
                            boolean hasLargeHeap =
                                    this.context.getApplicationInfo() != null
                                            && (this.context.getApplicationInfo().flags
                                                            & android.content.pm.ApplicationInfo
                                                                    .FLAG_LARGE_HEAP)
                                                    != 0;
                            memoryClassMb =
                                    resolveEffectiveMemoryClassMb(
                                            am.getMemoryClass(),
                                            am.getLargeMemoryClass(),
                                            hasLargeHeap,
                                            lowRamDevice,
                                            Runtime.getRuntime().maxMemory());
                        }
                    } catch (Throwable ignored) {
                    }
                    LoadControlProfile loadProfile =
                            resolveLoadControlProfile(
                                    memoryClassMb, lowRamDevice, userBufferSec, this.ijkMode);
                    loadAllocator =
                            new androidx.media3.exoplayer.upstream.DefaultAllocator(
                                    true, C.DEFAULT_BUFFER_SEGMENT_SIZE);
                    targetBufferBytes = loadProfile.targetBufferBytes;
                    boolean lowRamOrSmallHeap = lowRamDevice || memoryClassMb <= 128;
                    int backBufferMs = lowRamOrSmallHeap ? 0 : 5_000;
                    exo =
                            new ExoPlayer.Builder(this.context, renderers)
                                    .setVideoChangeFrameRateStrategy(
                                            C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
                                    .setReleaseTimeoutMs(450L)
                                    .setLoadControl(
                                            new ResilientDefaultLoadControl(
                                                    loadAllocator,
                                                    loadProfile,
                                                    backBufferMs,
                                                    lowRamOrSmallHeap))
                                    .setLooper(Looper.getMainLooper())
                                    .build();
                    try {
                        androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters
                                        .Builder
                                trackParams =
                                        new androidx.media3.exoplayer.trackselection
                                                        .DefaultTrackSelector.Parameters.Builder(
                                                        this.context)
                                                .clearViewportSizeConstraints()
                                                .clearVideoSizeConstraints()
                                                .setForceHighestSupportedBitrate(true)
                                                .setExceedRendererCapabilitiesIfNecessary(true)
                                                .setExceedVideoConstraintsIfNecessary(true)
                                                .setExceedAudioConstraintsIfNecessary(true)
                                                .setPreferredTextLanguages(
                                                        "zh-Hans", "zh-CN", "zh", "zho", "chi",
                                                        "zh-Hant", "zh-TW");
                        android.content.SharedPreferences sp =
                                this.context.getSharedPreferences(Prefs.FILE, 0);
                        int audioPrefMode = sp.getInt(Prefs.AUDIO_TRACK_PREFERENCE, 0);
                        if (audioPrefMode == SubtitlePreferenceStore.AUDIO_PREF_CHINESE) {
                            trackParams.setPreferredAudioLanguages(
                                    "zh-Hans", "zh-CN", "zh", "zho", "chi", "cmn");
                        }
                        if (sp.getBoolean(Prefs.PREFER_AAC, false))
                            trackParams.setPreferredAudioMimeTypes(MimeTypes.AUDIO_AAC);
                        if (!this.ijkMode && sp.getBoolean(Prefs.TUNNELED_PLAYBACK, false))
                            trackParams.setTunnelingEnabled(true);
                        exo.setTrackSelectionParameters(trackParams.build());
                        exo.addAnalyticsListener(
                                new androidx.media3.exoplayer.analytics.AnalyticsListener() {
                                    @Override
                                    public void onVideoDecoderInitialized(
                                            EventTime time,
                                            String name,
                                            long completed,
                                            long duration) {
                                        videoDecoder = name;
                                    }

                                    @Override
                                    public void onVideoDecoderReleased(
                                            EventTime time, String name) {
                                        if (name != null && name.equals(videoDecoder)) {
                                            videoDecoder = "";
                                        }
                                    }

                                    @Override
                                    public void onAudioDecoderInitialized(
                                            EventTime time,
                                            String name,
                                            long completed,
                                            long duration) {
                                        audioDecoder = name;
                                    }

                                    @Override
                                    public void onAudioDecoderReleased(
                                            EventTime time, String name) {
                                        if (name != null && name.equals(audioDecoder)) {
                                            audioDecoder = "";
                                        }
                                    }

                                    @Override
                                    public void onVideoInputFormatChanged(
                                            EventTime time,
                                            androidx.media3.common.Format format,
                                            androidx.media3.exoplayer.DecoderReuseEvaluation eval) {
                                        if (format != null) {
                                            selectedSourceVideoFormat = format;
                                        }
                                    }

                                    @Override
                                    public void onAudioTrackInitialized(
                                            EventTime time,
                                            androidx.media3.exoplayer.audio.AudioSink
                                                            .AudioTrackConfig
                                                    config) {
                                        if (config != null) {
                                            audioOutEncoding = config.encoding;
                                            audioOutSampleRate = config.sampleRate;
                                            audioOutChannels =
                                                    Integer.bitCount(config.channelConfig & ~0x03);
                                            audioOutOffload = config.offload;
                                            audioOutTunneling = config.tunneling;
                                            audioOutBufferSize = config.bufferSize;
                                        }
                                    }

                                    @Override
                                    public void onAudioTrackReleased(
                                            EventTime time,
                                            androidx.media3.exoplayer.audio.AudioSink
                                                            .AudioTrackConfig
                                                    config) {
                                        audioOutEncoding = -1;
                                        audioOutSampleRate = -1;
                                        audioOutChannels = -1;
                                        audioOutOffload = false;
                                        audioOutTunneling = false;
                                        audioOutBufferSize = -1;
                                    }

                                    @Override
                                    public void onVideoFrameProcessingOffset(
                                            EventTime time,
                                            long totalProcessingOffsetUs,
                                            int frameCount) {
                                        if (frameCount > 0) {
                                            lastVideoOffsetUs = totalProcessingOffsetUs;
                                            lastVideoOffsetFrames = frameCount;
                                        }
                                    }

                                    @Override
                                    public void onBandwidthEstimate(
                                            EventTime time,
                                            int totalLoadTimeMs,
                                            long totalBytesLoaded,
                                            long bitrateEstimate) {
                                        if (bitrateEstimate > 0L) {
                                            liveBandwidthEstimateBps = bitrateEstimate;
                                        }
                                    }

                                    @Override
                                    public void onRenderedFirstFrame(
                                            EventTime time, Object output, long renderTimeMs) {
                                        firstFrameMs =
                                                android.os.SystemClock.elapsedRealtime()
                                                        - prepareStarted;
                                        notifyCurrentVideoSizeIfValid();
                                    }
                                });
                        exo.addListener(
                                new Player.Listener() {
                                    @Override
                                    public void onPositionDiscontinuity(
                                            Player.PositionInfo oldPosition,
                                            Player.PositionInfo newPosition,
                                            int reason) {
                                        if (!released
                                                && (reason == Player.DISCONTINUITY_REASON_SEEK
                                                        || reason
                                                                == Player
                                                                        .DISCONTINUITY_REASON_SEEK_ADJUSTMENT))
                                            observeSeekPosition(newPosition.positionMs);
                                    }

                                    @Override
                                    public void onPlaybackStateChanged(int state) {
                                        if (released) return;
                                        notifyBufferingChanged(state == Player.STATE_BUFFERING);
                                        if (state == Player.STATE_READY && !unsupportedVideo) {
                                            if (!readySent
                                                    && appliedInitialStartPositionMs > 0L
                                                    && exo != null) {
                                                long liveDur = exo.getDuration();
                                                if (liveDur > 0L
                                                        && liveDur != C.TIME_UNSET
                                                        && appliedInitialStartPositionMs
                                                                >= Math.max(
                                                                        1000L, liveDur - 1000L)) {
                                                    appliedInitialStartPositionMs = 0L;
                                                    exo.seekTo(0L);
                                                }
                                            }
                                            if (!readySent) {
                                                readySent = true;
                                                notifyCurrentVideoSizeIfValid();
                                                if (preparedListener != null)
                                                    preparedListener.onPrepared(MoviePlayer.this);
                                            }
                                            // If a pending subtitle mount failed to prepare (e.g.
                                            // suppressed prepare error on dead URL/file),
                                            // STATE_READY
                                            // proves MergingMediaPeriod finished without that
                                            // target
                                            // track; release the pending mount so listeners never
                                            // wedge.
                                            if (pendingSubtitleMount != null && exo != null) {
                                                boolean foundTarget = false;
                                                boolean anyText = false;
                                                String wantId = pendingSubtitleMount.targetId;
                                                for (androidx.media3.common.Tracks.Group g :
                                                        exo.getCurrentTracks().getGroups()) {
                                                    if (g.getType() != C.TRACK_TYPE_TEXT
                                                            || g.length == 0) continue;
                                                    anyText = true;
                                                    for (int ti = 0; ti < g.length; ti++) {
                                                        androidx.media3.common.Format tf =
                                                                g.getTrackFormat(ti);
                                                        if (tf != null
                                                                && !wantId.isEmpty()
                                                                && wantId.equals(tf.id)
                                                                && g.isTrackSupported(ti)) {
                                                            foundTarget = true;
                                                            break;
                                                        }
                                                    }
                                                }
                                                if (!foundTarget) {
                                                    pendingSubtitleMount.completed = true;
                                                    pendingSubtitleMount = null;
                                                    if (anyText
                                                            && textTracksChangedListener != null) {
                                                        textTracksChangedListener
                                                                .onTextTracksChanged();
                                                    }
                                                }
                                            }
                                        } else if (state == Player.STATE_ENDED
                                                && completionListener != null)
                                            completionListener.onCompletion(MoviePlayer.this);
                                    }

                                    @Override
                                    public void onTracksChanged(
                                            androidx.media3.common.Tracks tracks) {
                                        boolean video = false,
                                                supported = false,
                                                hasText = false,
                                                hasAudio = false;
                                        boolean detectedHdr = false, detectedDvP5 = false;
                                        java.util.List<androidx.media3.common.Tracks.Group>
                                                textGroups = new java.util.ArrayList<>();
                                        java.util.List<SubtitleTrackProbe> textProbes =
                                                new java.util.ArrayList<>();
                                        for (androidx.media3.common.Tracks.Group group :
                                                tracks.getGroups())
                                            if (group.getType() == C.TRACK_TYPE_TEXT
                                                    && group.length > 0) {
                                                hasText = true;
                                                int gIdx = textGroups.size();
                                                textGroups.add(group);
                                                for (int ti = 0; ti < group.length; ti++) {
                                                    androidx.media3.common.Format tf =
                                                            group.getTrackFormat(ti);
                                                    textProbes.add(
                                                            new SubtitleTrackProbe(
                                                                    gIdx,
                                                                    ti,
                                                                    tf != null ? tf.id : "",
                                                                    tf != null ? tf.label : "",
                                                                    group.isTrackSupported(ti),
                                                                    group.isTrackSelected(ti)));
                                                }
                                            } else if (group.getType() == C.TRACK_TYPE_AUDIO
                                                    && group.length > 0) {
                                                hasAudio = true;
                                            } else if (group.getType() == C.TRACK_TYPE_VIDEO) {
                                                video = true;
                                                supported |=
                                                        group.isSupported(true)
                                                                || group.isSelected();
                                                for (int i = 0; i < group.length; i++) {
                                                    androidx.media3.common.Format f =
                                                            group.getTrackFormat(i);
                                                    if (DecoderRenderersFactory
                                                            .isDolbyVisionProfile5(f)) {
                                                        detectedDvP5 = true;
                                                    }
                                                    if (group.isTrackSelected(i)
                                                            && (androidx.media3.common.ColorInfo
                                                                            .isTransferHdr(
                                                                                    f.colorInfo)
                                                                    || MimeTypes.VIDEO_DOLBY_VISION
                                                                            .equals(
                                                                                    f.sampleMimeType))) {
                                                        detectedHdr = true;
                                                    }
                                                }
                                            }
                                        boolean pendingMountInFlight = false;
                                        if (hasText && pendingSubtitleMount != null) {
                                            PendingSubtitleMount pm = pendingSubtitleMount;
                                            MountReconcileResult rec =
                                                    reconcilePendingSubtitleMount(pm, textProbes);
                                            if (rec.decision == MountDecision.SELECT_TARGET
                                                    && rec.groupIndex >= 0
                                                    && rec.groupIndex < textGroups.size()
                                                    && exo != null) {
                                                androidx.media3.common.Tracks.Group targetGroup =
                                                        textGroups.get(rec.groupIndex);
                                                androidx.media3.common.TrackSelectionParameters
                                                                .Builder
                                                        tb =
                                                                exo.getTrackSelectionParameters()
                                                                        .buildUpon()
                                                                        .clearOverridesOfType(
                                                                                C.TRACK_TYPE_TEXT)
                                                                        .setTrackTypeDisabled(
                                                                                C.TRACK_TYPE_TEXT,
                                                                                false)
                                                                        .addOverride(
                                                                                new androidx.media3
                                                                                        .common
                                                                                        .TrackSelectionOverride(
                                                                                        targetGroup
                                                                                                .getMediaTrackGroup(),
                                                                                        rec.trackIndex));
                                                exo.setTrackSelectionParameters(tb.build());
                                                pendingMountInFlight = true;
                                            } else if (rec.decision
                                                    == MountDecision.CONFIRMED_CLEAR_OVERLAY) {
                                                pendingSubtitleMount = null;
                                                if (pm.onMounted != null && !pm.cancelled) {
                                                    pm.onMounted.run();
                                                }
                                            } else if (rec.decision
                                                    == MountDecision.FAILED_GIVE_UP) {
                                                pendingSubtitleMount = null;
                                            } else {
                                                pendingMountInFlight = true;
                                            }
                                        }
                                        if (hasText
                                                && !pendingMountInFlight
                                                && textTracksChangedListener != null) {
                                            textTracksChangedListener.onTextTracksChanged();
                                        }
                                        if (hasAudio && audioTracksChangedListener != null) {
                                            audioTracksChangedListener.onAudioTracksChanged();
                                        }
                                        if (hdrVideo != detectedHdr) {
                                            hdrVideo = detectedHdr;
                                            if (hdrChangedListener != null) {
                                                hdrChangedListener.onHdrChanged(hdrVideo);
                                            }
                                        }
                                        if (video && !supported && !unsupportedVideo) {
                                            unsupportedVideo = true;
                                            unsupportedDvProfile5 = detectedDvP5;
                                            lastError = "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED";
                                            lastErrorTrack = C.TRACK_TYPE_VIDEO;
                                            exo.pause();
                                            if (errorListener != null)
                                                errorListener.onError(
                                                        MoviePlayer.this,
                                                        PlaybackException
                                                                .ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                                                        0);
                                        }
                                    }

                                    @Override
                                    public void onVideoSizeChanged(VideoSize size) {
                                        if (!released && sizeListener != null) {
                                            int[] dims =
                                                    VideoAspectPolicy.effectiveDisplaySize(
                                                            size.width,
                                                            size.height,
                                                            size.pixelWidthHeightRatio,
                                                            size.unappliedRotationDegrees);
                                            sizeListener.onVideoSizeChanged(
                                                    MoviePlayer.this, dims[0], dims[1]);
                                        }
                                    }

                                    @Override
                                    public void onPlayerError(PlaybackException error) {
                                        if (released) return;
                                        if (!hlsFallbackAttempted
                                                && uri != null
                                                && mediaSourceFactory != null) {
                                            String scheme = uri.getScheme();
                                            if ("http".equalsIgnoreCase(scheme)
                                                    || "https".equalsIgnoreCase(scheme)) {
                                                String epName =
                                                        options != null
                                                                ? options.optString(
                                                                        "_episodeName", "")
                                                                : "";
                                                if ((error.errorCode
                                                                        == PlaybackException
                                                                                .ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                                                                || error.errorCode
                                                                        == PlaybackException
                                                                                .ERROR_CODE_PARSING_CONTAINER_MALFORMED)
                                                        && shouldRetryAsHlsFallback(
                                                                mediaMime, epName, uri)) {
                                                    hlsFallbackAttempted = true;
                                                    mediaMime = MimeTypes.APPLICATION_M3U8;
                                                    try {
                                                        exo.setMediaSource(playbackSource(uri));
                                                        exo.prepare();
                                                        return;
                                                    } catch (Exception ignored) {
                                                    }
                                                } else if ((ijkMode
                                                                || options.optBoolean(
                                                                        "live", false))
                                                        && MimeTypes.APPLICATION_M3U8
                                                                .equalsIgnoreCase(mediaMime)
                                                        && (error.errorCode
                                                                        == PlaybackException
                                                                                .ERROR_CODE_PARSING_MANIFEST_MALFORMED
                                                                || error.errorCode
                                                                        == PlaybackException
                                                                                .ERROR_CODE_PARSING_CONTAINER_MALFORMED)) {
                                                    hlsFallbackAttempted = true;
                                                    mediaMime = null;
                                                    try {
                                                        exo.setMediaSource(playbackSource(uri));
                                                        exo.prepare();
                                                        return;
                                                    } catch (Exception ignored) {
                                                    }
                                                }
                                            }
                                        }
                                        lastError = error.getErrorCodeName();
                                        lastErrorTrack =
                                                error
                                                                instanceof
                                                                androidx.media3.exoplayer
                                                                        .ExoPlaybackException
                                                        ? (((androidx.media3.exoplayer
                                                                                                .ExoPlaybackException)
                                                                                        error)
                                                                                .rendererFormat
                                                                        == null
                                                                ? C.TRACK_TYPE_UNKNOWN
                                                                : MimeTypes.getTrackType(
                                                                        ((androidx.media3.exoplayer
                                                                                                .ExoPlaybackException)
                                                                                        error)
                                                                                .rendererFormat
                                                                                .sampleMimeType))
                                                        : C.TRACK_TYPE_UNKNOWN;
                                        lastHttpStatus = 0;
                                        for (Throwable cause = error;
                                                cause != null;
                                                cause = cause.getCause())
                                            if (cause
                                                    instanceof
                                                    androidx.media3.datasource.HttpDataSource
                                                            .InvalidResponseCodeException) {
                                                lastHttpStatus =
                                                        ((androidx.media3.datasource.HttpDataSource
                                                                                .InvalidResponseCodeException)
                                                                        cause)
                                                                .responseCode;
                                                break;
                                            }
                                        if (errorListener != null)
                                            errorListener.onError(
                                                    MoviePlayer.this, error.errorCode, 0);
                                    }

                                    @Override
                                    public void onCues(androidx.media3.common.text.CueGroup group) {
                                        if (cueListener != null) cueListener.cues(group);
                                        if (subtitleListener != null) {
                                            StringBuilder text = new StringBuilder();
                                            for (androidx.media3.common.text.Cue cue : group.cues)
                                                if (cue.text != null) {
                                                    if (text.length() > 0) text.append('\n');
                                                    text.append(cue.text);
                                                }
                                            subtitleListener.text(text);
                                        }
                                    }
                                });
                    } catch (Throwable initErr) {
                        try {
                            exo.release();
                        } catch (Throwable ignored) {
                        }
                        exo = null;
                        throw initErr;
                    }
                    return null;
                });
    }

    public void configureDefaultAudio() {
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            setAudioAttributes(
                    new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build());
        }
    }

    void bindSubtitles(final SubtitleOverlayView view, final SubtitleListener textCallback) {
        setCuesListener(
                group -> {
                    if (view != null) {
                        view.setCues(group.cues);
                    }
                    if (textCallback != null) {
                        textCallback.text(
                                group.cues.isEmpty() ? "" : String.valueOf(group.cues.get(0).text));
                    }
                });
        onMain(
                () -> {
                    if (released || exo == null) return null;
                    try {
                        androidx.media3.common.text.CueGroup cur = exo.getCurrentCues();
                        if (cur != null) {
                            if (view != null) {
                                view.setCues(cur.cues);
                            }
                            if (textCallback != null) {
                                textCallback.text(
                                        cur.cues.isEmpty()
                                                ? ""
                                                : String.valueOf(cur.cues.get(0).text));
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return null;
                });
    }

    public void setAudioAttributes(android.media.AudioAttributes attributes) {
        onMain(
                () -> {
                    check();
                    exo.setAudioAttributes(
                            new androidx.media3.common.AudioAttributes.Builder()
                                    .setUsage(attributes.getUsage())
                                    .setContentType(attributes.getContentType())
                                    .build(),
                            true);
                    return null;
                });
    }

    public void setDataSource(Context unused, Uri uri, Map<String, String> headers) {
        onMain(
                () -> {
                    check();
                    this.uri = uri;
                    this.headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
                    return null;
                });
    }

    public void setSurface(Surface surface) {
        onMain(
                () -> {
                    check();
                    hasValidVideoSurface = surface != null && surface.isValid();
                    frozenPlaybackWatchdog.clearBaseline();
                    videoStallWatchdog.clearBaseline();
                    exo.setVideoSurface(surface);
                    return null;
                });
    }

    public void setSurfaceSize(int width, int height) {}

    public void setAspectMode(int mode) {
        final int scalingMode =
                mode == VideoAspectPolicy.MODE_CROP
                        ? C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                        : C.VIDEO_SCALING_MODE_SCALE_TO_FIT;
        onMain(
                () -> {
                    if (released || exo == null) return null;
                    try {
                        exo.setVideoScalingMode(scalingMode);
                    } catch (Throwable ignored) {
                    }
                    return null;
                });
    }

    public void setOnPreparedListener(OnPreparedListener listener) {
        onMain(
                () -> {
                    preparedListener = listener;
                    return null;
                });
    }

    public void setOnCompletionListener(OnCompletionListener listener) {
        onMain(
                () -> {
                    completionListener = listener;
                    return null;
                });
    }

    public void setOnVideoSizeChangedListener(OnVideoSizeChangedListener listener) {
        onMain(
                () -> {
                    sizeListener = listener;
                    notifyCurrentVideoSizeIfValid();
                    return null;
                });
    }

    private void notifyCurrentVideoSizeIfValid() {
        if (released || exo == null || sizeListener == null) return;
        VideoSize size = exo.getVideoSize();
        if (size == null) return;
        int[] dims =
                VideoAspectPolicy.effectiveDisplaySize(
                        size.width,
                        size.height,
                        size.pixelWidthHeightRatio,
                        size.unappliedRotationDegrees);
        if (dims[0] > 0 && dims[1] > 0) {
            sizeListener.onVideoSizeChanged(MoviePlayer.this, dims[0], dims[1]);
        }
    }

    public void setOnErrorListener(OnErrorListener listener) {
        onMain(
                () -> {
                    errorListener = listener;
                    return null;
                });
    }

    public void setOnHdrChangedListener(OnHdrChangedListener listener) {
        if (exo == null) return;
        onMain(
                () -> {
                    hdrChangedListener = listener;
                    if (listener != null && hdrVideo) {
                        listener.onHdrChanged(true);
                    }
                    return null;
                });
    }

    public boolean isHdrVideo() {
        if (exo == null) return false;
        return onMain(
                () -> {
                    if (released) return false;
                    if (hdrVideo) return true;
                    androidx.media3.common.Format vf = exo.getVideoFormat();
                    return vf != null
                            && (androidx.media3.common.ColorInfo.isTransferHdr(vf.colorInfo)
                                    || MimeTypes.VIDEO_DOLBY_VISION.equals(vf.sampleMimeType));
                });
    }

    public boolean isUnsupportedDolbyVisionProfile5() {
        if (exo == null) return false;
        return onMain(() -> unsupportedDvProfile5);
    }

    /**
     * Whether this backend passes native HDR PQ/HLG/DV buffers directly through its SurfaceView.
     * Tone-mapped GLES renderers (such as {@link MpvPlayer} under {@code gpu-context=android}
     * OpenGL ES) output sRGB/BT.709 and override this to {@code false} so the Activity window does
     * not enter {@code COLOR_MODE_HDR} on top of already tone-mapped video.
     */
    public boolean outputsHdrSurface() {
        return true;
    }

    public String activeVideoMimeType() {
        if (exo == null) return "";
        return onMain(
                () -> {
                    if (released) return "";
                    androidx.media3.common.Format vf = exo.getVideoFormat();
                    return vf != null && vf.sampleMimeType != null ? vf.sampleMimeType : "";
                });
    }

    private static final java.util.regex.Pattern DV_WORD_PATTERN =
            java.util.regex.Pattern.compile("(?i)(?:^|[^a-z0-9])dv(?:$|[^a-z0-9])");
    private static final java.util.regex.Pattern HDR_WORD_PATTERN =
            java.util.regex.Pattern.compile("(?i)(?:^|[^a-z0-9])hdr(?:$|[^a-z0-9])");

    /**
     * Detects when a pure Dolby Vision (typically Netflix Profile 5 IPT-PQ-C2) netdisk source is
     * being played via an H.264 cloud-transcoded fallback stream, which commonly bakes green/purple
     * color distortion into the transcoded frames because server-side transcoders omit Profile 5
     * IPT reshaping. Hybrid DV+HDR10 streams carry an HDR10 base layer and are excluded.
     */
    static boolean looksLikeTranscodedDolbyVisionColorRisk(
            String episodeName, String lineName, String actualVideoMime) {
        if (actualVideoMime == null || actualVideoMime.isEmpty()) return false;
        String mimeLower = actualVideoMime.toLowerCase(Locale.ROOT);
        if (!mimeLower.contains("avc") && !mimeLower.contains("h264")) return false;
        String meta =
                ((episodeName == null ? "" : episodeName)
                                + " "
                                + (lineName == null ? "" : lineName))
                        .toLowerCase(Locale.ROOT)
                        .trim();
        if (meta.isEmpty()) return false;
        boolean mentionsDv =
                meta.contains("杜比视界")
                        || meta.contains("dolby vision")
                        || meta.contains("dolby.vision")
                        || meta.contains("dovi")
                        || DV_WORD_PATTERN.matcher(meta).find();
        if (!mentionsDv) return false;
        boolean mentionsHdrBase =
                meta.contains("hdr10")
                        || meta.contains("hdr+")
                        || meta.contains("dv.hdr")
                        || meta.contains("dv+hdr")
                        || meta.contains("hdr.dv")
                        || meta.contains("hdr+dv")
                        || HDR_WORD_PATTERN.matcher(meta).find();
        return !mentionsHdrBase;
    }

    public void setOptions(org.json.JSONObject metadata) {
        onMain(
                () -> {
                    options = new org.json.JSONObject(metadata.toString());
                    return null;
                });
    }

    static final int PROBE_BUDGET_MS = MediaContentProbe.BUDGET_MS;
    static final int PROBE_MAX_BYTES = MediaContentProbe.MAX_BYTES;

    private static Map<String, String> sanitizeHeadersForAddress(
            Uri address, Map<String, String> sourceHeaders) {
        return ProxyAddress.sanitizeLoopbackHeaders(
                address != null ? address.getHost() : null, sourceHeaders);
    }

    public boolean isStandardMedia3Engine() {
        return exo != null && !ijkMode && !released;
    }

    public long getAppliedInitialStartPositionMs() {
        return appliedInitialStartPositionMs;
    }

    /**
     * Zero-teardown hot episode transition on the existing {@link ExoPlayer} and bound {@link
     * Surface}: stops the outgoing {@code MediaSource} while holding the last video frame on the
     * hardware surface (zero black flash) and starts buffering {@code nextUri} directly at {@code
     * initialStartPositionMs} (e.g. post-intro timestamp).
     */
    public boolean hotTransitionToEpisode(
            final Uri nextUri,
            final Map<String, String> nextHeaders,
            final org.json.JSONObject nextOptions,
            final long initialStartPositionMs) {
        if (!isStandardMedia3Engine() || nextUri == null) {
            return false;
        }
        return onMain(
                () -> {
                    if (released || exo == null || ijkMode) {
                        return false;
                    }
                    try {
                        this.uri = nextUri;
                        this.headers =
                                nextHeaders == null
                                        ? Collections.<String, String>emptyMap()
                                        : Collections.unmodifiableMap(
                                                new LinkedHashMap<>(nextHeaders));
                        this.options =
                                nextOptions == null
                                        ? new org.json.JSONObject()
                                        : new org.json.JSONObject(nextOptions.toString());
                        this.pendingInitialStartPositionMs = Math.max(0L, initialStartPositionMs);
                        this.appliedInitialStartPositionMs = 0L;
                        this.unsupportedVideo = false;
                        this.unsupportedDvProfile5 = false;
                        this.hdrVideo = false;
                        this.lastError = "";
                        this.lastHttpStatus = 0;
                        this.activeAppAiTrackId = "";
                        if (pendingSubtitleMount != null) {
                            pendingSubtitleMount.cancelled = true;
                            pendingSubtitleMount = null;
                        }
                        try {
                            exo.stop();
                        } catch (Throwable ignored) {
                        }
                        exo.setPlayWhenReady(true);
                        dispatchPrepareLocked();
                        return true;
                    } catch (Throwable t) {
                        AppLog.w("MoviePlayer", "hotTransitionToEpisode failed", t);
                        return false;
                    }
                });
    }

    public void prepareAsync() {
        onMain(
                () -> {
                    check();
                    if (uri == null) throw new IllegalStateException("No media item");
                    this.pendingInitialStartPositionMs = 0L;
                    this.appliedInitialStartPositionMs = 0L;
                    dispatchPrepareLocked();
                    return null;
                });
    }

    private void dispatchPrepareLocked() {
        final int ticket = ++preparation;
        RequestScope previousScope = probeScope;
        if (previousScope != null) previousScope.cancel();
        final RequestScope scope = new RequestScope();
        probeScope = scope;
        final Uri address = uri;
        final Map<String, String> requestHeaders = sanitizeHeadersForAddress(address, headers);
        final String epName = options.optString("_episodeName", "").toLowerCase(Locale.ROOT);
        final boolean isLive = options.optBoolean("live", false);
        readySent = false;
        hlsFallbackAttempted = false;
        maxKnownDurationMs = 0;
        prepareStarted = android.os.SystemClock.elapsedRealtime();
        firstFrameMs = -1;
        videoStallWatchdog.reset();
        frozenPlaybackWatchdog.reset();

        String declared = MediaOptions.mime(options);
        String fullLower = address.toString().toLowerCase(Locale.ROOT);
        // Query tokens and display names are not container signatures.
        int uriType = Util.inferContentType(address);
        boolean explicitHls = uriType == C.CONTENT_TYPE_HLS;
        boolean explicitDash = uriType == C.CONTENT_TYPE_DASH;
        boolean disguised = MediaContentProbe.disguisedPath(address.getPath());
        boolean knownContainer =
                !explicitHls && !explicitDash && !detectKnownContainer(epName, address).isEmpty();
        boolean cloudOrLocalProxy =
                !isLive
                        && !explicitHls
                        && !explicitDash
                        && isCloudDriveOrLocalProxyContainer(address, fullLower);
        if (!disguised
                && (isLive
                        || declared != null
                        || explicitHls
                        || explicitDash
                        || knownContainer
                        || cloudOrLocalProxy)) {
            String fastMime =
                    declared != null
                            ? declared
                            : explicitHls
                                    ? MimeTypes.APPLICATION_M3U8
                                    : explicitDash ? MimeTypes.APPLICATION_MPD : null;
            startExoPrepare(address, requestHeaders, scope, fastMime, ticket);
            return;
        }

        // Ambiguous extensionless HTTP URLs: inspect a bounded response prefix off the
        // UI thread so HLS/DASH uses the right parser without blocking main looper.
        PROBE_EXECUTOR.execute(
                () -> {
                    String mime = null;
                    try {
                        mime = scope.call(() -> sniffMime(context, address, requestHeaders, scope));
                    } catch (Exception ignored) {
                    }
                    if (scope.cancelled) return;
                    final String resolvedMime = mime != null ? mime : declared;
                    main.post(
                            () ->
                                    startExoPrepare(
                                            address, requestHeaders, scope, resolvedMime, ticket));
                });
    }

    private static final java.util.concurrent.ThreadPoolExecutor PROBE_EXECUTOR =
            createProbeExecutor();

    private static java.util.concurrent.ThreadPoolExecutor createProbeExecutor() {
        java.util.concurrent.ThreadPoolExecutor exec =
                new java.util.concurrent.ThreadPoolExecutor(
                        4,
                        4,
                        30L,
                        TimeUnit.SECONDS,
                        new java.util.concurrent.LinkedBlockingQueue<Runnable>(),
                        r -> {
                            Thread t = new Thread(r, "media-type-probe");
                            t.setDaemon(true);
                            return t;
                        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private void startExoPrepare(
            Uri address,
            Map<String, String> requestHeaders,
            RequestScope scope,
            String resolvedMime,
            int ticket) {
        if (released || (scope != null && scope.cancelled) || ticket != preparation) return;
        try {
            String userAgent =
                    options.optBoolean("live", false) ? Cms.USER_AGENT : defaultUserAgent(context);
            for (Map.Entry<String, String> header : requestHeaders.entrySet())
                if (header.getKey().equalsIgnoreCase("User-Agent")) userAgent = header.getValue();
            OkHttpClient client =
                    ijkMode
                            ? mediaHttpClient()
                                    .newBuilder()
                                    .connectTimeout(20, TimeUnit.SECONDS)
                                    .readTimeout(45, TimeUnit.SECONDS)
                                    .build()
                            : mediaHttpClient();
            OkHttpDataSource.Factory http =
                    new OkHttpDataSource.Factory(client)
                            .setUserAgent(userAgent)
                            .setDefaultRequestProperties(requestHeaders);
            StartupState startupState = () -> readySent;
            DefaultDataSource.Factory data =
                    new DefaultDataSource.Factory(
                            context, new ChunkedProxyDataSource.Factory(http, startupState));
            mediaMime = resolvedMime;
            boolean localTsFile =
                    address != null
                            && "file".equalsIgnoreCase(address.getScheme())
                            && address.toString().toLowerCase(Locale.ROOT).endsWith(".ts");
            androidx.media3.extractor.text.SubtitleParser.Factory subtitleParsers =
                    MultiObjectPgsParser.createSubtitleParserFactory();
            androidx.media3.extractor.DefaultExtractorsFactory extractors =
                    new androidx.media3.extractor.DefaultExtractorsFactory()
                            .setSubtitleParserFactory(subtitleParsers)
                            .setConstantBitrateSeekingEnabled(true)
                            .setTsExtractorTimestampSearchBytes(
                                    (localTsFile ? 112800 : (ijkMode ? 3600 : 1500)) * 188);
            if (ijkMode || localTsFile) {
                int tsFlags =
                        androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
                                        .FLAG_DETECT_ACCESS_UNITS
                                | androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
                                        .FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS
                                | androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
                                        .FLAG_IGNORE_SPLICE_INFO_STREAM;
                if (ijkMode && !localTsFile) {
                    tsFlags |=
                            androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
                                    .FLAG_ALLOW_NON_IDR_KEYFRAMES;
                }
                extractors.setTsExtractorFlags(tsFlags);
            }
            mediaSourceFactory =
                    new DefaultMediaSourceFactory(
                                    data, wrapDisguisedMp3Extractors(extractors, subtitleParsers))
                            .setSubtitleParserFactory(subtitleParsers)
                            .setLoadErrorHandlingPolicy(
                                    new ResilientLoadErrorPolicy(
                                            options.optBoolean("live", false), startupState));
            subtitleDataSourceFactory = data;
            boolean isLiveOpt = options.optBoolean("live", false);
            boolean forceHighest =
                    isLiveOpt
                            ? options.optBoolean("livePreferHighQuality", true)
                            : (manualVideoTrackIndex < 0);
            exo.setTrackSelectionParameters(
                    exo.getTrackSelectionParameters()
                            .buildUpon()
                            .clearViewportSizeConstraints()
                            .clearVideoSizeConstraints()
                            .setForceHighestSupportedBitrate(forceHighest)
                            .build());
            long startPosMs =
                    options.optBoolean("live", false)
                            ? 0L
                            : Math.max(0L, pendingInitialStartPositionMs);
            pendingInitialStartPositionMs = 0L;
            appliedInitialStartPositionMs = startPosMs;
            if (startPosMs > 0L) {
                exo.setMediaSource(playbackSource(address), startPosMs);
            } else {
                exo.setMediaSource(playbackSource(address));
            }
            exo.prepare();
        } catch (Exception error) {
            lastError = error.getClass().getSimpleName();
            if (errorListener != null)
                errorListener.onError(
                        MoviePlayer.this, PlaybackException.ERROR_CODE_UNSPECIFIED, 0);
        }
    }

    static boolean shouldRetryAsHlsFallback(String mediaMime, String episodeName, Uri address) {
        if (address == null) return false;
        return shouldRetryAsHlsFallback(
                mediaMime,
                episodeName,
                address.getScheme(),
                address.getHost(),
                address.getPath(),
                address.getQuery(),
                address.toString());
    }

    static boolean shouldRetryAsHlsFallback(
            String mediaMime,
            String episodeName,
            String scheme,
            String host,
            String path,
            String query,
            String fullUrl) {
        if (mediaMime != null && !mediaMime.isEmpty()) return false;
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
        String fullLower = fullUrl == null ? "" : fullUrl.toLowerCase(Locale.ROOT);
        if (fullLower.contains("m3u8") || fullLower.contains("hls")) return true;
        if (!matchContainerToken(episodeName, CONTAINER_EXT_PATTERN).isEmpty()
                || !matchContainerToken(path, CONTAINER_EXT_PATTERN).isEmpty()
                || !matchContainerToken(query, QUERY_CONTAINER_EXT_PATTERN).isEmpty()) {
            return false;
        }
        String hostLower = host == null ? "" : host.toLowerCase(Locale.ROOT);
        // MediaDiskCache (/kcache/) transparently serves rewritten #EXTM3U manifests when an
        // extensionless URL turns out to be HLS; allow ProgressiveMediaSource -> HlsMediaSource
        // fallback for /kcache/ while still blocking raw binary netdisk/bluray loopback proxies.
        if (fullLower.contains("/kcache/")) {
            return true;
        }
        if (isCloudDriveOrLocalProxyHost(hostLower, fullLower)) return false;
        return true;
    }

    static boolean isCloudDriveOrLocalProxyContainer(Uri address, String fullLower) {
        if (fullLower == null || fullLower.isEmpty()) return false;
        if (fullLower.contains("m3u8") || fullLower.contains(".mpd")) return false;
        String host =
                address == null || address.getHost() == null
                        ? ""
                        : address.getHost().toLowerCase(Locale.ROOT);
        return isCloudDriveOrLocalProxyHost(host, fullLower);
    }

    private static final String[] CLOUD_DRIVE_CDN_DOMAINS = {
        "quark.cn",
        "uc.cn",
        "aliyundrive.com",
        "aliyundrive.net",
        "alipan.com",
        "baidupcs.com",
        "pcs.baidu.com",
        "115.com",
        "115cdn.com",
        "115cdn.net",
        "123pan.com",
        "123pan.cn",
        "189.cn",
        "ctyunxs.cn",
        "139.com",
        "xunlei.com",
        "sandai.net"
    };

    private static boolean matchesDomainOrSubdomain(String hostLower, String domain) {
        return hostLower.equals(domain) || hostLower.endsWith("." + domain);
    }

    static boolean isCloudDriveOrLocalProxyHost(String host, String fullLower) {
        if (host == null || fullLower == null || fullLower.isEmpty()) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) return false;
        String fl = fullLower.toLowerCase(Locale.ROOT);
        if (fl.contains("m3u8") || fl.contains(".mpd") || fl.contains("/hls/")) {
            return false;
        }
        if (("127.0.0.1".equals(h) || "localhost".equals(h))
                && (isBinaryNetdiskLoopbackProxy(fl)
                        || fl.contains("/cloud/")
                        || fl.contains("/bluray/")
                        || fl.contains("/kcache/"))) {
            return true;
        }
        for (String domain : CLOUD_DRIVE_CDN_DOMAINS) {
            if (matchesDomainOrSubdomain(h, domain)) {
                return true;
            }
        }
        return false;
    }

    static androidx.media3.extractor.ExtractorsFactory wrapDisguisedMp3Extractors(
            final androidx.media3.extractor.DefaultExtractorsFactory base) {
        return wrapDisguisedMp3Extractors(base, null);
    }

    static androidx.media3.extractor.ExtractorsFactory wrapDisguisedMp3Extractors(
            final androidx.media3.extractor.DefaultExtractorsFactory base,
            final androidx.media3.extractor.text.SubtitleParser.Factory initialSubtitleParsers) {
        final androidx.media3.extractor.text.SubtitleParser.Factory[] parserRef =
                new androidx.media3.extractor.text.SubtitleParser.Factory[] {
                    initialSubtitleParsers
                };
        return new androidx.media3.extractor.ExtractorsFactory() {
            @Override
            public androidx.media3.extractor.ExtractorsFactory
                    experimentalSetTextTrackTranscodingEnabled(boolean enabled) {
                base.experimentalSetTextTrackTranscodingEnabled(enabled);
                return this;
            }

            @Override
            public androidx.media3.extractor.ExtractorsFactory setSubtitleParserFactory(
                    androidx.media3.extractor.text.SubtitleParser.Factory subtitleParserFactory) {
                parserRef[0] = subtitleParserFactory;
                base.setSubtitleParserFactory(subtitleParserFactory);
                return this;
            }

            @Override
            public androidx.media3.extractor.Extractor[] createExtractors() {
                return reorderDisguisedMp3Extractors(
                        appendBdavM2tsExtractor(
                                base.createExtractors(),
                                parserRef[0],
                                java.util.Collections.<Integer, String>emptyMap()));
            }

            @Override
            public androidx.media3.extractor.Extractor[] createExtractors(
                    Uri uri, Map<String, java.util.List<String>> responseHeaders) {
                Map<Integer, String> pidLangs =
                        BlurayIsoProxy.pidLanguagesForLocalUrl(uri != null ? uri.toString() : "");
                return reorderDisguisedMp3Extractors(
                        appendBdavM2tsExtractor(
                                base.createExtractors(uri, responseHeaders),
                                parserRef[0],
                                pidLangs));
            }
        };
    }

    private static androidx.media3.extractor.Extractor[] appendBdavM2tsExtractor(
            androidx.media3.extractor.Extractor[] list,
            androidx.media3.extractor.text.SubtitleParser.Factory subtitleParsers,
            Map<Integer, String> pidLanguages) {
        if (list == null) {
            return new androidx.media3.extractor.Extractor[] {
                new BdavM2tsExtractor(subtitleParsers, pidLanguages)
            };
        }
        int insertAt = list.length;
        for (int i = 0; i < list.length; i++) {
            String name = list[i].getClass().getSimpleName();
            if ("TsExtractor".equals(name)) {
                insertAt = i + 1;
                break;
            }
            if (name.contains("Mp3")) {
                insertAt = i;
                break;
            }
        }
        androidx.media3.extractor.Extractor[] out =
                new androidx.media3.extractor.Extractor[list.length + 1];
        System.arraycopy(list, 0, out, 0, insertAt);
        out[insertAt] = new BdavM2tsExtractor(subtitleParsers, pidLanguages);
        System.arraycopy(list, insertAt, out, insertAt + 1, list.length - insertAt);
        return out;
    }

    /**
     * Netdisk shares frequently rename MP4/MKV/FLV video files to {@code .mp3} to evade content
     * filters (#31). When Media3 places {@code Mp3Extractor} at index 0 based on the {@code .mp3}
     * suffix or {@code audio/mpeg} header, its permissive sync-word scan can false-match H.264/HEVC
     * bitstreams and drop the video track. Moving strict magic-byte video container extractors
     * ahead of {@code Mp3Extractor} lets real video containers match at byte 0 while genuine MP3
     * audio files fall through to {@code Mp3Extractor} immediately.
     */
    static androidx.media3.extractor.Extractor[] reorderDisguisedMp3Extractors(
            androidx.media3.extractor.Extractor[] list) {
        if (list == null || list.length <= 1) return list;
        if (!list[0].getClass().getSimpleName().contains("Mp3")) return list;
        java.util.List<androidx.media3.extractor.Extractor> strictVideo =
                new java.util.ArrayList<androidx.media3.extractor.Extractor>(6);
        java.util.List<androidx.media3.extractor.Extractor> rest =
                new java.util.ArrayList<androidx.media3.extractor.Extractor>(list.length);
        for (int i = 0; i < list.length; i++) {
            androidx.media3.extractor.Extractor ex = list[i];
            String name = ex.getClass().getSimpleName();
            if (name.contains("Mp4")
                    || name.contains("Matroska")
                    || name.contains("Mkv")
                    || name.contains("Flv")
                    || name.contains("Avi")
                    || name.contains("BdavM2ts")) {
                strictVideo.add(ex);
            } else {
                rest.add(ex);
            }
        }
        if (strictVideo.isEmpty()) return list;
        androidx.media3.extractor.Extractor[] out =
                new androidx.media3.extractor.Extractor[list.length];
        int idx = 0;
        for (int i = 0; i < strictVideo.size(); i++) out[idx++] = strictVideo.get(i);
        for (int i = 0; i < rest.size(); i++) out[idx++] = rest.get(i);
        return out;
    }

    static final String BILI_BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko)"
                    + " Chrome/124.0.0.0 Safari/537.36";

    static boolean isGenericAppUserAgent(String ua) {
        if (ua == null || ua.trim().isEmpty()) return true;
        String t = ua.trim();
        return t.startsWith("MarcoMovie/")
                || t.startsWith("okhttp/")
                || t.startsWith("Lavf/")
                || t.startsWith("ExoPlayer");
    }

    static boolean isBilibiliCdnUrl(String url) {
        return MediaDiskCache.isSignedBiliCdnUrl(url);
    }

    static void applyDefaultOriginHeaders(String url, Map<String, String> targetHeaders) {
        if (url == null || targetHeaders == null || !isBilibiliCdnUrl(url)) return;
        boolean hasRef = false;
        String uaKey = null;
        String uaVal = null;
        for (Map.Entry<String, String> e : targetHeaders.entrySet()) {
            String k = e.getKey();
            if (k == null) continue;
            if ("Referer".equalsIgnoreCase(k)
                    && e.getValue() != null
                    && !e.getValue().trim().isEmpty()) {
                hasRef = true;
            } else if ("User-Agent".equalsIgnoreCase(k)) {
                uaKey = k;
                uaVal = e.getValue();
            }
        }
        if (!hasRef) {
            targetHeaders.put("Referer", "https://www.bilibili.com/");
        }
        if (isGenericAppUserAgent(uaVal)) {
            if (uaKey != null) targetHeaders.remove(uaKey);
            targetHeaders.put("User-Agent", BILI_BROWSER_UA);
        }
    }

    static boolean isBinaryNetdiskLoopbackProxy(String fullLower) {
        if (fullLower == null || !fullLower.contains("/proxy")) return false;
        int q = fullLower.indexOf('?');
        if (q < 0) return false;
        String query = fullLower.substring(q + 1);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq);
            if (!"do".equals(k)) continue;
            String v = pair.substring(eq + 1);
            return v.contains("quark")
                    || v.contains("uc")
                    || v.contains("baidu")
                    || v.contains("ali")
                    || v.contains("pan")
                    || v.contains("115")
                    || v.contains("189")
                    || v.contains("123")
                    || v.contains("139")
                    || v.contains("pikpak")
                    || v.contains("xunlei")
                    || v.contains("cloud")
                    || v.contains("webdav");
        }
        return false;
    }

    private static String sniffMime(
            Context context, Uri address, Map<String, String> requestHeaders, RequestScope scope) {
        if (scope != null && scope.cancelled) return null;
        try {
            Map<String, String> probeHeaders = new LinkedHashMap<>(requestHeaders);
            if (ProxyAddress.isLoopbackHost(address.getHost()))
                probeHeaders.put(ChunkedProxyDataSource.HEADER_CHUNKED_CLIENT, "1");
            return MediaContentProbe.probe(
                    new URL(address.toString()), probeHeaders, defaultUserAgent(context), scope);
        } catch (Exception ignored) {
            return null;
        }
    }

    public void start() {
        onMain(
                () -> {
                    check();
                    exo.play();
                    return null;
                });
    }

    public void pause() {
        onMain(
                () -> {
                    if (!released && exo != null) exo.pause();
                    return null;
                });
    }

    public void seekTo(int ms) {
        onMain(
                () -> {
                    check();
                    frozenPlaybackWatchdog.clearBaseline();
                    videoStallWatchdog.clearBaseline();
                    exo.setSeekParameters(androidx.media3.exoplayer.SeekParameters.DEFAULT);
                    exo.seekTo(Math.max(0, ms));
                    return null;
                });
    }

    public void seekToFast(int ms) {
        if (exo == null) {
            seekTo(ms);
            return;
        }
        onMain(
                () -> {
                    check();
                    frozenPlaybackWatchdog.clearBaseline();
                    videoStallWatchdog.clearBaseline();
                    exo.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC);
                    exo.seekTo(Math.max(0, ms));
                    return null;
                });
    }

    public boolean isPlaying() {
        return onMain(() -> !released && exo != null && exo.isPlaying());
    }

    /** Best known absolute end of the current item buffer; zero when unavailable. */
    public int getBufferedPosition() {
        return onMain(
                () -> {
                    if (released
                            || exo == null
                            || !exo.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                            || exo.isCurrentMediaItemLive()
                            || exo.getDuration() <= 0) return 0;
                    return milliseconds(exo.getBufferedPosition());
                });
    }

    public int getCurrentPosition() {
        return onMain(() -> released || exo == null ? 0 : milliseconds(exo.getCurrentPosition()));
    }

    private int maxKnownDurationMs = 0;

    public int getDuration() {
        return onMain(
                () -> {
                    if (released || exo == null) return 0;
                    long raw = exo.getDuration();
                    if (raw == C.TIME_UNSET || raw <= 0) {
                        raw = exo.getContentDuration();
                    }
                    int ms = milliseconds(raw);
                    if (ms > maxKnownDurationMs) {
                        maxKnownDurationMs = ms;
                    }
                    return ms > 0 ? ms : maxKnownDurationMs;
                });
    }

    public int getVideoWidth() {
        return onMain(
                () -> {
                    if (released || exo == null) return 0;
                    VideoSize vs = exo.getVideoSize();
                    return VideoAspectPolicy.effectiveDisplaySize(
                            vs.width,
                            vs.height,
                            vs.pixelWidthHeightRatio,
                            vs.unappliedRotationDegrees)[0];
                });
    }

    private static String shortVideoCodec(String mime) {
        if (mime == null) return "";
        String m = mime.toLowerCase(Locale.ROOT);
        if (m.contains("dolby-vision") || m.contains("dvhe") || m.contains("dvh1")) return "杜比视界";
        if (m.contains("hevc") || m.contains("h265")) return "HEVC";
        if (m.contains("avc") || m.contains("h264")) return "H.264";
        if (m.contains("av01") || m.contains("av1")) return "AV1";
        if (m.contains("vp9")) return "VP9";
        if (m.contains("mp4v")) return "MPEG4";
        return "";
    }

    private static String shortAudioCodec(String mime) {
        if (mime == null) return "";
        String m = mime.toLowerCase(Locale.ROOT);
        if (m.contains("eac3")) return "EAC3";
        if (m.contains("ac3")) return "AC3";
        if (m.contains("truehd")) return "TrueHD";
        if (m.contains("dts")) return "DTS";
        if (m.contains("flac")) return "FLAC";
        if (m.contains("opus")) return "Opus";
        if (m.contains("mp4a") || m.contains("aac")) return "AAC";
        if (m.contains("mpeg") || m.contains("mp3")) return "MP3";
        return "";
    }

    private static final java.util.regex.Pattern CONTAINER_EXT_PATTERN =
            java.util.regex.Pattern.compile(
                    "(?i)\\.(mkv|mp4|m4v|webm|avi|mov|flv|ts|m2ts)(?:$|[^a-z0-9])");

    private static final java.util.regex.Pattern QUERY_CONTAINER_EXT_PATTERN =
            java.util.regex.Pattern.compile(
                    "(?i)\\.(mkv|mp4|m4v|webm|avi|mov|flv|m2ts)(?:$|[^a-z0-9])");

    static String detectKnownContainer(String epName, Uri address) {
        String candidate = matchContainerToken(epName, CONTAINER_EXT_PATTERN);
        if (!candidate.isEmpty()) return candidate;
        if (address != null) {
            candidate = matchContainerToken(address.getPath(), CONTAINER_EXT_PATTERN);
            if (!candidate.isEmpty()) return candidate;
            candidate = matchContainerToken(address.getQuery(), QUERY_CONTAINER_EXT_PATTERN);
            if (!candidate.isEmpty()) return candidate;
        }
        return "";
    }

    private static String matchContainerToken(String input, java.util.regex.Pattern pattern) {
        if (input == null || input.isEmpty()) return "";
        java.util.regex.Matcher m = pattern.matcher(input);
        if (!m.find()) return "";
        String ext = m.group(1).toLowerCase(Locale.ROOT);
        switch (ext) {
            case "mkv":
                return "MKV";
            case "mp4":
            case "m4v":
                return "MP4";
            case "webm":
                return "WebM";
            case "avi":
                return "AVI";
            case "mov":
                return "MOV";
            case "flv":
                return "FLV";
            case "ts":
            case "m2ts":
                return "TS";
            default:
                return "";
        }
    }

    private String shortContainerFormat() {
        String epName =
                options != null
                        ? options.optString("_episodeName", "").toLowerCase(Locale.ROOT)
                        : "";
        String u = uri != null ? uri.toString().toLowerCase(Locale.ROOT) : "";
        String m = mediaMime != null ? mediaMime.toLowerCase(Locale.ROOT) : "";
        if (m.contains("mpegurl") || u.contains(".m3u8")) return "HLS";
        if (m.contains("dash") || u.contains(".mpd")) return "DASH";
        if (m.contains("matroska")) return "MKV";
        String detected = detectKnownContainer(epName, uri);
        if (!detected.isEmpty()) return detected;
        return "";
    }

    public String videoResolution() {
        return onMain(
                () -> {
                    if (released || exo == null) return "分辨率未知";
                    androidx.media3.common.Format format = exo.getVideoFormat();
                    androidx.media3.common.Format audioFormat = exo.getAudioFormat();
                    int w =
                            format != null && format.width > 0
                                    ? format.width
                                    : exo.getVideoSize().width;
                    int h =
                            format != null && format.height > 0
                                    ? format.height
                                    : exo.getVideoSize().height;
                    if (w <= 0 || h <= 0) return "分辨率未知";
                    int longEdge = Math.max(w, h);
                    String tier =
                            longEdge >= 3800
                                    ? "4K "
                                    : longEdge >= 2500
                                            ? "2K "
                                            : longEdge >= 1900
                                                    ? "1080P "
                                                    : longEdge >= 1200 ? "720P " : "";
                    StringBuilder sb = new StringBuilder();
                    sb.append(tier).append(w).append(" × ").append(h);
                    String vCodec = format != null ? shortVideoCodec(format.sampleMimeType) : "";
                    if (!vCodec.isEmpty()) sb.append(" · ").append(vCodec);
                    if (format != null
                            && format.colorInfo != null
                            && androidx.media3.common.ColorInfo.isTransferHdr(format.colorInfo)
                            && !"杜比视界".equals(vCodec)) {
                        sb.append(" HDR");
                    }
                    String aCodec =
                            audioFormat != null ? shortAudioCodec(audioFormat.sampleMimeType) : "";
                    if (!aCodec.isEmpty()) sb.append(" · ").append(aCodec);
                    String container = shortContainerFormat();
                    if (!container.isEmpty()) sb.append(" · ").append(container);
                    boolean singleFallbackFromMpv =
                            options != null
                                    && options.optBoolean(
                                            PlaybackController
                                                    .MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV);
                    if (ijkMode) {
                        sb.append(" · IJK");
                    } else if (singleFallbackFromMpv) {
                        sb.append(" · Media3（单次回退）");
                    } else {
                        sb.append(" · Media3");
                    }
                    return sb.toString();
                });
    }

    /** Short display label for the actual active player kernel shown in player chrome & menus. */
    public String activeEngineShortLabel() {
        return ijkMode ? "IJK" : "Media3";
    }

    public java.util.List<String> mediaBadges() {
        return onMain(
                () -> {
                    java.util.List<String> out = new java.util.ArrayList<>(4);
                    if (released || exo == null) return out;
                    androidx.media3.common.Format vf = exo.getVideoFormat();
                    androidx.media3.common.Format af = exo.getAudioFormat();
                    int w = vf != null && vf.width > 0 ? vf.width : exo.getVideoSize().width;
                    int h = vf != null && vf.height > 0 ? vf.height : exo.getVideoSize().height;
                    int longEdge = Math.max(w, h);
                    String tier =
                            longEdge >= 3800
                                    ? "4K"
                                    : longEdge >= 2500
                                            ? "2K"
                                            : longEdge >= 1900
                                                    ? "1080P"
                                                    : longEdge >= 1200
                                                            ? "720P"
                                                            : (w > 0 && h > 0 ? h + "P" : "");
                    String vMime =
                            vf != null && vf.sampleMimeType != null
                                    ? vf.sampleMimeType.toLowerCase(Locale.ROOT)
                                    : "";
                    String vCodecs =
                            vf != null && vf.codecs != null
                                    ? vf.codecs.toLowerCase(Locale.ROOT)
                                    : "";
                    boolean isDv =
                            vMime.contains("dolby-vision")
                                    || vCodecs.contains("dvhe")
                                    || vCodecs.contains("dvh1")
                                    || vCodecs.contains("dav1");
                    String dvProfile = "";
                    if (isDv) {
                        java.util.regex.Matcher m =
                                java.util.regex.Pattern.compile("(?:dvhe|dvh1|dav1)\\.0*(\\d+)")
                                        .matcher(vCodecs);
                        if (m.find()) dvProfile = "P" + m.group(1);
                    }
                    if (!dvProfile.isEmpty() && !tier.isEmpty()) {
                        out.add("DOLBY " + dvProfile + " · " + tier);
                    } else if (!tier.isEmpty()) {
                        out.add(tier);
                    }

                    if (isDv) {
                        out.add("DOLBY VISION");
                    } else if (vf != null
                            && vf.colorInfo != null
                            && androidx.media3.common.ColorInfo.isTransferHdr(vf.colorInfo)) {
                        out.add(
                                vf.colorInfo.colorTransfer == C.COLOR_TRANSFER_HLG
                                        ? "HLG HDR"
                                        : "HDR10");
                    }
                    if (vf != null) {
                        String vc = shortVideoCodec(vf.sampleMimeType);
                        if (!vc.isEmpty() && !"杜比视界".equals(vc)) out.add(vc);
                    }

                    if (af != null && af.sampleMimeType != null) {
                        String am = af.sampleMimeType.toLowerCase(Locale.ROOT);
                        int ch = af.channelCount;
                        String chTag =
                                ch >= 8
                                        ? " 7.1"
                                        : ch == 6
                                                ? " 5.1"
                                                : ch == 2
                                                        ? " 2.0"
                                                        : ch == 1
                                                                ? " 1.0"
                                                                : (ch > 0 ? " " + ch + "CH" : "");
                        if (am.contains("eac3-joc")) out.add("DD+ ATMOS" + chTag);
                        else if (am.contains("eac3")) out.add("DD+" + chTag);
                        else if (am.contains("ac3")) out.add("DOLBY AUDIO" + chTag);
                        else if (am.contains("truehd")) out.add("TRUEHD" + chTag);
                        else if (am.contains("vnd.dts.hd")) out.add("DTS-HD" + chTag);
                        else if (am.contains("dts")) out.add("DTS" + chTag);
                        else if (am.contains("flac")) out.add("FLAC" + chTag);
                        else if (am.contains("opus")) out.add("OPUS" + chTag);
                        else if (am.contains("mp4a") || am.contains("aac")) out.add("AAC" + chTag);
                        else if (am.contains("mpeg") || am.contains("mp3")) out.add("MP3");
                    }

                    String dec = videoDecoder == null ? "" : videoDecoder.toLowerCase(Locale.ROOT);
                    boolean swDec =
                            dec.contains("ffmpeg")
                                    || dec.contains("dav1d")
                                    || dec.contains("libvpx")
                                    || dec.startsWith("c2.android.")
                                    || dec.startsWith("omx.google.");
                    out.add(ijkMode ? "IJK 播放" : (swDec ? "软解播放" : "原生播放"));
                    return out;
                });
    }

    public int getVideoHeight() {
        return onMain(
                () -> {
                    if (released || exo == null) return 0;
                    VideoSize vs = exo.getVideoSize();
                    return VideoAspectPolicy.effectiveDisplaySize(
                            vs.width,
                            vs.height,
                            vs.pixelWidthHeightRatio,
                            vs.unappliedRotationDegrees)[1];
                });
    }

    public String getLastError() {
        return onMain(() -> lastError);
    }

    public int softFallbackMode() {
        return onMain(() -> lastErrorTrack == C.TRACK_TYPE_AUDIO ? 3 : 2);
    }

    public String getFailureMessage(int code) {
        return onMain(() -> PlaybackFailure.message(code, lastHttpStatus));
    }

    /** Hook overridden by engines that render subtitles natively (e.g. {@link MpvPlayer}). */
    public void applySubtitleStyle(
            int size, int bottomDp, int stylePreset, int weight, int offsetX) {}

    /**
     * Pure-JVM detection of image/bitmap subtitle formats (Blu-ray PGS, DVB, VobSub), including
     * Media3 1.5+'s {@code application/x-media3-cues} wrapper where the original MIME is stored in
     * {@code format.codecs}.
     */
    static boolean isImageSubtitleMimeOrCodec(String sampleMimeType, String codecs) {
        String m = sampleMimeType == null ? "" : sampleMimeType.trim().toLowerCase(Locale.ROOT);
        String c = codecs == null ? "" : codecs.trim().toLowerCase(Locale.ROOT);
        if (MimeTypes.APPLICATION_PGS.equals(m)
                || MimeTypes.APPLICATION_DVBSUBS.equals(m)
                || MimeTypes.APPLICATION_VOBSUB.equals(m)) {
            return true;
        }
        if (MimeTypes.APPLICATION_MEDIA3_CUES.equals(m)) {
            return c.contains("pgs")
                    || c.contains("dvbsubs")
                    || c.contains("vobsub")
                    || c.contains("hdmv");
        }
        return false;
    }

    /** True when the currently selected subtitle track is image/bitmap based (e.g. Blu-ray PGS). */
    public boolean isCurrentSubtitleImageBased() {
        return onMain(
                () -> {
                    if (released || exo == null) return false;
                    try {
                        androidx.media3.common.Tracks tracks = exo.getCurrentTracks();
                        if (tracks == null) return false;
                        for (androidx.media3.common.Tracks.Group group : tracks.getGroups()) {
                            if (group.getType() != C.TRACK_TYPE_TEXT) continue;
                            for (int i = 0; i < group.length; i++) {
                                if (!group.isTrackSelected(i)) continue;
                                androidx.media3.common.Format fmt = group.getTrackFormat(i);
                                if (fmt != null
                                        && isImageSubtitleMimeOrCodec(
                                                fmt.sampleMimeType, fmt.codecs)) {
                                    return true;
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return false;
                });
    }

    public org.json.JSONObject decoderDiagnostics() {
        return onMain(
                () -> {
                    org.json.JSONObject info =
                            new org.json.JSONObject()
                                    .put("engine", ijkMode ? "ijk" : "media3")
                                    .put("video_decoder", videoDecoder)
                                    .put("audio_decoder", audioDecoder);
                    if (released || exo == null) return info;
                    info.put("playing", exo.isPlaying())
                            .put("playback_speed", exo.getPlaybackParameters().speed)
                            .put("position_ms", Math.max(0L, exo.getCurrentPosition()))
                            .put("duration_ms", Math.max(0L, exo.getDuration()))
                            .put("buffered_ms", Math.max(0L, exo.getTotalBufferedDuration()))
                            .put("buffered_pct", exo.getBufferedPercentage())
                            .put("bandwidth_estimate_bps", liveBandwidthEstimateBps)
                            .put("media_uri", uri != null ? uri.toString() : "");
                    if (loadAllocator != null) {
                        info.put("buffer_allocated_bytes", loadAllocator.getTotalBytesAllocated())
                                .put("buffer_target_bytes", targetBufferBytes);
                    }
                    if (options != null) {
                        info.put(
                                "single_fallback_from_mpv",
                                !ijkMode
                                        && options.optBoolean(
                                                PlaybackController
                                                        .MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV));
                    }
                    androidx.media3.common.Format vf = exo.getVideoFormat();
                    androidx.media3.common.Format srcVf =
                            selectedSourceVideoFormat != null ? selectedSourceVideoFormat : vf;
                    androidx.media3.common.Format af = exo.getAudioFormat();
                    VideoSize vs = exo.getVideoSize();
                    if (vs != null && vs.width > 0 && vs.height > 0) {
                        int[] disp =
                                VideoAspectPolicy.effectiveDisplaySize(
                                        vs.width,
                                        vs.height,
                                        vs.pixelWidthHeightRatio,
                                        vs.unappliedRotationDegrees);
                        info.put("display_width", disp[0])
                                .put("display_height", disp[1])
                                .put("pixel_aspect", vs.pixelWidthHeightRatio)
                                .put("rotation_degrees", vs.unappliedRotationDegrees);
                    }
                    if (vf != null) {
                        info.put("video_mime", vf.sampleMimeType)
                                .put("video_codecs", vf.codecs != null ? vf.codecs : "")
                                .put(
                                        "container_mime",
                                        vf.containerMimeType != null ? vf.containerMimeType : "")
                                .put("width", vf.width)
                                .put("height", vf.height)
                                .put("frame_rate", vf.frameRate)
                                .put("video_bitrate", vf.bitrate)
                                .put("video_average_bitrate", vf.averageBitrate)
                                .put("video_peak_bitrate", vf.peakBitrate);
                        int dvProf = DecoderRenderersFactory.extractDolbyVisionProfile(srcVf);
                        int dvCompat =
                                DecoderRenderersFactory.extractDolbyVisionCompatibilityId(srcVf);
                        if (dvProf > 0) {
                            info.put("dolby_vision_profile", dvProf);
                            if (dvCompat >= 0) info.put("dolby_vision_compat_id", dvCompat);
                        }
                        if (vf.colorInfo != null) {
                            info.put("color_space", vf.colorInfo.colorSpace)
                                    .put("color_transfer", vf.colorInfo.colorTransfer)
                                    .put("color_range", vf.colorInfo.colorRange)
                                    .put("luma_bitdepth", vf.colorInfo.lumaBitdepth)
                                    .put("chroma_bitdepth", vf.colorInfo.chromaBitdepth)
                                    .put(
                                            "hdr",
                                            androidx.media3.common.ColorInfo.isTransferHdr(
                                                    vf.colorInfo));
                        }
                    }
                    info.put("first_frame_ms", firstFrameMs);
                    if (af != null) {
                        info.put("audio_mime", af.sampleMimeType)
                                .put("audio_codecs", af.codecs != null ? af.codecs : "")
                                .put("channels", af.channelCount)
                                .put("sample_rate", af.sampleRate)
                                .put("audio_bitrate", af.bitrate)
                                .put("audio_average_bitrate", af.averageBitrate)
                                .put("audio_language", af.language != null ? af.language : "")
                                .put("audio_label", af.label != null ? af.label : "")
                                .put("audio_pcm_encoding", af.pcmEncoding);
                    }
                    if (audioOutEncoding >= 0) {
                        info.put("audio_out_encoding", audioOutEncoding)
                                .put("audio_out_sample_rate", audioOutSampleRate)
                                .put("audio_out_channels", audioOutChannels)
                                .put("audio_out_offload", audioOutOffload)
                                .put("audio_out_tunneling", audioOutTunneling)
                                .put("audio_out_buffer_size", audioOutBufferSize);
                    }
                    androidx.media3.exoplayer.DecoderCounters vc = exo.getVideoDecoderCounters(),
                            ac = exo.getAudioDecoderCounters();
                    if (vc != null) {
                        vc.ensureUpdated();
                        info.put("video_rendered", vc.renderedOutputBufferCount)
                                .put("video_dropped", vc.droppedBufferCount)
                                .put("video_dropped_to_keyframe", vc.droppedToKeyframeCount)
                                .put(
                                        "video_max_consecutive_dropped",
                                        vc.maxConsecutiveDroppedBufferCount);
                        if (vc.videoFrameProcessingOffsetCount > 0) {
                            double avgMs =
                                    (vc.totalVideoFrameProcessingOffsetUs / 1000.0)
                                            / vc.videoFrameProcessingOffsetCount;
                            info.put("video_offset_ms", avgMs);
                        } else if (lastVideoOffsetFrames > 0
                                && lastVideoOffsetUs != Long.MIN_VALUE) {
                            info.put(
                                    "video_offset_ms",
                                    (lastVideoOffsetUs / 1000.0) / lastVideoOffsetFrames);
                        }
                    }
                    if (ac != null) {
                        ac.ensureUpdated();
                        info.put("audio_rendered", ac.renderedOutputBufferCount);
                    }
                    return info;
                });
    }

    public String playbackInfo() {
        org.json.JSONObject d = decoderDiagnostics();
        boolean singleFallbackFromMpv =
                !ijkMode
                        && options != null
                        && options.optBoolean(
                                PlaybackController.MEDIA_KEY_SINGLE_PLAY_FALLBACK_FROM_MPV);
        String header =
                ijkMode
                        ? "IJK 兼容模式 (Media3 + FFmpeg)\n视频："
                        : (singleFallbackFromMpv
                                ? "Exo (Media3 · 本次回退，全局内核 MPV)\n视频："
                                : "Exo (Media3)\n视频：");
        return header
                + d.optString("video_mime", "尚未识别")
                + " · "
                + d.optString("video_decoder", "尚未启动")
                + "\n音频："
                + d.optString("audio_mime", "尚未识别")
                + " · "
                + d.optString("audio_decoder", "尚未启动")
                + "\n"
                + d.optInt("width")
                + " × "
                + d.optInt("height")
                + (getLastError().isEmpty() ? "" : "\n" + getLastError());
    }

    public int getAudioSessionId() {
        return onMain(() -> released || exo == null ? 0 : exo.getAudioSessionId());
    }

    public long getFirstFrameMs() {
        return firstFrameMs;
    }

    /**
     * Checks on main-thread 1s ticks whether Media3 audio/clock has advanced &ge; 7s with zero
     * rendered video frames while foregrounded and playing, triggering seamless decoder/engine
     * fallback.
     */
    void checkVideoStallOnTick(boolean appForeground) {
        if (exo == null || released || !readySent || unsupportedVideo) return;
        onMain(
                () -> {
                    if (released || exo == null || !readySent || unsupportedVideo) return null;
                    boolean playingNow =
                            exo.getPlayWhenReady() && exo.getPlaybackState() == Player.STATE_READY;
                    boolean bufferingNow = exo.getPlaybackState() == Player.STATE_BUFFERING;
                    boolean hasSelectedVideo = false;
                    for (androidx.media3.common.Tracks.Group g :
                            exo.getCurrentTracks().getGroups()) {
                        if (g.getType() == C.TRACK_TYPE_VIDEO && g.isSelected()) {
                            hasSelectedVideo = true;
                            break;
                        }
                    }
                    androidx.media3.exoplayer.DecoderCounters vc = exo.getVideoDecoderCounters();
                    int pos = (int) Math.max(0L, exo.getCurrentPosition());
                    long rawDur = exo.getDuration();
                    int dur =
                            (rawDur > 0L && rawDur != C.TIME_UNSET)
                                    ? (int) Math.min(Integer.MAX_VALUE, rawDur)
                                    : 0;
                    boolean isLiveStream =
                            (options != null && options.optBoolean("live", false))
                                    || exo.isCurrentMediaItemLive();
                    int renderedCount = 0;
                    if (vc != null) {
                        vc.ensureUpdated();
                        renderedCount = vc.renderedOutputBufferCount;
                    }
                    float speedNow = exo.getPlaybackParameters().speed;
                    long bufferedPos = Math.max(0L, exo.getBufferedPosition());
                    boolean readaheadStarved =
                            !isLiveStream
                                    && dur > 0
                                    && bufferedPos > 0L
                                    && bufferedPos <= pos + 400L;
                    boolean effectiveBuffering =
                            bufferingNow
                                    || readaheadStarved
                                    || ChunkedProxyDataSource.ACTIVE_CHUNK_RETRIES.get() > 0;
                    int freezeAction =
                            frozenPlaybackWatchdog.onTick(
                                    playingNow,
                                    effectiveBuffering,
                                    appForeground,
                                    isLiveStream,
                                    pos,
                                    dur,
                                    renderedCount,
                                    speedNow,
                                    android.os.SystemClock.elapsedRealtime());
                    if (freezeAction == FrozenPlaybackWatchdog.ACTION_MICRO_FLUSH) {
                        AppLog.w(
                                "MoviePlayer",
                                "Detected mid-playback clock+frame freeze at pos="
                                        + pos
                                        + "ms in STATE_READY; flushing renderers in place",
                                null);
                        try {
                            exo.setSeekParameters(androidx.media3.exoplayer.SeekParameters.DEFAULT);
                            exo.seekTo(Math.max(0L, pos));
                            exo.setPlayWhenReady(true);
                        } catch (Throwable ignored) {
                        }
                        return null;
                    } else if (freezeAction == FrozenPlaybackWatchdog.ACTION_FALLBACK) {
                        AppLog.w(
                                "MoviePlayer",
                                "Persistent mid-playback freeze at pos="
                                        + pos
                                        + "ms after micro-flush; triggering engine fallback",
                                null);
                        lastError = "PLAYBACK_CLOCK_FROZEN_STALL";
                        lastErrorTrack = hasSelectedVideo ? C.TRACK_TYPE_VIDEO : C.TRACK_TYPE_AUDIO;
                        exo.pause();
                        if (errorListener != null) {
                            errorListener.onError(
                                    MoviePlayer.this,
                                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                                    0);
                        }
                        return null;
                    }
                    if (vc == null) {
                        videoStallWatchdog.onTick(false, bufferingNow, false, appForeground, 0, 0);
                        return null;
                    }
                    if (videoStallWatchdog.onTick(
                            playingNow,
                            bufferingNow,
                            hasSelectedVideo && hasValidVideoSurface,
                            appForeground,
                            pos,
                            renderedCount)) {
                        AppLog.w(
                                "MoviePlayer",
                                "Detected audio-only video render stall at pos="
                                        + pos
                                        + "ms; triggering decoder/engine fallback",
                                null);
                        lastError = "VIDEO_RENDER_STALL_0_FRAMES";
                        lastErrorTrack = C.TRACK_TYPE_VIDEO;
                        exo.pause();
                        if (errorListener != null) {
                            errorListener.onError(
                                    MoviePlayer.this,
                                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                                    0);
                        }
                    }
                    return null;
                });
    }

    public void setCuesListener(CueListener listener) {
        onMain(
                () -> {
                    cueListener = listener;
                    return null;
                });
    }

    private String resolveLocalClearKeyJson() {
        org.json.JSONObject drm = options == null ? null : options.optJSONObject("drm");
        if (drm != null) {
            String explicit = drm.optString("clearKeyJson", "").trim();
            if (!explicit.isEmpty()) return explicit;
        }
        String scheme =
                drm == null
                        ? (options == null ? "" : options.optString("drmScheme"))
                        : drm.optString("scheme", drm.optString("type"));
        if (!LiveQualityPolicy.isClearKeyScheme(scheme)) return null;
        String rawLicense =
                drm == null
                        ? (options == null ? "" : options.optString("drmLicenseUrl"))
                        : drm.optString(
                                "licenseUrl",
                                drm.optString("licenseUri", drm.optString("licenseKey")));
        return LiveQualityPolicy.normalizeClearKeyJwkJson(rawLicense);
    }

    private androidx.media3.exoplayer.source.MediaSource playbackSource(Uri address)
            throws Exception {
        String localClearKeyJson = resolveLocalClearKeyJson();
        if (localClearKeyJson != null && !localClearKeyJson.isEmpty()) {
            androidx.media3.exoplayer.drm.LocalMediaDrmCallback callback =
                    new androidx.media3.exoplayer.drm.LocalMediaDrmCallback(
                            localClearKeyJson.getBytes("UTF-8"));
            final androidx.media3.exoplayer.drm.DefaultDrmSessionManager drmManager =
                    new androidx.media3.exoplayer.drm.DefaultDrmSessionManager.Builder()
                            .setUuidAndExoMediaDrmProvider(
                                    C.CLEARKEY_UUID,
                                    androidx.media3.exoplayer.drm.FrameworkMediaDrm
                                            .DEFAULT_PROVIDER)
                            .setMultiSession(false)
                            .build(callback);
            mediaSourceFactory.setDrmSessionManagerProvider(unused -> drmManager);
        }
        MediaItem item = mediaItem(address, localClearKeyJson != null);
        boolean hasExternalSubs =
                item.localConfiguration != null
                        && !item.localConfiguration.subtitleConfigurations.isEmpty();
        androidx.media3.exoplayer.source.MediaSource video =
                (televisionSubtitles || hasExternalSubs)
                        ? androidx.media3.exoplayer.source.TvSubtitleSource.create(
                                mediaSourceFactory, subtitleDataSourceFactory, item)
                        : mediaSourceFactory.createMediaSource(item);
        org.json.JSONObject extra = options.optJSONObject("extra");
        String audio = extra == null ? "" : extra.optString("audio");
        if (!Cms.isHttp(audio)) return video;
        return new androidx.media3.exoplayer.source.MergingMediaSource(
                true, video, mediaSourceFactory.createMediaSource(MediaItem.fromUri(audio)));
    }

    private MediaItem mediaItem(Uri address, boolean usingLocalClearKey) throws Exception {
        MediaItem.Builder item = new MediaItem.Builder().setUri(address);
        if (mediaMime != null
                && (MimeTypes.APPLICATION_M3U8.equalsIgnoreCase(mediaMime)
                        || MimeTypes.APPLICATION_MPD.equalsIgnoreCase(mediaMime)
                        || MimeTypes.APPLICATION_SS.equalsIgnoreCase(mediaMime))) {
            item.setMimeType(mediaMime);
        }
        if (options.optBoolean("live", false)) {
            item.setLiveConfiguration(
                    new MediaItem.LiveConfiguration.Builder()
                            .setTargetOffsetMs(3500)
                            .setMinPlaybackSpeed(0.97f)
                            .setMaxPlaybackSpeed(1.04f)
                            .build());
        }
        java.util.List<MediaItem.SubtitleConfiguration> tracks = new java.util.ArrayList<>();
        org.json.JSONArray subtitles = options.optJSONArray("subtitles");
        String preferredSubId =
                pendingSubtitleMount != null && !pendingSubtitleMount.cancelled
                        ? pendingSubtitleMount.targetId
                        : "";
        String persistedUserSubId = "";
        String persistedUserSubName = "";
        int firstValidSubIdx = -1;
        if (subtitles != null) {
            for (int i = 0; i < subtitles.length(); i++) {
                org.json.JSONObject sub = subtitles.optJSONObject(i);
                if (sub == null || sub.optString("url").isEmpty()) continue;
                if (firstValidSubIdx < 0) firstValidSubIdx = i;
                String sid = sub.optString("id", "").trim();
                if (sid.startsWith("marco_ext_sub_") || sid.startsWith("marco_ai_sub_")) {
                    persistedUserSubId = sid;
                    persistedUserSubName = sub.optString("name", "外挂字幕");
                }
            }
        }
        if (pendingSubtitleMount == null && !persistedUserSubId.isEmpty()) {
            pendingSubtitleMount =
                    new PendingSubtitleMount(persistedUserSubId, persistedUserSubName, null);
            preferredSubId = persistedUserSubId;
        }
        if (subtitles != null)
            for (int i = 0; i < subtitles.length(); i++) {
                org.json.JSONObject sub = subtitles.optJSONObject(i);
                if (sub == null || sub.optString("url").isEmpty()) continue;
                String subId = sub.optString("id", "").trim();
                if (subId.isEmpty()) subId = "marco_src_sub_" + i;
                int selFlags;
                if (!preferredSubId.isEmpty()) {
                    selFlags =
                            preferredSubId.equals(subId)
                                    ? (C.SELECTION_FLAG_DEFAULT | C.SELECTION_FLAG_FORCED)
                                    : 0;
                } else {
                    selFlags = (i == firstValidSubIdx ? C.SELECTION_FLAG_DEFAULT : 0);
                }
                MediaItem.SubtitleConfiguration.Builder subBuilder =
                        new MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.optString("url")))
                                .setId(subId)
                                .setMimeType(
                                        MediaOptions.subtitleMime(
                                                sub.optString("url"), sub.optString("mimeType")))
                                .setLabel(sub.optString("name", "外挂字幕"))
                                .setSelectionFlags(selFlags);
                String explicitLang = sub.optString("language", "").trim();
                if (!explicitLang.isEmpty()) {
                    subBuilder.setLanguage(explicitLang);
                }
                tracks.add(subBuilder.build());
            }
        item.setSubtitleConfigurations(tracks);
        if (!usingLocalClearKey) {
            org.json.JSONObject drm = options.optJSONObject("drm");
            String scheme =
                    drm == null
                            ? options.optString("drmScheme")
                            : drm.optString("scheme", drm.optString("type"));
            String license =
                    drm == null
                            ? options.optString("drmLicenseUrl")
                            : drm.optString("licenseUrl", drm.optString("licenseUri"));
            if (!scheme.isEmpty()) {
                java.util.UUID uuid = Util.getDrmUuid(scheme);
                if (uuid == null || !Cms.isHttp(license))
                    throw new IllegalArgumentException("来源缺少有效DRM许可配置");
                java.util.Map<String, String> licenseHeaders = new LinkedHashMap<>();
                if (drm != null && drm.optJSONObject("headers") != null)
                    MediaOptions.headers(licenseHeaders, drm.optJSONObject("headers"));
                item.setDrmConfiguration(
                        new MediaItem.DrmConfiguration.Builder(uuid)
                                .setLicenseUri(license)
                                .setLicenseRequestHeaders(licenseHeaders)
                                .build());
            }
        }
        return item.build();
    }

    /**
     * Pure-JVM helper that inserts or updates an external subtitle entry in {@code options} without
     * ever creating duplicate tracks for the same URI or the single AI bilingual track.
     *
     * @return {@code true} if a new track was inserted; {@code false} if an existing entry was
     *     updated in place.
     */
    static boolean upsertSubtitleTrackJson(
            org.json.JSONObject options, String url, String name, String mime) throws Exception {
        String legacyId =
                AiSubtitleTranslator.AI_TRACK_NAME.equals(name == null ? "" : name.trim())
                        ? "marco_ai_sub_legacy"
                        : "";
        return upsertSubtitleTrackJson(options, url, name, mime, legacyId);
    }

    static boolean upsertSubtitleTrackJson(
            org.json.JSONObject options, String url, String name, String mime, String trackId)
            throws Exception {
        if (options == null || url == null || url.trim().isEmpty()) return false;
        org.json.JSONArray tracks = options.optJSONArray("subtitles");
        if (tracks == null) {
            tracks = new org.json.JSONArray();
            options.put("subtitles", tracks);
        }
        String safeName = name == null ? "外挂字幕" : name;
        boolean hasExplicitId = trackId != null && !trackId.isEmpty();
        boolean isAiTrack = hasExplicitId && trackId.startsWith("marco_ai_sub_");
        org.json.JSONObject entry =
                new org.json.JSONObject()
                        .put("url", url)
                        .put("name", safeName)
                        .put("mimeType", mime == null ? "" : mime);
        if (hasExplicitId) {
            entry.put("id", trackId);
        }
        for (int i = 0; i < tracks.length(); i++) {
            org.json.JSONObject existing = tracks.optJSONObject(i);
            if (existing == null) continue;
            String existingUrl = existing.optString("url", "");
            String existingId = existing.optString("id", "");
            // Strictly match ONLY tracks confirmed to carry our app-generated marco_ai_sub_ ID
            // (never replacing source-provided external tracks that lack an ID or user-imported
            // tracks even when they share the exact same display name).
            boolean existingIsAppAi = existingId.startsWith("marco_ai_sub_");
            if (url.equals(existingUrl) || (isAiTrack && existingIsAppAi)) {
                tracks.put(i, entry);
                return false;
            }
        }
        tracks.put(entry);
        return true;
    }

    private volatile String activeAppAiTrackId = "";

    static boolean isAppGeneratedAiTrackFormatId(String formatId, String activeMountedAiTrackId) {
        return formatId != null
                && activeMountedAiTrackId != null
                && !activeMountedAiTrackId.isEmpty()
                && activeMountedAiTrackId.startsWith("marco_ai_sub_")
                && activeMountedAiTrackId.equals(formatId);
    }

    /**
     * Returns {@code true} ONLY when the text track at {@code trackIndex} is the actual subtitle
     * track mounted by Marco Movie's own AI translator (matched strictly by engine track identity,
     * never by display label prefix or title string).
     */
    public boolean isAppGeneratedAiSubtitleTrack(int trackIndex) {
        if (trackIndex < 0) return false;
        final String mountedId = activeAppAiTrackId;
        if (mountedId == null || mountedId.isEmpty()) return false;
        return onMain(
                () -> {
                    if (released || exo == null) return false;
                    int count = 0;
                    for (androidx.media3.common.Tracks.Group group :
                            exo.getCurrentTracks().getGroups()) {
                        if (group.getType() != C.TRACK_TYPE_TEXT) continue;
                        for (int i = 0; i < group.length; i++) {
                            if (group.isTrackSupported(i)) {
                                if (count++ == trackIndex) {
                                    androidx.media3.common.Format f = group.getTrackFormat(i);
                                    return f != null
                                            && isAppGeneratedAiTrackFormatId(f.id, mountedId);
                                }
                            }
                        }
                    }
                    return false;
                });
    }

    public void cancelPendingSubtitleMount() {
        if (pendingSubtitleMount == null) return;
        onMain(
                () -> {
                    if (pendingSubtitleMount != null) {
                        pendingSubtitleMount.cancelled = true;
                        pendingSubtitleMount = null;
                    }
                    return null;
                });
    }

    public void addExternalSubtitle(Uri subtitle, String name, String mime) {
        upsertExternalSubtitle(subtitle, name, mime, true, null);
    }

    public void upsertExternalSubtitle(
            Uri subtitle, String name, String mime, boolean reloadMediaSource) {
        upsertExternalSubtitle(subtitle, name, mime, reloadMediaSource, null);
    }

    /**
     * Mounts or updates an app-generated AI subtitle track with verified internal track ID ({@code
     * marco_ai_sub_<seq>}) so source-provided tracks sharing the "AI " prefix or identical display
     * name can never masquerade as our app's AI track.
     */
    public boolean upsertAiGeneratedSubtitle(
            Uri subtitle, String name, String mime, boolean reloadMediaSource, Runnable onMounted) {
        return upsertExternalSubtitleInternal(
                subtitle, name, mime, reloadMediaSource, onMounted, true);
    }

    /**
     * Mounts or updates an external subtitle track without duplicating existing AI tracks.
     *
     * <p>On Media3 reload, keeps the live overlay active and registers a {@link
     * PendingSubtitleMount}; {@code onMounted} runs ONLY inside {@code onTracksChanged} once Media3
     * confirms the target subtitle track itself is selected (never clearing early when another
     * pre-existing external subtitle is selected).
     */
    public boolean upsertExternalSubtitle(
            Uri subtitle, String name, String mime, boolean reloadMediaSource, Runnable onMounted) {
        return upsertExternalSubtitleInternal(
                subtitle, name, mime, reloadMediaSource, onMounted, false);
    }

    private boolean upsertExternalSubtitleInternal(
            Uri subtitle,
            String name,
            String mime,
            boolean reloadMediaSource,
            Runnable onMounted,
            boolean appGeneratedAi) {
        final String safeName = name == null ? "外挂字幕" : name;
        if (!appGeneratedAi) {
            AiSubtitleTranslator.cancelActiveTranslation();
        }
        return onMain(
                () -> {
                    check();
                    if (mediaSourceFactory == null) throw new IllegalStateException("请等待视频开始播放");
                    String targetId =
                            (appGeneratedAi ? "marco_ai_sub_" : "marco_ext_sub_")
                                    + (++subtitleMountSeq);
                    if (appGeneratedAi) {
                        activeAppAiTrackId = targetId;
                    }
                    upsertSubtitleTrackJson(options, subtitle.toString(), safeName, mime, targetId);
                    if (reloadMediaSource) {
                        if (pendingSubtitleMount != null) {
                            pendingSubtitleMount.cancelled = true;
                        }
                        pendingSubtitleMount =
                                new PendingSubtitleMount(targetId, safeName, onMounted);
                        // Re-enable text tracks up front so a prior "关闭字幕" selection never
                        // suppresses the newly imported external subtitle track on reload.
                        exo.setTrackSelectionParameters(
                                exo.getTrackSelectionParameters()
                                        .buildUpon()
                                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                        .build());
                        long position = exo.getCurrentPosition();
                        boolean play = exo.getPlayWhenReady();
                        exo.setMediaSource(playbackSource(uri), position);
                        exo.prepare();
                        exo.setPlayWhenReady(play);
                        return false;
                    }
                    return false;
                });
    }

    public void setSubtitleListener(SubtitleListener listener) {
        onMain(
                () -> {
                    subtitleListener = listener;
                    return null;
                });
    }

    public void setSpeed(float speed) {
        onMain(
                () -> {
                    check();
                    float clamped =
                            Math.max(0.25f, Math.min(PlayerSpeedSliderMath.MAX_SPEED, speed));
                    exo.setPlaybackSpeed(clamped);
                    return null;
                });
    }

    public float getSpeed() {
        return onMain(() -> released || exo == null ? 1.0f : exo.getPlaybackParameters().speed);
    }

    public void setRepeatOne(boolean repeat) {
        onMain(
                () -> {
                    check();
                    exo.setRepeatMode(repeat ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
                    return null;
                });
    }

    static String readableLanguage(String lang) {
        if (lang == null) return "";
        String l = lang.trim().toLowerCase(Locale.ROOT);
        if (l.isEmpty() || "und".equals(l) || "unknown".equals(l) || "zzz".equals(l)) return "";
        if (l.equals("zh-hans") || l.equals("zh-cn") || l.equals("zh_cn") || l.equals("chs")) {
            return "简体中文";
        }
        if (l.equals("zh-hant")
                || l.equals("zh-tw")
                || l.equals("zh_tw")
                || l.equals("zh-hk")
                || l.equals("cht")) {
            return "繁体中文";
        }
        if (l.equals("yue") || l.startsWith("yue-")) return "粤语";
        if (l.equals("zh")
                || l.startsWith("zh-")
                || l.equals("zho")
                || l.equals("chi")
                || l.equals("cmn")) {
            return "中文";
        }
        if (l.equals("en") || l.startsWith("en-") || l.equals("eng")) return "英语";
        if (l.equals("ja") || l.startsWith("ja-") || l.equals("jpn")) return "日语";
        if (l.equals("ko") || l.startsWith("ko-") || l.equals("kor")) return "韩语";
        if (l.equals("fr") || l.equals("fre") || l.equals("fra")) return "法语";
        if (l.equals("de") || l.equals("ger") || l.equals("deu")) return "德语";
        if (l.equals("es") || l.equals("spa")) return "西班牙语";
        if (l.equals("ru") || l.equals("rus")) return "俄语";
        if (l.equals("it") || l.equals("ita")) return "意大利语";
        if (l.equals("pt") || l.startsWith("pt-") || l.equals("por")) return "葡萄牙语";
        if (l.equals("ar") || l.equals("ara")) return "阿拉伯语";
        if (l.equals("hi") || l.equals("hin")) return "印地语";
        if (l.equals("id")
                || l.equals("ind")
                || l.equals("ms")
                || l.equals("msa")
                || l.equals("may")) {
            return "马来/印尼语";
        }
        if (l.equals("nl") || l.equals("dut") || l.equals("nld")) return "荷兰语";
        if (l.equals("pl") || l.equals("pol")) return "波兰语";
        if (l.equals("tr") || l.equals("tur")) return "土耳其语";
        if (l.equals("th") || l.equals("tha")) return "泰语";
        if (l.equals("vi") || l.equals("vie")) return "越南语";
        return lang.trim();
    }

    static java.util.List<String> disambiguateDuplicateTrackLabels(java.util.List<String> labels) {
        if (labels == null || labels.size() <= 1) return labels;
        java.util.Map<String, Integer> totals = new java.util.HashMap<>();
        for (int i = 0; i < labels.size(); i++) {
            String raw = labels.get(i);
            if (raw == null) continue;
            String base = raw.startsWith("✓ ") ? raw.substring(2) : raw;
            Integer prev = totals.get(base);
            totals.put(base, prev == null ? 1 : prev + 1);
        }
        boolean anyDupe = false;
        for (int c : totals.values()) {
            if (c > 1) {
                anyDupe = true;
                break;
            }
        }
        if (!anyDupe) return labels;
        java.util.Map<String, Integer> seq = new java.util.HashMap<>();
        java.util.List<String> out = new java.util.ArrayList<>(labels.size());
        for (int i = 0; i < labels.size(); i++) {
            String raw = labels.get(i);
            if (raw == null) {
                out.add("");
                continue;
            }
            boolean sel = raw.startsWith("✓ ");
            String base = sel ? raw.substring(2) : raw;
            Integer count = totals.get(base);
            if (count != null && count > 1) {
                int next = (seq.containsKey(base) ? seq.get(base) : 0) + 1;
                seq.put(base, next);
                int dot = base.indexOf(" · ");
                String numbered =
                        dot > 0
                                ? (base.substring(0, dot) + " #" + next + base.substring(dot))
                                : (base + " #" + next);
                out.add((sel ? "✓ " : "") + numbered);
            } else {
                out.add(raw);
            }
        }
        return out;
    }

    public java.util.List<VideoTrackOption> listVideoTracks() {
        return onMain(
                () -> {
                    java.util.List<VideoTrackOption> raw = new java.util.ArrayList<>();
                    if (released || exo == null) return raw;
                    int idx = 0;
                    for (androidx.media3.common.Tracks.Group group :
                            exo.getCurrentTracks().getGroups()) {
                        if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
                        for (int i = 0; i < group.length; i++) {
                            if (!group.isTrackSupported(i)) continue;
                            androidx.media3.common.Format f = group.getTrackFormat(i);
                            String codec = shortVideoCodec(f.sampleMimeType);
                            boolean hdr =
                                    (f.colorInfo != null
                                                    && androidx.media3.common.ColorInfo
                                                            .isTransferHdr(f.colorInfo))
                                            || MimeTypes.VIDEO_DOLBY_VISION.equals(
                                                    f.sampleMimeType);
                            raw.add(
                                    new VideoTrackOption(
                                            idx++,
                                            f.width,
                                            f.height,
                                            f.bitrate,
                                            f.frameRate,
                                            codec,
                                            hdr,
                                            group.isTrackSelected(i),
                                            f.label));
                        }
                    }
                    if (raw.isEmpty()) return raw;
                    androidx.media3.common.Format activeFmt = exo.getVideoFormat();
                    androidx.media3.common.VideoSize vs = exo.getVideoSize();
                    int activeW =
                            activeFmt != null && activeFmt.width > 0
                                    ? activeFmt.width
                                    : (vs != null ? vs.width : 0);
                    int activeH =
                            activeFmt != null && activeFmt.height > 0
                                    ? activeFmt.height
                                    : (vs != null ? vs.height : 0);
                    int activeBr = activeFmt != null ? activeFmt.bitrate : -1;
                    String activeCodec =
                            activeFmt != null ? shortVideoCodec(activeFmt.sampleMimeType) : "";
                    int decodedIdx =
                            VideoTrackOption.resolveActiveDecodedIndex(
                                    raw, activeW, activeH, activeBr, activeCodec);
                    if (decodedIdx < 0) return raw;
                    java.util.List<VideoTrackOption> out = new java.util.ArrayList<>(raw.size());
                    for (int i = 0; i < raw.size(); i++) {
                        VideoTrackOption t = raw.get(i);
                        out.add(
                                new VideoTrackOption(
                                        t.index,
                                        t.width,
                                        t.height,
                                        t.bitrateBps,
                                        t.frameRate,
                                        t.codec,
                                        t.hdr,
                                        t.index == decodedIdx,
                                        t.rawLabel));
                    }
                    return out;
                });
    }

    private volatile int manualVideoTrackIndex = -1;

    public int selectedVideoTrackIndex() {
        java.util.List<VideoTrackOption> tracks = listVideoTracks();
        for (int i = 0; i < tracks.size(); i++) {
            if (tracks.get(i).selected) return tracks.get(i).index;
        }
        return -1;
    }

    /** Returns {@code true} when automatic ABR selection policy is active (no manual override). */
    public boolean isAutoVideoTrackPolicy() {
        return onMain(
                () -> {
                    if (released || exo == null) return true;
                    if (manualVideoTrackIndex < 0) {
                        for (androidx.media3.common.TrackSelectionOverride ov :
                                exo.getTrackSelectionParameters().overrides.values()) {
                            if (ov != null && ov.getType() == C.TRACK_TYPE_VIDEO) {
                                return false;
                            }
                        }
                        return true;
                    }
                    return false;
                });
    }

    public int manualVideoTrackIndex() {
        return isAutoVideoTrackPolicy() ? -1 : manualVideoTrackIndex;
    }

    public VideoTrackOption.SelectionState videoTrackSelectionState() {
        boolean auto = isAutoVideoTrackPolicy();
        return new VideoTrackOption.SelectionState(
                auto,
                auto ? -1 : manualVideoTrackIndex(),
                selectedVideoTrackIndex(),
                activeDecodedResolution());
    }

    public String activeDecodedResolution() {
        return onMain(
                () -> {
                    if (released || exo == null) return "";
                    androidx.media3.common.Format vf = exo.getVideoFormat();
                    int w = vf != null && vf.width > 0 ? vf.width : exo.getVideoSize().width;
                    int h = vf != null && vf.height > 0 ? vf.height : exo.getVideoSize().height;
                    return (w > 0 && h > 0) ? (w + "×" + h) : "";
                });
    }

    public java.util.List<String> trackLabels(int type) {
        if (type == C.TRACK_TYPE_VIDEO) {
            java.util.List<VideoTrackOption> vTracks = listVideoTracks();
            java.util.List<String> labels = new java.util.ArrayList<>(vTracks.size());
            for (int i = 0; i < vTracks.size(); i++) {
                VideoTrackOption opt = vTracks.get(i);
                labels.add((opt.selected ? "✓ " : "") + opt.formatLabel());
            }
            return labels;
        }
        return onMain(
                () -> {
                    java.util.List<String> out = new java.util.ArrayList<>();
                    if (released || exo == null) return out;
                    for (androidx.media3.common.Tracks.Group group :
                            exo.getCurrentTracks().getGroups())
                        if (group.getType() == type)
                            for (int i = 0; i < group.length; i++)
                                if (group.isTrackSupported(i)) {
                                    androidx.media3.common.Format f = group.getTrackFormat(i);
                                    String rawLbl = f.label == null ? "" : f.label.trim();
                                    String langName = readableLanguage(f.language);
                                    String label;
                                    if (!rawLbl.isEmpty() && !langName.isEmpty()) {
                                        String rawBucket =
                                                SubtitlePreferenceStore.detectLangBucket(rawLbl);
                                        String langBucket =
                                                SubtitlePreferenceStore.detectLangBucket(langName);
                                        if (!rawBucket.isEmpty() && rawBucket.equals(langBucket)) {
                                            label = rawLbl;
                                        } else {
                                            label = rawLbl + " · " + langName;
                                        }
                                    } else if (!rawLbl.isEmpty()) {
                                        label = rawLbl;
                                    } else if (!langName.isEmpty()) {
                                        label = langName;
                                    } else {
                                        label = "轨道 " + (out.size() + 1);
                                    }
                                    if (type == C.TRACK_TYPE_AUDIO) {
                                        String codec = shortAudioCodec(f.sampleMimeType);
                                        if (!codec.isEmpty() && !label.contains(codec)) {
                                            label += " · " + codec;
                                        }
                                        if (f.channelCount > 0) {
                                            label += " · " + f.channelCount + " 声道";
                                        }
                                    } else if (type == C.TRACK_TYPE_TEXT) {
                                        if (MimeTypes.APPLICATION_PGS.equals(f.sampleMimeType)) {
                                            label += " · PGS 图形";
                                        } else if (MimeTypes.APPLICATION_VOBSUB.equals(
                                                f.sampleMimeType)) {
                                            label += " · DVD 图形";
                                        }
                                    } else if (f.channelCount > 0) {
                                        label += " · " + f.channelCount + " 声道";
                                    }
                                    out.add((group.isTrackSelected(i) ? "✓ " : "") + label);
                                }
                    return disambiguateDuplicateTrackLabels(out);
                });
    }

    public void selectTrack(int type, int index) {
        onMain(
                () -> {
                    check();
                    if (type == C.TRACK_TYPE_TEXT) {
                        if (pendingSubtitleMount != null) {
                            pendingSubtitleMount.cancelled = true;
                            pendingSubtitleMount = null;
                        }
                    }
                    androidx.media3.common.TrackSelectionParameters.Builder p =
                            exo.getTrackSelectionParameters()
                                    .buildUpon()
                                    .clearOverridesOfType(type)
                                    .setTrackTypeDisabled(type, index == -2);
                    if (index >= 0) {
                        int count = 0;
                        boolean found = false;
                        for (androidx.media3.common.Tracks.Group group :
                                exo.getCurrentTracks().getGroups()) {
                            if (group.getType() != type) continue;
                            for (int i = 0; i < group.length; i++) {
                                if (!group.isTrackSupported(i) || count++ != index) continue;
                                p.setOverrideForType(
                                        new androidx.media3.common.TrackSelectionOverride(
                                                group.getMediaTrackGroup(), i));
                                found = true;
                                break;
                            }
                            if (found) break;
                        }
                        if (!found) return null;
                    }
                    // Discard already-buffered adaptive segments when locking a different VOD
                    // representation. stop()/prepare() retains the timeline position and
                    // playWhenReady.
                    boolean reloadVideo =
                            type == C.TRACK_TYPE_VIDEO
                                    && index >= 0
                                    && !exo.isCurrentMediaItemLive()
                                    && selectedVideoTrackIndex() != index;
                    if (type == C.TRACK_TYPE_VIDEO) {
                        manualVideoTrackIndex = index;
                        p.clearViewportSizeConstraints()
                                .clearVideoSizeConstraints()
                                .setForceHighestSupportedBitrate(index < 0);
                    }
                    exo.setTrackSelectionParameters(p.build());
                    if (reloadVideo) {
                        exo.stop();
                        exo.prepare();
                    }
                    return null;
                });
    }

    public void release() {
        RequestScope activeScope = probeScope;
        if (activeScope != null) activeScope.cancel();
        Runnable detachAndScheduleRelease =
                () -> {
                    if (released) return;
                    released = true;
                    activeAppAiTrackId = "";
                    preparation++;
                    RequestScope current = probeScope;
                    if (current != null) current.cancel();
                    final ExoPlayer doomed = exo;
                    if (doomed != null) {
                        try {
                            doomed.setVolume(0f);
                            doomed.setPlayWhenReady(false);
                            doomed.clearVideoSurface();
                        } catch (Throwable ignored) {
                        }
                        // Defer synchronous MediaCodec/DataSource ConditionVariable.block() off the
                        // immediate Back-navigation UI frame so returning from any video page
                        // starts
                        // its transition on the very next VSYNC (< 8ms) with zero main-thread
                        // freeze.
                        main.postDelayed(
                                () -> {
                                    try {
                                        doomed.stop();
                                    } catch (Throwable ignored) {
                                    }
                                    try {
                                        doomed.release();
                                    } catch (Throwable ignored) {
                                    }
                                },
                                180L);
                    }
                };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachAndScheduleRelease.run();
        } else {
            main.post(detachAndScheduleRelease);
        }
    }

    private static int milliseconds(long value) {
        return value == C.TIME_UNSET || value < 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, value);
    }

    private void check() {
        if (released || exo == null) throw new IllegalStateException("Player released");
    }

    private <T> T onMain(Callable<T> work) {
        if (Looper.myLooper() == Looper.getMainLooper())
            try {
                return work.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        FutureTask<T> task = new FutureTask<>(work);
        if (!main.post(task)) throw new IllegalStateException("Main looper unavailable");
        try {
            return task.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Player call interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IllegalStateException(cause);
        } catch (java.util.concurrent.TimeoutException e) {
            task.cancel(false);
            throw new IllegalStateException("Player UI thread timed out", e);
        }
    }

    static final class LoadControlProfile {
        final int minBufferMs;
        final int maxBufferMs;
        final int startBufferMs;
        final int rebufferMs;
        final int targetBufferBytes;
        final boolean prioritizeTimeOverSize;

        LoadControlProfile(
                int minBufferMs,
                int maxBufferMs,
                int startBufferMs,
                int rebufferMs,
                int targetBufferBytes,
                boolean prioritizeTimeOverSize) {
            this.minBufferMs = minBufferMs;
            this.maxBufferMs = maxBufferMs;
            this.startBufferMs = startBufferMs;
            this.rebufferMs = rebufferMs;
            this.targetBufferBytes = targetBufferBytes;
            this.prioritizeTimeOverSize = prioritizeTimeOverSize;
        }
    }

    static int resolveEffectiveMemoryClassMb(
            int normalMemoryClassMb,
            int largeMemoryClassMb,
            boolean hasLargeHeapFlag,
            boolean lowRamDevice) {
        return resolveEffectiveMemoryClassMb(
                normalMemoryClassMb, largeMemoryClassMb, hasLargeHeapFlag, lowRamDevice, 0L);
    }

    static int resolveEffectiveMemoryClassMb(
            int normalMemoryClassMb,
            int largeMemoryClassMb,
            boolean hasLargeHeapFlag,
            boolean lowRamDevice,
            long runtimeMaxMemoryBytes) {
        int base = normalMemoryClassMb > 0 ? normalMemoryClassMb : 256;
        int resolved =
                (lowRamDevice || !hasLargeHeapFlag) ? base : Math.max(base, largeMemoryClassMb);
        if (runtimeMaxMemoryBytes > 0L) {
            int runtimeCapMb = (int) Math.max(16L, runtimeMaxMemoryBytes / (1024L * 1024L));
            resolved = Math.min(resolved, runtimeCapMb);
        }
        return resolved;
    }

    static final class ResilientDefaultLoadControl
            extends androidx.media3.exoplayer.DefaultLoadControl {
        private final androidx.media3.exoplayer.upstream.DefaultAllocator allocatorRef;
        private final long emergencyCeilingBytes;

        ResilientDefaultLoadControl(
                androidx.media3.exoplayer.upstream.DefaultAllocator allocator,
                LoadControlProfile profile,
                int backBufferDurationMs) {
            this(allocator, profile, backBufferDurationMs, backBufferDurationMs <= 0);
        }

        ResilientDefaultLoadControl(
                androidx.media3.exoplayer.upstream.DefaultAllocator allocator,
                LoadControlProfile profile,
                int backBufferDurationMs,
                boolean lowRamOrSmallHeap) {
            super(
                    allocator,
                    profile.minBufferMs,
                    profile.maxBufferMs,
                    profile.startBufferMs,
                    profile.rebufferMs,
                    profile.targetBufferBytes,
                    profile.prioritizeTimeOverSize,
                    backBufferDurationMs,
                    false);
            this.allocatorRef = allocator;
            this.emergencyCeilingBytes =
                    lowRamOrSmallHeap
                            ? (((long) profile.targetBufferBytes * 5L) / 4L)
                            : Math.min(
                                    256L * 1024L * 1024L,
                                    Math.max(
                                            (long) profile.targetBufferBytes + 16L * 1024L * 1024L,
                                            ((long) profile.targetBufferBytes * 3L) / 2L));
        }

        long emergencyCeilingBytesForTest() {
            return emergencyCeilingBytes;
        }

        @Override
        public boolean shouldContinueLoading(
                androidx.media3.exoplayer.LoadControl.Parameters parameters) {
            if (super.shouldContinueLoading(parameters)) {
                return true;
            }
            return parameters != null
                    && parameters.bufferedDurationUs >= 0L
                    && parameters.bufferedDurationUs < 3_500_000L
                    && allocatorRef != null
                    && allocatorRef.getTotalBytesAllocated() < emergencyCeilingBytes;
        }
    }

    /**
     * Scales Media3 buffer ceilings to device heap limits so 1GB-RAM Android 6.0.1 TVs (e.g., MiTV
     * OS 1.3.130 with 96–128MB heap) and 2GB TV boxes streaming multi-GB 4K MKVs never OOM from
     * unbounded time-prioritized allocations.
     */
    static LoadControlProfile resolveLoadControlProfile(
            int memoryClassMb, boolean lowRamDevice, int userBufferSeconds, boolean ijkMode) {
        int userBufferMs = Math.max(15, Math.min(60, userBufferSeconds)) * 1000;
        int startBufferMs = ijkMode ? 180 : 200;
        int rebufferMs = ijkMode ? 550 : 650;
        if (lowRamDevice || (memoryClassMb > 0 && memoryClassMb <= 128)) {
            int maxBuf = Math.max(10000, Math.min(userBufferMs, 16000));
            return new LoadControlProfile(
                    6000, maxBuf, startBufferMs, rebufferMs, 16 * 1024 * 1024, false);
        }
        if (memoryClassMb > 0 && memoryClassMb <= 256) {
            int maxBuf = Math.max(15000, Math.min(userBufferMs, 30000));
            return new LoadControlProfile(
                    Math.min(10000, maxBuf),
                    maxBuf,
                    startBufferMs,
                    rebufferMs,
                    32 * 1024 * 1024,
                    false);
        }
        if (memoryClassMb >= 384) {
            int minBuf = Math.min(15000, userBufferMs);
            int maxBuf = Math.max(30000, userBufferMs);
            return new LoadControlProfile(
                    minBuf, maxBuf, startBufferMs, rebufferMs, 128 * 1024 * 1024, false);
        }
        int minBuf = Math.min(12000, userBufferMs);
        int maxBuf = Math.max(20000, userBufferMs);
        return new LoadControlProfile(
                minBuf, maxBuf, startBufferMs, rebufferMs, 64 * 1024 * 1024, false);
    }

    /**
     * Detects premature progressive EOF (e.g., upstream HTTP connection reset on an online MKV)
     * well before the real end of the title so the player can seamlessly reconnect at the current
     * timestamp instead of prematurely ending playback.
     */
    static boolean isPrematureProgressiveEnd(boolean live, int positionMs, int durationMs) {
        return !live
                && durationMs >= 60_000
                && positionMs >= 5_000
                && positionMs < durationMs - 15_000;
    }

    /** API-23-safe startup indicator read from ExoPlayer loader threads. */
    interface StartupState {
        boolean isPlaybackStarted();
    }

    static boolean isSocketTimeout(Throwable error) {
        Throwable cur = error;
        for (int depth = 0; cur != null && depth < 5; depth++) {
            if (cur instanceof java.net.SocketTimeoutException) return true;
            cur = cur.getCause();
        }
        return false;
    }

    static final class ResilientLoadErrorPolicy
            extends androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy {
        private final boolean live;
        private final StartupState startupState;

        ResilientLoadErrorPolicy(boolean live) {
            this(live, null);
        }

        ResilientLoadErrorPolicy(boolean live, StartupState startupState) {
            super(live ? 4 : 6);
            this.live = live;
            this.startupState = startupState;
        }

        private boolean isStarted() {
            return startupState == null || startupState.isPlaybackStarted();
        }

        @Override
        public int getMinimumLoadableRetryCount(int dataType) {
            if (!isStarted()) {
                return 1;
            }
            return live ? 4 : 6;
        }

        @Override
        public long getRetryDelayMsFor(LoadErrorInfo loadErrorInfo) {
            if (loadErrorInfo == null || loadErrorInfo.exception == null) {
                return C.TIME_UNSET;
            }
            java.io.IOException ex = loadErrorInfo.exception;
            if (ex instanceof androidx.media3.common.ParserException
                    || ex instanceof java.io.FileNotFoundException) {
                return C.TIME_UNSET;
            }
            if (ex
                    instanceof
                    androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                int code =
                        ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                                        ex)
                                .responseCode;
                if (code == 400 || code == 401 || code == 403 || code == 404 || code == 410) {
                    return C.TIME_UNSET;
                }
            }
            if (!isStarted()) {
                if (isSocketTimeout(ex) || loadErrorInfo.errorCount > 1) {
                    return C.TIME_UNSET;
                }
                return 400L;
            }
            long cap = live ? 2500L : 4000L;
            return Math.min(cap, 500L * Math.max(1, loadErrorInfo.errorCount));
        }
    }

    /**
     * Transparently chains loopback 206 byte-range chunks for {@link LocalProxy}.
     *
     * <p>Media3's {@code DefaultHttpDataSource} computes stream length from {@code (b - a + 1)}
     * rather than {@code /total}, which would otherwise truncate multi-GB MKV/MP4 files at the
     * first chunk. This wrapper exposes {@code total - position} to the extractor, chains
     * subsequent chunks on demand, retries transient chunk drops/truncations from exact byte
     * offsets, and closes each chunk cleanly in sub-millisecond time when {@code MatroskaExtractor}
     * seeks to end-of-file {@code Cues}.
     */
    static final class ChunkedProxyDataSource implements androidx.media3.datasource.DataSource {
        static final String HEADER_CHUNKED_CLIENT = "X-Movie-Chunked-Client";
        static final int MAX_CHUNK_RETRIES = 3;
        private static final long[] CHUNK_RETRY_BACKOFF_MS = {250L, 600L, 1200L};
        static final java.util.concurrent.atomic.AtomicInteger ACTIVE_CHUNK_RETRIES =
                new java.util.concurrent.atomic.AtomicInteger(0);

        static final class Factory implements androidx.media3.datasource.DataSource.Factory {
            private final androidx.media3.datasource.DataSource.Factory innerFactory;
            private final StartupState startupState;

            Factory(androidx.media3.datasource.DataSource.Factory innerFactory) {
                this(innerFactory, null);
            }

            Factory(
                    androidx.media3.datasource.DataSource.Factory innerFactory,
                    StartupState startupState) {
                this.innerFactory = innerFactory;
                this.startupState = startupState;
            }

            @Override
            public androidx.media3.datasource.DataSource createDataSource() {
                return new ChunkedProxyDataSource(innerFactory.createDataSource(), startupState);
            }
        }

        private final androidx.media3.datasource.DataSource inner;
        private final StartupState startupState;
        private androidx.media3.datasource.DataSpec baseSpec;
        private Uri lastUri;
        private Map<String, java.util.List<String>> lastHeaders = Collections.emptyMap();
        private boolean innerOpen;
        private boolean chunkMode;
        private long totalLength = C.LENGTH_UNSET;
        private long currentPos;
        private long chunkRemaining;
        private int consecutiveReadRecoveries;

        ChunkedProxyDataSource(androidx.media3.datasource.DataSource inner) {
            this(inner, null);
        }

        ChunkedProxyDataSource(
                androidx.media3.datasource.DataSource inner, StartupState startupState) {
            this.inner = inner;
            this.startupState = startupState;
        }

        static int resolveOpenMaxRetries(long position, boolean playbackStarted, Throwable error) {
            if (!playbackStarted && position == 0L) {
                return isSocketTimeout(error) ? 0 : 1;
            }
            return MAX_CHUNK_RETRIES;
        }

        static boolean isRetryableChunkError(Throwable error) {
            if (error == null || Thread.currentThread().isInterrupted()) return false;
            if (isSocketTimeout(error)) return true;
            if (error instanceof java.io.InterruptedIOException) return false;
            if (error
                    instanceof
                    androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                int code =
                        ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                                        error)
                                .responseCode;
                return code == 408 || code == 429 || (code >= 500 && code < 600);
            }
            return error instanceof java.io.IOException;
        }

        private static void sleepRetryBackoff(int attempt) throws java.io.IOException {
            int idx = Math.max(0, Math.min(CHUNK_RETRY_BACKOFF_MS.length - 1, attempt));
            ACTIVE_CHUNK_RETRIES.incrementAndGet();
            try {
                Thread.sleep(CHUNK_RETRY_BACKOFF_MS[idx]);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("Interrupted during chunk retry");
            } finally {
                ACTIVE_CHUNK_RETRIES.decrementAndGet();
            }
        }

        @Override
        public void addTransferListener(androidx.media3.datasource.TransferListener listener) {
            inner.addTransferListener(listener);
        }

        @Override
        public long open(androidx.media3.datasource.DataSpec spec) throws java.io.IOException {
            closeInnerQuietly();
            baseSpec = spec;
            chunkMode = false;
            totalLength = C.LENGTH_UNSET;
            currentPos = Math.max(0L, spec.position);
            chunkRemaining = 0L;
            consecutiveReadRecoveries = 0;
            lastUri = spec.uri;
            lastHeaders = Collections.emptyMap();

            boolean eligible =
                    spec.uri != null
                            && ProxyAddress.isLoopbackHost(spec.uri.getHost())
                            && spec.length == C.LENGTH_UNSET;
            if (!eligible) {
                long len = inner.open(spec);
                innerOpen = true;
                if (inner.getUri() != null) lastUri = inner.getUri();
                lastHeaders = inner.getResponseHeaders();
                return len;
            }

            boolean started = startupState == null || startupState.isPlaybackStarted();
            java.io.IOException lastError = null;
            for (int attempt = 0; attempt <= MAX_CHUNK_RETRIES; attempt++) {
                try {
                    long innerLen = inner.open(buildChunkSpec(spec, currentPos));
                    innerOpen = true;
                    if (inner.getUri() != null) lastUri = inner.getUri();
                    lastHeaders = inner.getResponseHeaders();
                    long[] cr = parseResponseContentRange(lastHeaders);
                    if (cr != null && (cr[2] == C.LENGTH_UNSET || cr[2] > currentPos)) {
                        if (cr[0] > currentPos || cr[1] < currentPos) {
                            throw new java.io.IOException(
                                    "Unexpected Content-Range "
                                            + cr[0]
                                            + "-"
                                            + cr[1]
                                            + " at offset "
                                            + currentPos);
                        }
                        if (cr[0] < currentPos) {
                            skipInnerFully(currentPos - cr[0]);
                        }
                        chunkMode = true;
                        totalLength = cr[2];
                        chunkRemaining = (cr[1] - currentPos) + 1L;
                        return totalLength != C.LENGTH_UNSET
                                ? (totalLength - currentPos)
                                : C.LENGTH_UNSET;
                    }
                    return innerLen;
                } catch (java.io.IOException e) {
                    closeInnerQuietly();
                    lastError = e;
                    int maxRetries = resolveOpenMaxRetries(currentPos, started, e);
                    if (attempt >= maxRetries || !isRetryableChunkError(e)) {
                        throw e;
                    }
                    sleepRetryBackoff(attempt);
                } catch (RuntimeException e) {
                    closeInnerQuietly();
                    throw e;
                }
            }
            throw lastError != null ? lastError : new java.io.IOException("Chunk open failed");
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
            if (length == 0) return 0;
            if (!chunkMode) {
                return inner.read(buffer, offset, length);
            }
            if (totalLength != C.LENGTH_UNSET && currentPos >= totalLength) {
                return C.RESULT_END_OF_INPUT;
            }
            while (true) {
                while (chunkRemaining <= 0L) {
                    if (totalLength != C.LENGTH_UNSET && currentPos >= totalLength) {
                        return C.RESULT_END_OF_INPUT;
                    }
                    if (!openNextChunk()) {
                        return C.RESULT_END_OF_INPUT;
                    }
                }
                int toRead = (int) Math.min((long) length, chunkRemaining);
                try {
                    int n = inner.read(buffer, offset, toRead);
                    if (n == C.RESULT_END_OF_INPUT) {
                        if (totalLength != C.LENGTH_UNSET && currentPos >= totalLength) {
                            return C.RESULT_END_OF_INPUT;
                        }
                        if (consecutiveReadRecoveries < MAX_CHUNK_RETRIES
                                && !Thread.currentThread().isInterrupted()) {
                            int attempt = consecutiveReadRecoveries++;
                            closeInnerQuietly();
                            chunkRemaining = 0L;
                            sleepRetryBackoff(attempt);
                            continue;
                        }
                        throw new java.io.EOFException(
                                "Chunk stream truncated at offset "
                                        + currentPos
                                        + " (missing "
                                        + chunkRemaining
                                        + " bytes)");
                    }
                    if (n > 0) {
                        consecutiveReadRecoveries = 0;
                        currentPos += n;
                        chunkRemaining -= n;
                    }
                    return n;
                } catch (java.io.IOException e) {
                    if (consecutiveReadRecoveries < MAX_CHUNK_RETRIES && isRetryableChunkError(e)) {
                        int attempt = consecutiveReadRecoveries++;
                        closeInnerQuietly();
                        chunkRemaining = 0L;
                        sleepRetryBackoff(attempt);
                        continue;
                    }
                    throw e;
                }
            }
        }

        @Override
        public Uri getUri() {
            Uri active = innerOpen ? inner.getUri() : null;
            return active != null ? active : lastUri;
        }

        @Override
        public Map<String, java.util.List<String>> getResponseHeaders() {
            return innerOpen ? inner.getResponseHeaders() : lastHeaders;
        }

        @Override
        public void close() throws java.io.IOException {
            chunkMode = false;
            chunkRemaining = 0L;
            consecutiveReadRecoveries = 0;
            closeInner();
        }

        private boolean openNextChunk() throws java.io.IOException {
            java.io.IOException lastError = null;
            for (int attempt = 0; attempt <= MAX_CHUNK_RETRIES; attempt++) {
                closeInnerQuietly();
                long innerLen;
                try {
                    innerLen = inner.open(buildChunkSpec(baseSpec, currentPos));
                    innerOpen = true;
                } catch (androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException e) {
                    closeInnerQuietly();
                    if (e.responseCode == 416
                            && (totalLength == C.LENGTH_UNSET || currentPos >= totalLength)) {
                        return false;
                    }
                    lastError = e;
                    if (attempt >= MAX_CHUNK_RETRIES || !isRetryableChunkError(e)) {
                        throw e;
                    }
                    sleepRetryBackoff(attempt);
                    continue;
                } catch (java.io.IOException e) {
                    closeInnerQuietly();
                    lastError = e;
                    if (attempt >= MAX_CHUNK_RETRIES || !isRetryableChunkError(e)) {
                        throw e;
                    }
                    sleepRetryBackoff(attempt);
                    continue;
                }
                try {
                    if (inner.getUri() != null) lastUri = inner.getUri();
                    lastHeaders = inner.getResponseHeaders();
                    long[] cr = parseResponseContentRange(lastHeaders);
                    if (cr != null) {
                        if (cr[2] > 0) {
                            totalLength = cr[2];
                        }
                        if (cr[0] > currentPos || cr[1] < currentPos) {
                            throw new java.io.IOException(
                                    "Unexpected Content-Range "
                                            + cr[0]
                                            + "-"
                                            + cr[1]
                                            + " at offset "
                                            + currentPos);
                        }
                        if (cr[0] < currentPos) {
                            skipInnerFully(currentPos - cr[0]);
                        }
                        chunkRemaining = (cr[1] - currentPos) + 1L;
                        return chunkRemaining > 0L;
                    }
                    if (innerLen == 0L) {
                        return false;
                    }
                    chunkRemaining = innerLen != C.LENGTH_UNSET ? innerLen : Long.MAX_VALUE;
                    return true;
                } catch (java.io.IOException e) {
                    closeInnerQuietly();
                    lastError = e;
                    if (attempt >= MAX_CHUNK_RETRIES || !isRetryableChunkError(e)) {
                        throw e;
                    }
                    sleepRetryBackoff(attempt);
                } catch (RuntimeException e) {
                    closeInnerQuietly();
                    throw e;
                }
            }
            throw lastError != null ? lastError : new java.io.IOException("Next chunk open failed");
        }

        private void skipInnerFully(long bytesToSkip) throws java.io.IOException {
            if (bytesToSkip <= 0L) return;
            byte[] scratch = new byte[(int) Math.min(16384L, bytesToSkip)];
            long remaining = bytesToSkip;
            while (remaining > 0L) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new java.io.InterruptedIOException();
                }
                int n = inner.read(scratch, 0, (int) Math.min((long) scratch.length, remaining));
                if (n == C.RESULT_END_OF_INPUT) {
                    throw new java.io.EOFException(
                            "Unexpected EOF skipping " + bytesToSkip + " bytes");
                }
                remaining -= n;
            }
        }

        private void closeInner() throws java.io.IOException {
            if (innerOpen) {
                innerOpen = false;
                inner.close();
            }
        }

        private void closeInnerQuietly() {
            if (innerOpen) {
                innerOpen = false;
                try {
                    inner.close();
                } catch (java.io.IOException ignored) {
                }
            }
        }

        private static androidx.media3.datasource.DataSpec buildChunkSpec(
                androidx.media3.datasource.DataSpec template, long offset) {
            Map<String, String> reqHeaders = new LinkedHashMap<>(template.httpRequestHeaders);
            reqHeaders.put(HEADER_CHUNKED_CLIENT, "1");
            reqHeaders.put("Range", "bytes=" + offset + "-");
            return template.buildUpon()
                    .setPosition(offset)
                    .setLength(C.LENGTH_UNSET)
                    .setHttpRequestHeaders(reqHeaders)
                    .build();
        }

        private static long[] parseResponseContentRange(
                Map<String, java.util.List<String>> responseHeaders) {
            if (responseHeaders == null) return null;
            for (Map.Entry<String, java.util.List<String>> e : responseHeaders.entrySet()) {
                if (e.getKey() != null
                        && "Content-Range".equalsIgnoreCase(e.getKey())
                        && e.getValue() != null
                        && !e.getValue().isEmpty()) {
                    long[] parsed = LocalProxy.parseContentRange(e.getValue().get(0));
                    if (parsed != null) {
                        if (parsed[2] < 0) parsed[2] = C.LENGTH_UNSET;
                        return parsed;
                    }
                }
            }
            return null;
        }
    }
}
