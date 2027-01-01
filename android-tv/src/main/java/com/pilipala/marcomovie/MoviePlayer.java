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
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer.DecoderInitializationException;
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

    interface OnPlayIntentListener {
        void changed(boolean wantsPlayback);
    }

    private OnPlayIntentListener playIntentListener;

    void setOnPlayIntentListener(OnPlayIntentListener listener) {
        playIntentListener = listener;
    }

    // Called on the main looper. Buffering alone must never release the screen.
    protected final void notifyPlayIntent(boolean wantsPlayback) {
        if (playIntentListener != null) playIntentListener.changed(wantsPlayback);
    }

    /** Optional TV marker observer, not a command or a seek request acknowledgement. */
    interface OnSeekPositionListener {
        void position(MoviePlayer player, long actualPosition);
    }

    private OnSeekPositionListener seekPositionListener;
    private final Object seekClockLock = new Object();
    private volatile long seekGeneration;
    private volatile long completedSeekGeneration;
    private volatile int lastSeekTargetMs = -1;
    private volatile int lastSeekPrePosMs = -1;
    private volatile long exoPendingSeekGen;
    private int lastRequestedSeekTargetMs = -1;
    private boolean zeroSnapbackRecoveryAttempted;
    private volatile boolean exoSeekDiscontinuitySeen;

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

    protected final long beginSeek(int targetMs, int prePosMs) {
        synchronized (seekClockLock) {
            lastSeekTargetMs = Math.max(0, targetMs);
            lastSeekPrePosMs = prePosMs;
            seekGeneration++;
            return seekGeneration;
        }
    }

    protected final void confirmSeekCompleted(long targetGen) {
        synchronized (seekClockLock) {
            if (targetGen <= 0L) return;
            long bounded = Math.min(targetGen, seekGeneration);
            if (bounded > completedSeekGeneration) {
                completedSeekGeneration = bounded;
            }
        }
    }

    protected final void resetSeekClockState() {
        synchronized (seekClockLock) {
            seekGeneration = 0L;
            completedSeekGeneration = 0L;
            lastSeekTargetMs = -1;
            lastSeekPrePosMs = -1;
        }
    }

    boolean supportsSeekConfirmation() {
        return true;
    }

    boolean isSeekInFlight() {
        return supportsSeekConfirmation() && seekGeneration > completedSeekGeneration;
    }

    long seekGeneration() {
        return seekGeneration;
    }

    long completedSeekGeneration() {
        return completedSeekGeneration;
    }

    int lastSeekTargetMs() {
        return lastSeekTargetMs;
    }

    int lastSeekPrePosMs() {
        return lastSeekPrePosMs;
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

    private OnTextTracksChangedListener textTracksChangedListener;
    private OnAudioTracksChangedListener audioTracksChangedListener;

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

    private static volatile String sDefaultUserAgent = null;
    private static volatile OkHttpClient sharedMediaHttp;
    private static final int MEDIA_SOCKET_RCVBUF_BYTES = 512 * 1024;

    private static javax.net.SocketFactory buildHighThroughputSocketFactory() {
        final javax.net.SocketFactory delegate = javax.net.SocketFactory.getDefault();
        return new javax.net.SocketFactory() {
            private java.net.Socket tune(java.net.Socket s) {
                if (s != null) {
                    try {
                        s.setReceiveBufferSize(MEDIA_SOCKET_RCVBUF_BYTES);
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
                return tune(delegate.createSocket());
            }

            @Override
            public java.net.Socket createSocket(String host, int port) throws java.io.IOException {
                return tune(delegate.createSocket(host, port));
            }

            @Override
            public java.net.Socket createSocket(
                    String host, int port, java.net.InetAddress localHost, int localPort)
                    throws java.io.IOException {
                return tune(delegate.createSocket(host, port, localHost, localPort));
            }

            @Override
            public java.net.Socket createSocket(java.net.InetAddress host, int port)
                    throws java.io.IOException {
                return tune(delegate.createSocket(host, port));
            }

            @Override
            public java.net.Socket createSocket(
                    java.net.InetAddress address,
                    int port,
                    java.net.InetAddress localAddress,
                    int localPort)
                    throws java.io.IOException {
                return tune(delegate.createSocket(address, port, localAddress, localPort));
            }
        };
    }

    static OkHttpClient mediaHttpClient() {
        OkHttpClient existing = sharedMediaHttp;
        if (existing != null) return existing;
        synchronized (MoviePlayer.class) {
            if (sharedMediaHttp == null) {
                Cms.ensureApi23RootTrust();
                java.util.concurrent.ThreadPoolExecutor exec =
                        new java.util.concurrent.ThreadPoolExecutor(
                                4,
                                32,
                                30L,
                                TimeUnit.SECONDS,
                                new java.util.concurrent.LinkedBlockingQueue<Runnable>(),
                                r -> {
                                    Thread t = new Thread(r, "marco-tv-media-http");
                                    t.setDaemon(true);
                                    return t;
                                });
                exec.allowCoreThreadTimeOut(true);
                okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher(exec);
                dispatcher.setMaxRequests(64);
                dispatcher.setMaxRequestsPerHost(24);
                OkHttpClient.Builder builder =
                        new OkHttpClient.Builder()
                                .dispatcher(dispatcher)
                                .dns(TvDualStackHttp.dualStackSystemDns())
                                .proxySelector(TvDualStackHttp.dynamicProxySelector())
                                .connectionSpecs(TvDualStackHttp.tlsConnectionSpecs())
                                .socketFactory(buildHighThroughputSocketFactory())
                                .connectTimeout(20, TimeUnit.SECONDS)
                                .readTimeout(45, TimeUnit.SECONDS)
                                .followRedirects(true)
                                .followSslRedirects(true)
                                .retryOnConnectionFailure(true)
                                .fastFallback(true)
                                .connectionPool(new ConnectionPool(24, 5, TimeUnit.MINUTES))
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
                                        });
                TvDualStackHttp.applyApi23TrustIfNeeded(builder);
                sharedMediaHttp = builder.build();
            }
            return sharedMediaHttp;
        }
    }

    /**
     * Resolves an honest heap/memory tier for Media3 buffer and chunk-size ceilings.
     *
     * <p>Because {@code AndroidManifest.xml} declares {@code android:largeHeap="true"}, naive
     * {@code getLargeMemoryClass()} inflates 1.5–2 GB 32-bit Android 9 TVs ({@code memoryClass=192})
     * to 512 MB, bypassing the 192 MB load-control and progressive-chunk guardrails and exposing
     * Media3 seeks to silent LMK kills. Only devices with {@code baseClassMb >= 256} and {@code
     * >= 2.6 GB} physical RAM opt into the larger heap tier.
     */
    static int resolveEffectiveMemoryClassMb(
            int baseClassMb,
            int largeClassMb,
            boolean lowRam,
            boolean largeHeapFlag,
            long totalMemBytes,
            int sdkInt,
            boolean is64Bit) {
        int safeBase = baseClassMb > 0 ? baseClassMb : 128;
        if (lowRam || safeBase <= 192) {
            return safeBase;
        }
        if (totalMemBytes > 0L && totalMemBytes < 2600L * 1024L * 1024L) {
            return safeBase;
        }
        if (largeHeapFlag && largeClassMb > safeBase) {
            if (!is64Bit && sdkInt > 0 && sdkInt <= 29) {
                return Math.min(largeClassMb, 384);
            }
            return largeClassMb;
        }
        return safeBase;
    }

    static int effectiveMemoryClassMb(Context context) {
        if (context == null) return 128;
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager)
                            context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return 128;
            boolean lowRam = android.os.Build.VERSION.SDK_INT >= 19 && am.isLowRamDevice();
            int base = am.getMemoryClass();
            int large = am.getLargeMemoryClass();
            boolean largeHeapFlag =
                    context.getApplicationInfo() != null
                            && (context.getApplicationInfo().flags
                                            & android.content.pm.ApplicationInfo.FLAG_LARGE_HEAP)
                                    != 0;
            long totalMem = 0L;
            try {
                android.app.ActivityManager.MemoryInfo mi =
                        new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                totalMem = mi.totalMem;
            } catch (Throwable ignored) {
            }
            boolean is64Bit = false;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 23) {
                    is64Bit = android.os.Process.is64Bit();
                }
            } catch (Throwable ignored) {
            }
            return resolveEffectiveMemoryClassMb(
                    base,
                    large,
                    lowRam,
                    largeHeapFlag,
                    totalMem,
                    android.os.Build.VERSION.SDK_INT,
                    is64Bit);
        } catch (Throwable ignored) {
            return 128;
        }
    }

    /**
     * Gates Media3 hardware tunneled playback. Android 9 (API 28) and older TV OMX/AudioHAL
     * tunneling sessions frequently abort natively during {@code MediaCodecVideoRenderer} seek
     * flush/position resets, whereas IJK compat disables tunneling and survives.
     */
    static boolean shouldEnableTunneledPlayback(
            int sdkInt,
            boolean ijkMode,
            boolean dv5GlToneMap,
            int decoderMode,
            boolean prefEnabled) {
        if (!prefEnabled || ijkMode || dv5GlToneMap || decoderMode == 2 || decoderMode == 3) {
            return false;
        }
        return sdkInt >= 29;
    }

    /**
     * Returns whether rapid consecutive {@code seekTo} calls while a prior seek discontinuity is
     * still in flight should be coalesced to avoid back-to-back native OMX {@code MediaCodec.flush}
     * storms on Android 6–10 TVs.
     */
    static boolean shouldCoalesceInFlightSeek(
            int sdkInt,
            boolean seekDiscontinuitySeen,
            long elapsedSinceLastFlushMs,
            long coalesceWindowMs) {
        return sdkInt > 0
                && sdkInt <= 29
                && !seekDiscontinuitySeen
                && elapsedSinceLastFlushMs >= 0L
                && elapsedSinceLastFlushMs < coalesceWindowMs;
    }

    static final class SafeExoTrackSelection
            extends androidx.media3.exoplayer.trackselection.ForwardingTrackSelection {
        SafeExoTrackSelection(androidx.media3.exoplayer.trackselection.ExoTrackSelection inner) {
            super(inner);
        }

        @Override
        public boolean excludeTrack(int index, long exclusionDurationMs) {
            if (index < 0 || index >= length()) return false;
            return super.excludeTrack(index, exclusionDurationMs);
        }

        @Override
        public boolean isTrackExcluded(int index, long nowMs) {
            if (index < 0 || index >= length()) return false;
            return super.isTrackExcluded(index, nowMs);
        }
    }

    static final class SafeExoTrackSelectionFactory
            implements androidx.media3.exoplayer.trackselection.ExoTrackSelection.Factory {
        private final androidx.media3.exoplayer.trackselection.ExoTrackSelection.Factory delegate;

        SafeExoTrackSelectionFactory(
                androidx.media3.exoplayer.trackselection.ExoTrackSelection.Factory delegate) {
            this.delegate = delegate;
        }

        @Override
        public androidx.media3.exoplayer.trackselection.ExoTrackSelection[] createTrackSelections(
                androidx.media3.exoplayer.trackselection.ExoTrackSelection.Definition[] definitions,
                androidx.media3.exoplayer.upstream.BandwidthMeter bandwidthMeter,
                androidx.media3.exoplayer.source.MediaSource.MediaPeriodId mediaPeriodId,
                androidx.media3.common.Timeline timeline) {
            androidx.media3.exoplayer.trackselection.ExoTrackSelection[] raw =
                    delegate.createTrackSelections(
                            definitions, bandwidthMeter, mediaPeriodId, timeline);
            if (raw == null) return null;
            for (int i = 0; i < raw.length; i++) {
                if (raw[i] != null && !(raw[i] instanceof SafeExoTrackSelection)) {
                    raw[i] = new SafeExoTrackSelection(raw[i]);
                }
            }
            return raw;
        }
    }

    static int safeBufferBytes(long maxHeapBytes) {
        long minBytes = 48L * 1024L * 1024L;
        long maxBytes = 256L * 1024L * 1024L;
        long scaled = (maxHeapBytes * 45L) / 100L;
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
    private TvExoLoadControl loadControl;
    private volatile boolean awaitingNextMediaSource;
    private boolean pendingPlayWhenReady;
    private TvAudioEffectProcessor audioEffects;
    private Uri uri;
    private Map<String, String> headers = Collections.emptyMap();
    private OnPreparedListener preparedListener;
    private OnCompletionListener completionListener;
    private OnVideoSizeChangedListener sizeListener;
    private OnErrorListener errorListener;
    private OnHdrChangedListener hdrChangedListener;
    private OnBufferingListener bufferingListener;
    private volatile boolean bufferingActive;
    private final java.util.concurrent.atomic.AtomicLong transferredBytesTotal =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private volatile boolean transferCounterInstalled;
    private volatile boolean trackUpstreamProxyBytes;
    private volatile long upstreamProxyBaselineBytes;
    private long lastRateBytesSample;
    private long lastRateTimeMs;
    private volatile long lastMeasuredBytesPerSec = -1L;
    private volatile boolean readySent;
    private boolean unsupportedVideo, hdrVideo, unsupportedDvProfile5, dolbyVisionTrackDetected;
    private volatile androidx.media3.common.Format selectedSourceVideoFormat;
    private volatile boolean released;
    private int preparation;
    private volatile RequestScope probeScope;
    private long prepareStarted, firstFrameMs = -1;
    private String lastError = "";
    private String videoDecoder = "", audioDecoder = "";
    private volatile long contentLengthBytes = -1L;
    private volatile long lastBandwidthEstimateBps = -1L;
    private volatile double recentVideoProcessingOffsetMs = Double.NaN;
    private volatile androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig
            activeAudioTrackConfig;
    private final VideoDecoderInitFailure videoInitFailure = new VideoDecoderInitFailure();
    private final DecoderStartupStall decoderStartupStall = new DecoderStartupStall();
    private final Runnable checkDecoderStartup = this::checkDecoderStartup;
    private boolean hardwareInitFailed;

    /** Keep only the last failed candidate in this preparation. No exception text or media data. */
    static final class VideoDecoderInitFailure {
        String name = "", code = "";

        void clear() {
            name = code = "";
        }

        void record(String decoderName, String diagnostic, Throwable cause) {
            name =
                    decoderName != null
                                    && decoderName.length() <= 128
                                    && decoderName.matches("(?i)(omx|c2)(\\.[a-z0-9_-]+){2,}")
                            ? decoderName
                            : "unknown";
            if (diagnostic != null
                    && diagnostic.length() <= 48
                    && diagnostic.matches(
                            "android\\.media\\.MediaCodec\\.error_(neg_)?[0-9]{1,10}"))
                code = diagnostic;
            else if (cause instanceof android.media.MediaCodec.CodecException) code = "codec_error";
            else if (cause instanceof IllegalArgumentException) code = "invalid_argument";
            else if (cause instanceof IllegalStateException) code = "invalid_state";
            else if (cause instanceof SecurityException) code = "security_error";
            else if (cause instanceof java.io.IOException) code = "io_error";
            else code = "init_failed";
        }
    }

    static final class DecoderStartupStall {
        private long stalledSince = -1;
        private boolean reported;

        boolean observe(long now, boolean eligible, boolean loading, long bufferedMs) {
            if (!eligible || loading || bufferedMs < 3000) {
                stalledSince = -1;
                return false;
            }
            if (stalledSince < 0) stalledSince = now;
            if (reported || now - stalledSince < 15000) return false;
            reported = true;
            return true;
        }

        void reset() {
            stalledSince = -1;
            reported = false;
        }
    }

    private void checkDecoderStartup() {
        if (released
                || exo == null
                || decoderStartupStall.reported
                || readySent
                || firstFrameMs >= 0
                || !hardwareInitFailed
                || videoOutputListener == null
                || !isSoftwareVideoDecoderName(videoDecoder)
                || exo.getPlaybackState() != Player.STATE_BUFFERING) return;
        androidx.media3.common.Format format = exo.getVideoFormat();
        if (format != null
                && (!MimeTypes.VIDEO_H265.equals(format.sampleMimeType)
                        || (format.width > 0
                                && format.height > 0
                                && format.width < 3840
                                && format.height < 2160))) return;
        boolean eligible =
                currentSurface != null
                        && currentSurface.isValid()
                        && format != null
                        && (format.width >= 3840 || format.height >= 2160);
        if (decoderStartupStall.observe(
                android.os.SystemClock.elapsedRealtime(),
                eligible,
                exo.isLoading(),
                exo.getTotalBufferedDuration())) {
            videoOutputListener.onVideoDecoderStartupStalled(this);
        } else {
            main.postDelayed(checkDecoderStartup, 2000);
        }
    }

    private static boolean isSoftwareVideoDecoderName(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return lower.contains("ffmpeg")
                || lower.contains("dav1d")
                || lower.contains("libvpx")
                || lower.startsWith("c2.android.")
                || lower.startsWith("omx.google.");
    }

    static final int TRACK_AUTO_HIGHEST = -1;
    static final int TRACK_DISABLED = -2;
    static final int TRACK_ADAPTIVE_ABR = -3;
    private volatile boolean adaptiveVideoBitrateMode;
    private volatile boolean manualVideoTrackOverride;

    public boolean isAdaptiveVideoBitrateMode() {
        return adaptiveVideoBitrateMode;
    }

    public boolean hasManualVideoTrackOverride() {
        return manualVideoTrackOverride;
    }

    protected void setManualVideoTrackOverride(boolean manual) {
        this.manualVideoTrackOverride = manual;
    }

    public boolean supportsAdaptiveVideoBitrate() {
        return true;
    }

    private int lastHttpStatus, lastErrorTrack, lastErrorCode;
    private int effectiveDecoderMode;
    private volatile boolean lastTlsError;
    private volatile Surface currentSurface;
    private volatile boolean firstFrameRenderedOnCurrentSurface;
    private volatile boolean videoOutputInvalid;
    private volatile Boolean hasVideoTrack;
    private volatile OnVideoOutputListener videoOutputListener;
    private org.json.JSONObject options = new org.json.JSONObject();
    private DefaultMediaSourceFactory mediaSourceFactory;
    private androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory directMovieFactory;
    private androidx.media3.datasource.DataSource.Factory subtitleDataSourceFactory;
    private final boolean televisionSubtitles;
    private String mediaMime;
    private boolean explicitMediaMime;
    private boolean ambiguousMediaName;
    private boolean hlsFallbackAttempted;
    private final boolean ijkMode;
    private final boolean dv5GlToneMap;
    private Dv5GlSurfaceBridge dv5GlBridge;

    private static final String QUEUED_MEDIA_ID_PREFIX = "marco-queued:";
    private volatile String queuedMediaToken = "";
    private Uri queuedUri;
    private Map<String, String> queuedHeaders = Collections.emptyMap();
    private org.json.JSONObject queuedOptions = new org.json.JSONObject();
    private int queuedStartPositionMs;
    private int queuedPeriodLoadErrors;
    private boolean suppressAutoTransitionCallback;
    private OnSeamlessTransitionListener seamlessTransitionListener;
    private OnQueuedMediaErrorListener queuedMediaErrorListener;

    public interface OnSeamlessTransitionListener {
        void onSeamlessTransitionToQueued(String queuedToken, int appliedStartPositionMs);
    }

    public interface OnQueuedMediaErrorListener {
        void onQueuedMediaSourceFailed(String queuedToken);
    }

    public void setOnSeamlessTransitionListener(OnSeamlessTransitionListener listener) {
        onMain(
                () -> {
                    seamlessTransitionListener = listener;
                    return null;
                });
    }

    public void setOnQueuedMediaErrorListener(OnQueuedMediaErrorListener listener) {
        onMain(
                () -> {
                    queuedMediaErrorListener = listener;
                    return null;
                });
    }

    String getCurrentUriString() {
        Uri cur = uri;
        return cur == null ? "" : cur.toString();
    }

    String getQueuedMediaToken() {
        return queuedMediaToken;
    }

    public interface OnVideoOutputListener {
        void onFileOpened(MoviePlayer player);

        void onVideoTrackPresence(MoviePlayer player, boolean hasVideoTrack);

        void onFirstFrameRendered(MoviePlayer player, Surface surface, long firstFrameMs);

        void onVideoOutputUnconfirmed(MoviePlayer player, String reason);

        default void onVideoDecoderStartupStalled(MoviePlayer player) {}

        default void onVideoOutputConfigured(
                MoviePlayer player, Surface surface, boolean configured) {}
    }

    public void setOnVideoOutputListener(OnVideoOutputListener listener) {
        this.videoOutputListener = listener;
    }

    static boolean matchesRenderedOutput(Object output, Object expectedSurface) {
        return expectedSurface != null && output == expectedSurface;
    }

    protected final void notifyFileOpened() {
        if (released) return;
        final OnVideoOutputListener listener = videoOutputListener;
        if (listener != null) {
            main.post(
                    () -> {
                        if (!released) listener.onFileOpened(MoviePlayer.this);
                    });
        }
    }

    protected final void notifyVideoTrackPresence(final boolean hasVideo) {
        if (released) return;
        final OnVideoOutputListener listener = videoOutputListener;
        if (listener != null) {
            main.post(
                    () -> {
                        if (!released) listener.onVideoTrackPresence(MoviePlayer.this, hasVideo);
                    });
        }
    }

    protected final void notifyFirstFrameRendered(final Surface surface, final long elapsedMs) {
        if (released) return;
        final OnVideoOutputListener listener = videoOutputListener;
        if (listener != null) {
            main.post(
                    () -> {
                        if (!released) {
                            listener.onFirstFrameRendered(MoviePlayer.this, surface, elapsedMs);
                        }
                    });
        }
    }

    protected final void notifyVideoOutputUnconfirmed(final String reason) {
        if (released) return;
        final OnVideoOutputListener listener = videoOutputListener;
        if (listener != null) {
            main.post(
                    () -> {
                        if (!released) listener.onVideoOutputUnconfirmed(MoviePlayer.this, reason);
                    });
        }
    }

    protected final void notifyVideoOutputConfigured(
            final Surface surface, final boolean configured) {
        if (released) return;
        final OnVideoOutputListener listener = videoOutputListener;
        if (listener != null) {
            main.post(
                    () -> {
                        if (!released) {
                            listener.onVideoOutputConfigured(MoviePlayer.this, surface, configured);
                        }
                    });
        }
    }

    public boolean isLastErrorTls() {
        return lastTlsError;
    }

    public Boolean hasConfirmedVideoTrack() {
        return hasVideoTrack;
    }

    public boolean hasRenderedFirstFrameOnCurrentSurface() {
        return firstFrameRenderedOnCurrentSurface;
    }

    public String videoOutputStateName() {
        if (Boolean.FALSE.equals(hasVideoTrack)) return "AUDIO_ONLY";
        if (firstFrameRenderedOnCurrentSurface) return "FIRST_FRAME_RENDERED";
        if (readySent) return "DECODER_PREPARED";
        return "NONE";
    }

    public interface OnHdrChangedListener {
        void onHdrChanged(boolean hdr);
    }

    public interface OnBufferingListener {
        void onBufferingChanged(boolean buffering, int percent);
    }

    public interface OnIsPlayingChangedListener {
        void onIsPlayingChanged(boolean isPlaying);
    }

    private OnIsPlayingChangedListener isPlayingChangedListener;

    public void setOnBufferingListener(OnBufferingListener listener) {
        this.bufferingListener = listener;
    }

    public void setOnIsPlayingChangedListener(OnIsPlayingChangedListener listener) {
        this.isPlayingChangedListener = listener;
    }

    protected final void notifyIsPlayingChanged(final boolean playingNow) {
        if (released) return;
        final OnIsPlayingChangedListener listener = isPlayingChangedListener;
        if (listener != null) {
            main.post(
                    () -> {
                        if (!released) listener.onIsPlayingChanged(playingNow);
                    });
        }
    }

    protected final void markBaseReleased() {
        released = true;
    }

    protected void notifyBufferingChanged(final boolean buffering, final int percent) {
        if (released) return;
        bufferingActive = buffering;
        final OnBufferingListener listener = bufferingListener;
        if (listener != null) {
            main.post(
                    () -> {
                        if (!released) listener.onBufferingChanged(buffering, percent);
                    });
        }
    }

    public long networkSpeedBytesPerSec() {
        if (!transferCounterInstalled) {
            if (!trackUpstreamProxyBytes) {
                return -1L;
            }
        }
        long now = android.os.SystemClock.elapsedRealtime();
        long total =
                trackUpstreamProxyBytes
                        ? Math.max(
                                0L,
                                MediaDiskCache.totalUpstreamNetworkBytes()
                                        - upstreamProxyBaselineBytes)
                        : transferredBytesTotal.get();
        if (lastRateTimeMs <= 0L) {
            lastRateTimeMs = now;
            lastRateBytesSample = total;
            return lastMeasuredBytesPerSec;
        }
        long dt = now - lastRateTimeMs;
        if (dt >= 250L) {
            long delta = Math.max(0L, total - lastRateBytesSample);
            long rate = NetworkSpeedMonitor.computeRateBytesPerSec(delta, dt);
            lastRateTimeMs = now;
            lastRateBytesSample = total;
            if (rate >= 0L) {
                lastMeasuredBytesPerSec = rate;
            }
        }
        return lastMeasuredBytesPerSec;
    }

    public interface SubtitleListener {
        void text(CharSequence text);
    }

    private SubtitleListener subtitleListener;

    public interface CueListener {
        void cues(androidx.media3.common.text.CueGroup group);
    }

    private CueListener cueListener;

    protected volatile boolean lastStuckPlayer;

    public boolean isLastErrorStuckPlayer() {
        return lastStuckPlayer;
    }

    static boolean isStuckPlayerCause(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String name = cause.getClass().getSimpleName();
            if ("StuckPlayerException".equals(name)) return true;
        }
        return false;
    }

    public static MoviePlayer createIjk(Context context) {
        return new MoviePlayer(context, true, -1, true, false);
    }

    public static MoviePlayer createDv5Gl(Context context) {
        return createDv5Gl(context, -1);
    }

    public static MoviePlayer createDv5Gl(Context context, int requestedDecoder) {
        return new MoviePlayer(context, true, requestedDecoder, false, true);
    }

    public MoviePlayer(Context context) {
        this(context, true, -1, false, false);
    }

    public MoviePlayer(Context context, int decoderMode) {
        this(context, true, decoderMode, false, false);
    }

    public MoviePlayer(Context context, int decoderMode, boolean forceIjk) {
        this(context, true, decoderMode, forceIjk, false);
    }

    protected MoviePlayer(Context context, boolean initializeExo) {
        this(context, initializeExo, -1, false, false);
    }

    private MoviePlayer(
            Context context,
            boolean initializeExo,
            int requestedDecoder,
            boolean forceIjk,
            boolean dv5GlToneMap) {
        this.context = context.getApplicationContext();
        televisionSubtitles =
                context instanceof MainActivity && ((MainActivity) context).isTvDevice();
        this.ijkMode = forceIjk;
        this.dv5GlToneMap = dv5GlToneMap;
        if (!initializeExo) return;
        onMain(
                () -> {
                    android.content.SharedPreferences initialPrefs =
                            this.context.getSharedPreferences(Prefs.FILE, 0);
                    int userDecoder = initialPrefs.getInt(Prefs.DECODER_MODE, 0);
                    int memoryClassMb = effectiveMemoryClassMb(this.context);
                    boolean lowRamDevice = false;
                    try {
                        android.app.ActivityManager am =
                                (android.app.ActivityManager)
                                        this.context.getSystemService(Context.ACTIVITY_SERVICE);
                        if (am != null) {
                            lowRamDevice =
                                    android.os.Build.VERSION.SDK_INT >= 19 && am.isLowRamDevice();
                        }
                    } catch (Throwable ignored) {
                    }
                    int decoderMode =
                            resolveEffectiveDecoderMode(
                                    requestedDecoder,
                                    userDecoder,
                                    this.ijkMode,
                                    memoryClassMb,
                                    lowRamDevice);
                    effectiveDecoderMode = decoderMode;
                    audioEffects =
                            new TvAudioEffectProcessor(
                                    initialPrefs.getInt(Prefs.AUDIO_EFFECT, 0),
                                    initialPrefs.getInt(Prefs.LOUDNESS_BOOST, 0));
                    DefaultRenderersFactory renderers =
                            new DecoderRenderersFactory(
                                    this.context, decoderMode, audioEffects, this.dv5GlToneMap);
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
                                // Audio FFmpeg fallback filtering runs inside
                                // DecoderRenderersFactory.buildAudioRenderers where full Format
                                // (cryptoType/drmInitData) and AudioSink PCM support are known.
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
                    LoadControlProfile loadProfile =
                            resolveLoadControlProfile(
                                    memoryClassMb, lowRamDevice, userBufferSec, this.ijkMode);
                    loadControl = new TvExoLoadControl(loadProfile, memoryClassMb, lowRamDevice);
                    androidx.media3.exoplayer.trackselection.DefaultTrackSelector trackSelector =
                            new androidx.media3.exoplayer.trackselection.DefaultTrackSelector(
                                    this.context,
                                    new SafeExoTrackSelectionFactory(
                                            new androidx.media3.exoplayer.trackselection
                                                    .AdaptiveTrackSelection.Factory()));
                    exo =
                            new ExoPlayer.Builder(this.context, renderers)
                                    .setTrackSelector(trackSelector)
                                    .setVideoChangeFrameRateStrategy(
                                            C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
                                    .setLoadControl(loadControl)
                                    .setStuckBufferingDetectionTimeoutMs(600_000)
                                    .setStuckPlayingDetectionTimeoutMs(30_000)
                                    .setStuckPlayingNotEndingTimeoutMs(120_000)
                                    .setStuckSuppressedDetectionTimeoutMs(600_000)
                                    .setLooper(Looper.getMainLooper())
                                    .build();
                    androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters.Builder
                            trackParams =
                                    new androidx.media3.exoplayer.trackselection
                                                    .DefaultTrackSelector.Parameters.Builder(
                                                    this.context)
                                            .setExceedRendererCapabilitiesIfNecessary(true)
                                            .setExceedVideoConstraintsIfNecessary(true)
                                            .setExceedAudioConstraintsIfNecessary(true)
                                            .setPreferredTextLanguages(
                                                    "zh-Hans", "zh-CN", "zh", "zho", "chi",
                                                    "zh-Hant", "zh-TW");
                    if (!lowRamDevice) {
                        // On 4K Android TVs whose UI framebuffer reports 1080p, prevent adaptive
                        // HLS/DASH track selection from preferring 1080p variants over 4K streams.
                        trackParams.clearViewportSizeConstraints();
                    }
                    android.content.SharedPreferences sp =
                            this.context.getSharedPreferences(Prefs.FILE, 0);
                    int audioPrefMode = sp.getInt(Prefs.AUDIO_TRACK_PREFERENCE, 0);
                    if (audioPrefMode == SubtitlePreferenceStore.AUDIO_PREF_CHINESE) {
                        trackParams.setPreferredAudioLanguages(
                                "zh-Hans", "zh-CN", "zh", "zho", "chi", "cmn");
                    }
                    if (sp.getBoolean(Prefs.PREFER_AAC, false))
                        trackParams.setPreferredAudioMimeTypes(MimeTypes.AUDIO_AAC);
                    if (shouldEnableTunneledPlayback(
                            android.os.Build.VERSION.SDK_INT,
                            this.ijkMode,
                            this.dv5GlToneMap,
                            decoderMode,
                            TvHardwareCapability.isEffectiveEnabled(
                                    this.context, sp, Prefs.TUNNELED_PLAYBACK, false)))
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
                                    if (hardwareInitFailed && isSoftwareVideoDecoderName(name)) {
                                        main.removeCallbacks(checkDecoderStartup);
                                        main.postDelayed(checkDecoderStartup, 2000);
                                    }
                                }

                                @Override
                                public void onVideoDecoderReleased(EventTime time, String name) {
                                    if (name.equals(videoDecoder)) {
                                        videoDecoder = "";
                                        main.removeCallbacks(checkDecoderStartup);
                                        decoderStartupStall.stalledSince = -1;
                                    }
                                }

                                @Override
                                public void onVideoCodecError(EventTime time, Exception error) {
                                    if (released
                                            || !(error instanceof DecoderInitializationException))
                                        return;
                                    DecoderInitializationException failure =
                                            (DecoderInitializationException) error;
                                    if (failure.codecInfo != null) {
                                        videoInitFailure.record(
                                                failure.codecInfo.name,
                                                failure.diagnosticInfo,
                                                failure.getCause());
                                        if (failure.codecInfo.hardwareAccelerated)
                                            hardwareInitFailed = true;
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
                                public void onAudioDecoderReleased(EventTime time, String name) {
                                    if (name != null && name.equals(audioDecoder)) {
                                        audioDecoder = "";
                                    }
                                }

                                @Override
                                public void onAudioTrackInitialized(
                                        EventTime time,
                                        androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig
                                                audioTrackConfig) {
                                    activeAudioTrackConfig = audioTrackConfig;
                                }

                                @Override
                                public void onAudioTrackReleased(
                                        EventTime time,
                                        androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig
                                                audioTrackConfig) {
                                    if (activeAudioTrackConfig == audioTrackConfig) {
                                        activeAudioTrackConfig = null;
                                    }
                                }

                                @Override
                                public void onVideoFrameProcessingOffset(
                                        EventTime time,
                                        long totalProcessingOffsetUs,
                                        int frameCount) {
                                    if (frameCount > 0) {
                                        recentVideoProcessingOffsetMs =
                                                (totalProcessingOffsetUs / (double) frameCount)
                                                        / 1000.0;
                                    }
                                }

                                @Override
                                public void onBandwidthEstimate(
                                        EventTime time,
                                        int totalLoadTimeMs,
                                        long totalBytesLoaded,
                                        long bitrateEstimate) {
                                    if (bitrateEstimate > 0L) {
                                        lastBandwidthEstimateBps = bitrateEstimate;
                                    }
                                }

                                @Override
                                public void onLoadError(
                                        EventTime time,
                                        androidx.media3.exoplayer.source.LoadEventInfo
                                                loadEventInfo,
                                        androidx.media3.exoplayer.source.MediaLoadData
                                                mediaLoadData,
                                        java.io.IOException error,
                                        boolean wasCanceled) {
                                    if (released
                                            || awaitingNextMediaSource
                                            || wasCanceled
                                            || time == null
                                            || time.windowIndex <= 0) {
                                        return;
                                    }
                                    final String failedToken = queuedMediaToken;
                                    if (failedToken == null || failedToken.isEmpty()) return;
                                    boolean fatal =
                                            error instanceof androidx.media3.common.ParserException
                                                    || error
                                                            instanceof
                                                            java.io.FileNotFoundException;
                                    if (!fatal) {
                                        for (Throwable c = error; c != null; c = c.getCause()) {
                                            if (c
                                                    instanceof
                                                    androidx.media3.datasource.HttpDataSource
                                                            .InvalidResponseCodeException) {
                                                int code =
                                                        ((androidx.media3.datasource.HttpDataSource
                                                                                .InvalidResponseCodeException)
                                                                        c)
                                                                .responseCode;
                                                if (code == 400
                                                        || code == 401
                                                        || code == 403
                                                        || code == 404
                                                        || code == 410
                                                        || code == 412) {
                                                    fatal = true;
                                                }
                                                break;
                                            }
                                        }
                                    }
                                    if (fatal || ++queuedPeriodLoadErrors >= 2) {
                                        AppLog.w(
                                                "MoviePlayer",
                                                "queued_next_load_error_isolated token="
                                                        + failedToken
                                                        + " err="
                                                        + (error == null
                                                                ? "unknown"
                                                                : error.getClass().getSimpleName()),
                                                null);
                                        main.post(
                                                () -> {
                                                    if (released
                                                            || exo == null
                                                            || !failedToken.equals(
                                                                    queuedMediaToken)) {
                                                        return;
                                                    }
                                                    if (exo.getMediaItemCount() > 1
                                                            && exo.getCurrentMediaItemIndex()
                                                                    == 0) {
                                                        dropQueuedNextOnMain(failedToken);
                                                    }
                                                });
                                    }
                                }

                                @Override
                                public void onRenderedFirstFrame(
                                        EventTime time, Object output, long renderTimeMs) {
                                    if (released || awaitingNextMediaSource) return;
                                    Surface displayTarget = currentSurface;
                                    Surface expected =
                                            dv5GlBridge != null
                                                    ? dv5GlBridge.getDecoderSurface()
                                                    : displayTarget;
                                    if (!matchesRenderedOutput(output, expected)) return;
                                    long elapsed =
                                            prepareStarted > 0L
                                                    ? Math.max(
                                                            0L,
                                                            android.os.SystemClock.elapsedRealtime()
                                                                    - prepareStarted)
                                                    : 0L;
                                    if (firstFrameMs < 0L) {
                                        firstFrameMs = elapsed;
                                    }
                                    firstFrameRenderedOnCurrentSurface = true;
                                    notifyFirstFrameRendered(displayTarget, firstFrameMs);
                                }
                            });
                    exo.addListener(
                            new Player.Listener() {
                                @Override
                                public void onPlayWhenReadyChanged(
                                        boolean playWhenReady, int reason) {
                                    if (released || awaitingNextMediaSource) return;
                                    notifyPlayIntent(playWhenReady);
                                }

                                @Override
                                public void onIsPlayingChanged(boolean isPlaying) {
                                    if (!released && !awaitingNextMediaSource) {
                                        notifyIsPlayingChanged(isPlaying);
                                    }
                                }

                                @Override
                                public void onPositionDiscontinuity(
                                        Player.PositionInfo oldPosition,
                                        Player.PositionInfo newPosition,
                                        int reason) {
                                    if (!released
                                            && !awaitingNextMediaSource
                                            && (reason == Player.DISCONTINUITY_REASON_SEEK
                                                    || reason
                                                            == Player
                                                                    .DISCONTINUITY_REASON_SEEK_ADJUSTMENT)) {
                                        exoSeekDiscontinuitySeen = true;
                                        if (exo != null
                                                && exoPendingSeekGen > completedSeekGeneration()
                                                && shouldRecoverUnexpectedZeroSnapback(
                                                        lastRequestedSeekTargetMs,
                                                        newPosition.positionMs,
                                                        exo.getDuration(),
                                                        exo.isCurrentMediaItemSeekable(),
                                                        zeroSnapbackRecoveryAttempted)) {
                                            final int retryTargetMs = lastRequestedSeekTargetMs;
                                            final long recoveryGen = exoPendingSeekGen;
                                            zeroSnapbackRecoveryAttempted = true;
                                            exoSeekDiscontinuitySeen = false;
                                            AppLog.w(
                                                    "MoviePlayer",
                                                    "Unexpected 00:00 snapback after seek to "
                                                            + retryTargetMs
                                                            + "ms (landed="
                                                            + newPosition.positionMs
                                                            + "ms); retrying once with CLOSEST_SYNC",
                                                    null);
                                            main.post(
                                                    () -> {
                                                        if (released
                                                                || awaitingNextMediaSource
                                                                || exo == null
                                                                || exoPendingSeekGen != recoveryGen
                                                                || lastRequestedSeekTargetMs
                                                                        != retryTargetMs) return;
                                                        rapidKeyframeSeekActive = true;
                                                        exo.setSeekParameters(
                                                                androidx.media3.exoplayer
                                                                        .SeekParameters
                                                                        .CLOSEST_SYNC);
                                                        main.removeCallbacks(
                                                                restoreExactSeekParameters);
                                                        main.postDelayed(
                                                                restoreExactSeekParameters, 850L);
                                                        exoPendingSeekGen =
                                                                beginSeek(retryTargetMs, 0);
                                                        exoSeekDiscontinuitySeen = false;
                                                        exo.seekTo(retryTargetMs);
                                                    });
                                            return;
                                        }
                                        if (exo != null
                                                && exo.getPlaybackState() == Player.STATE_READY) {
                                            confirmSeekCompleted(exoPendingSeekGen);
                                            lastRequestedSeekTargetMs = -1;
                                            scheduleSeekBreadcrumbClear();
                                        }
                                        observeSeekPosition(newPosition.positionMs);
                                    }
                                }

                                @Override
                                public void onMediaItemTransition(MediaItem mediaItem, int reason) {
                                    if (released
                                            || awaitingNextMediaSource
                                            || suppressAutoTransitionCallback
                                            || mediaItem == null
                                            || mediaItem.mediaId == null) {
                                        return;
                                    }
                                    String token = queuedMediaToken;
                                    if (token == null
                                            || token.isEmpty()
                                            || !mediaItem.mediaId.equals(
                                                    QUEUED_MEDIA_ID_PREFIX + token)) {
                                        return;
                                    }
                                    int targetStartMs = Math.max(0, queuedStartPositionMs);
                                    suppressAutoTransitionCallback = true;
                                    try {
                                        promoteQueuedStateOnMain();
                                        if (exo.getMediaItemCount() > 1
                                                && exo.getCurrentMediaItemIndex() == 1) {
                                            exo.removeMediaItem(0);
                                        }
                                        if (targetStartMs > 0) {
                                            long dur = exo.getDuration();
                                            if (dur > 0
                                                    && dur != C.TIME_UNSET
                                                    && targetStartMs < dur - 1500) {
                                                exo.seekTo(0, targetStartMs);
                                            } else {
                                                targetStartMs = 0;
                                            }
                                        }
                                    } finally {
                                        suppressAutoTransitionCallback = false;
                                    }
                                    if (seamlessTransitionListener != null) {
                                        AppLog.i(
                                                "MoviePlayer",
                                                "seamless_transition reason="
                                                        + reason
                                                        + " startMs="
                                                        + targetStartMs);
                                        seamlessTransitionListener.onSeamlessTransitionToQueued(
                                                token, targetStartMs);
                                    }
                                }

                                @Override
                                public void onPlaybackStateChanged(int state) {
                                    if (released || awaitingNextMediaSource) return;
                                    if (state == Player.STATE_BUFFERING && readySent) {
                                        notifyBufferingChanged(true, -1);
                                    } else if (state == Player.STATE_READY) {
                                        loadControl.finishInitialTransfer();
                                        if (exoSeekDiscontinuitySeen
                                                && exoPendingSeekGen > completedSeekGeneration()) {
                                            confirmSeekCompleted(exoPendingSeekGen);
                                            lastRequestedSeekTargetMs = -1;
                                            scheduleSeekBreadcrumbClear();
                                        }
                                        if (bufferingActive) {
                                            notifyBufferingChanged(false, 100);
                                        }
                                        if (!readySent && !unsupportedVideo) {
                                            readySent = true;
                                            notifyFileOpened();
                                            if (preparedListener != null)
                                                preparedListener.onPrepared(MoviePlayer.this);
                                        }
                                    } else if (state == Player.STATE_ENDED) {
                                        if (bufferingActive) {
                                            notifyBufferingChanged(false, 100);
                                        }
                                        if (completionListener != null)
                                            completionListener.onCompletion(MoviePlayer.this);
                                    }
                                }

                                @Override
                                public void onTracksChanged(androidx.media3.common.Tracks tracks) {
                                    if (released || awaitingNextMediaSource) return;
                                    boolean video = false,
                                            supported = false,
                                            hasText = false,
                                            hasAudio = false;
                                    boolean detectedHdr = false,
                                            detectedDvP5 = false,
                                            detectedDvAny = false;
                                    for (androidx.media3.common.Tracks.Group group :
                                            tracks.getGroups())
                                        if (group.getType() == C.TRACK_TYPE_TEXT
                                                && group.length > 0) {
                                            hasText = true;
                                        } else if (group.getType() == C.TRACK_TYPE_AUDIO
                                                && group.length > 0) {
                                            hasAudio = true;
                                        } else if (group.getType() == C.TRACK_TYPE_VIDEO) {
                                            video = true;
                                            supported |=
                                                    group.isSupported(true) || group.isSelected();
                                            for (int i = 0; i < group.length; i++) {
                                                androidx.media3.common.Format f =
                                                        group.getTrackFormat(i);
                                                int dvProf =
                                                        DecoderRenderersFactory
                                                                .extractDolbyVisionProfile(f);
                                                if (dvProf == 5) {
                                                    detectedDvP5 = true;
                                                }
                                                if (dvProf >= 0
                                                        || MimeTypes.VIDEO_DOLBY_VISION.equals(
                                                                f.sampleMimeType)) {
                                                    detectedDvAny = true;
                                                }
                                                if (group.isTrackSelected(i)) {
                                                    selectedSourceVideoFormat = f;
                                                }
                                                if (group.isTrackSelected(i)
                                                        && (androidx.media3.common.ColorInfo
                                                                        .isTransferHdr(f.colorInfo)
                                                                || MimeTypes.VIDEO_DOLBY_VISION
                                                                        .equals(
                                                                                f.sampleMimeType))) {
                                                    detectedHdr = true;
                                                }
                                                String colorInfoStr =
                                                        f.colorInfo == null
                                                                ? "none"
                                                                : (f.colorInfo.colorSpace
                                                                        + "/"
                                                                        + f.colorInfo.colorRange
                                                                        + "/"
                                                                        + f.colorInfo
                                                                                .colorTransfer);
                                                AppLog.i(
                                                        "MoviePlayer",
                                                        "videoTrack mime="
                                                                + f.sampleMimeType
                                                                + " codecs="
                                                                + f.codecs
                                                                + " size="
                                                                + f.width
                                                                + "x"
                                                                + f.height
                                                                + " fps="
                                                                + f.frameRate
                                                                + " dvProf="
                                                                + dvProf
                                                                + " color="
                                                                + colorInfoStr
                                                                + " supported="
                                                                + group.isTrackSupported(i)
                                                                + " selected="
                                                                + group.isTrackSelected(i));
                                            }
                                        }
                                    if (detectedDvAny) dolbyVisionTrackDetected = true;
                                    if (detectedDvP5 && !dv5GlToneMap) unsupportedDvProfile5 = true;
                                    if (dv5GlToneMap) detectedHdr = false;
                                    if (!tracks.getGroups().isEmpty()) {
                                        hasVideoTrack = Boolean.valueOf(video);
                                        notifyVideoTrackPresence(video);
                                    }
                                    if (hasText && textTracksChangedListener != null) {
                                        textTracksChangedListener.onTextTracksChanged();
                                    }
                                    if (hasAudio && audioTracksChangedListener != null) {
                                        audioTracksChangedListener.onAudioTracksChanged();
                                    }
                                    if (!videoOutputInvalid && hdrVideo != detectedHdr) {
                                        hdrVideo = detectedHdr;
                                        if (hdrChangedListener != null) {
                                            hdrChangedListener.onHdrChanged(hdrVideo);
                                        }
                                    }
                                    if (video && !supported && !unsupportedVideo) {
                                        unsupportedVideo = true;
                                        unsupportedDvProfile5 = detectedDvP5;
                                        lastError = "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED";
                                        lastErrorCode =
                                                PlaybackException
                                                        .ERROR_CODE_DECODING_FORMAT_UNSUPPORTED;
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
                                    if (!released
                                            && !awaitingNextMediaSource
                                            && sizeListener != null)
                                        sizeListener.onVideoSizeChanged(
                                                MoviePlayer.this,
                                                Math.round(size.width * size.pixelWidthHeightRatio),
                                                size.height);
                                }

                                @Override
                                public void onPlayerError(PlaybackException error) {
                                    if (released || awaitingNextMediaSource) return;
                                    // Safety net: never let a queued Period 1 (next episode) error
                                    // tear down or restart healthy Period 0 (active Episode 1).
                                    if (exo != null
                                            && queuedMediaToken != null
                                            && !queuedMediaToken.isEmpty()
                                            && exo.getMediaItemCount() > 1
                                            && exo.getCurrentMediaItemIndex() == 0) {
                                        String failedToken = queuedMediaToken;
                                        long resumePos = Math.max(0L, exo.getCurrentPosition());
                                        boolean wasPlaying = exo.getPlayWhenReady();
                                        AppLog.w(
                                                "MoviePlayer",
                                                "queued_next_player_error_recovered code="
                                                        + error.errorCode,
                                                null);
                                        dropQueuedNextOnMain(failedToken);
                                        try {
                                            exo.seekTo(0, resumePos);
                                            exo.prepare();
                                            exo.setPlayWhenReady(wasPlaying);
                                            return;
                                        } catch (Throwable ignoredRecover) {
                                        }
                                    }
                                    if (!hlsFallbackAttempted
                                            && uri != null
                                            && mediaSourceFactory != null) {
                                        String scheme = uri.getScheme();
                                        if ("http".equalsIgnoreCase(scheme)
                                                || "https".equalsIgnoreCase(scheme)) {
                                            String epName =
                                                    options != null
                                                            ? options.optString("_episodeName", "")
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
                                                long resumePos =
                                                        Math.max(0L, exo.getCurrentPosition());
                                                if (resumePos <= 0L
                                                        && lastRequestedSeekTargetMs > 0) {
                                                    resumePos = lastRequestedSeekTargetMs;
                                                }
                                                try {
                                                    exo.setMediaSource(
                                                            playbackSource(uri),
                                                            resumePos > 0L
                                                                    ? resumePos
                                                                    : C.TIME_UNSET);
                                                    exo.prepare();
                                                    return;
                                                } catch (Exception ignored) {
                                                }
                                            } else if (retryUnverifiedManifest(
                                                            ambiguousMediaName,
                                                            explicitMediaMime,
                                                            error.errorCode)
                                                    || (MimeTypes.APPLICATION_M3U8.equalsIgnoreCase(
                                                                    mediaMime)
                                                            && (error.errorCode
                                                                            == PlaybackException
                                                                                    .ERROR_CODE_PARSING_MANIFEST_MALFORMED
                                                                    || error.errorCode
                                                                            == PlaybackException
                                                                                    .ERROR_CODE_PARSING_CONTAINER_MALFORMED))) {
                                                hlsFallbackAttempted = true;
                                                // A redirect or a server rejecting a Range probe
                                                // can leave
                                                // only a misleading manifest hint. Try the
                                                // progressive decoder once.
                                                explicitMediaMime = ambiguousMediaName;
                                                mediaMime =
                                                        ambiguousMediaName
                                                                ? MediaContentProbe.BINARY
                                                                : null;
                                                long resumePos =
                                                        Math.max(0L, exo.getCurrentPosition());
                                                if (resumePos <= 0L
                                                        && lastRequestedSeekTargetMs > 0) {
                                                    resumePos = lastRequestedSeekTargetMs;
                                                }
                                                try {
                                                    exo.setMediaSource(
                                                            playbackSource(uri),
                                                            resumePos > 0L
                                                                    ? resumePos
                                                                    : C.TIME_UNSET);
                                                    exo.prepare();
                                                    return;
                                                } catch (Exception ignored) {
                                                }
                                            }
                                        }
                                    }
                                    lastError = error.getErrorCodeName();
                                    lastErrorCode = error.errorCode;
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
                                    lastTlsError = PlaybackFailure.isTlsError(error);
                                    lastStuckPlayer =
                                            error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
                                                    || isStuckPlayerCause(error);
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
                                    AppLog.w(
                                            "MoviePlayer",
                                            "onPlayerError code="
                                                    + error.errorCode
                                                    + " name="
                                                    + lastError
                                                    + " track="
                                                    + lastErrorTrack
                                                    + " vdec="
                                                    + videoDecoder
                                                    + " dvP5="
                                                    + unsupportedDvProfile5
                                                    + " dvAny="
                                                    + dolbyVisionTrackDetected,
                                            null);
                                    if (errorListener != null)
                                        errorListener.onError(MoviePlayer.this, error.errorCode, 0);
                                }

                                @Override
                                public void onCues(androidx.media3.common.text.CueGroup group) {
                                    if (released || awaitingNextMediaSource) return;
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
                        StringBuilder sb = new StringBuilder();
                        for (androidx.media3.common.text.Cue cue : group.cues) {
                            if (cue != null && cue.text != null && cue.text.length() > 0) {
                                if (sb.length() > 0) sb.append('\n');
                                sb.append(cue.text);
                            }
                        }
                        textCallback.text(sb.toString());
                    }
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

    public boolean isDv5GlToneMapActive() {
        return dv5GlToneMap;
    }

    public boolean isReleased() {
        return released;
    }

    public boolean hasFatalError() {
        return lastErrorCode != 0 || (lastError != null && !lastError.isEmpty());
    }

    public String activeVideoDecoderName() {
        if (exo == null) return videoDecoder == null ? "" : videoDecoder;
        return onMain(() -> videoDecoder == null ? "" : videoDecoder);
    }

    static boolean shouldDisableVideoTrackOnSurfaceInvalid(
            boolean isReleased, boolean isDv5Gl, boolean surfaceInvalid) {
        return surfaceInvalid && !isReleased;
    }

    /**
     * Surface-aware video renderer toggle: disables the Media3 video track cleanly while the
     * output {@link Surface} is detached/invalid so legacy TV MediaCodec HALs never receive frames
     * on a dead surface, then re-enables video output once a fresh valid {@link Surface} arrives.
     */
    public void setVideoOutputInvalid(boolean invalid) {
        if (exo == null) return;
        onMain(
                () -> {
                    if (released || exo == null) return null;
                    boolean disable =
                            shouldDisableVideoTrackOnSurfaceInvalid(
                                    released, dv5GlToneMap, invalid);
                    if (disable) {
                        setSurface(null);
                        // On API 23+ active playback, Media3 setVideoSurface(null) routes safely to
                        // PlaceholderSurface without tearing down 4K hardware MediaCodec or causing
                        // 5-10s GOP freezes on HDMI mode changes. Disable video track only when
                        // paused/backgrounded or pre-API-23.
                        if (!exo.getPlayWhenReady() || android.os.Build.VERSION.SDK_INT < 23) {
                            videoOutputInvalid = true;
                            try {
                                exo.setTrackSelectionParameters(
                                        exo.getTrackSelectionParameters()
                                                .buildUpon()
                                                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                                                .build());
                            } catch (Throwable ignored) {
                            }
                        }
                    } else if (videoOutputInvalid) {
                        videoOutputInvalid = false;
                        try {
                            exo.setTrackSelectionParameters(
                                    exo.getTrackSelectionParameters()
                                            .buildUpon()
                                            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                                            .build());
                        } catch (Throwable ignored) {
                        }
                    }
                    return null;
                });
    }

    boolean canReuseExoKernel() {
        return !released && exo != null && !dv5GlToneMap && !hasFatalError();
    }

    boolean resetForKernelReuse() {
        return resetForKernelReuse(false);
    }

    /**
     * Resets per-episode state on a healthy live {@link ExoPlayer} instance so consecutive episodes
     * in the same series can reuse the existing Media3 kernel without recreating threads/codecs.
     * When {@code keepSurfaceAttached} is {@code true}, keeps {@code currentSurface} bound so the
     * hardware {@code SurfaceView} holds the last frame cleanly without flashing black.
     */
    boolean resetForKernelReuse(final boolean keepSurfaceAttached) {
        if (exo == null || released || dv5GlToneMap) return false;
        RequestScope activeScope = probeScope;
        if (activeScope != null) activeScope.cancel();
        return onMain(
                () -> {
                    if (released || exo == null || dv5GlToneMap) return false;
                    try {
                        main.removeCallbacks(checkDecoderStartup);
                        main.removeCallbacks(restoreExactSeekParameters);
                        main.removeCallbacks(flushCoalescedSeekTask);
                        main.removeCallbacks(clearSeekBreadcrumbTask);
                        coalescedSeekTargetMs = -1;
                        rapidKeyframeSeekActive = false;
                        lastExoSeekAtMs = 0L;
                        resetSeekClockState();
                        exoPendingSeekGen = 0L;
                        exoSeekDiscontinuitySeen = false;
                        lastRequestedSeekTargetMs = -1;
                        zeroSnapbackRecoveryAttempted = false;
                        preparation++;
                        RequestScope curScope = probeScope;
                        if (curScope != null) curScope.cancel();
                        probeScope = null;
                        preparedListener = null;
                        completionListener = null;
                        sizeListener = null;
                        errorListener = null;
                        hdrChangedListener = null;
                        bufferingListener = null;
                        videoOutputListener = null;
                        playIntentListener = null;
                        seekPositionListener = null;
                        textTracksChangedListener = null;
                        audioTracksChangedListener = null;
                        isPlayingChangedListener = null;
                        seamlessTransitionListener = null;
                        cueListener = null;
                        subtitleListener = null;
                        clearQueuedStateOnMain();
                        boolean retainValidSurface =
                                keepSurfaceAttached
                                        && currentSurface != null
                                        && currentSurface.isValid();
                        pendingPlayWhenReady = false;
                        exo.setPlayWhenReady(false);
                        if (retainValidSurface) {
                            // Keep the active codec paused on the live SurfaceView so Android TV
                            // holds the last decoded frame cleanly across episode switches instead
                            // of tearing down the renderer and flashing solid black, while gating
                            // all Episode 1 callbacks and halting LoadControl background reads.
                            awaitingNextMediaSource = true;
                            if (loadControl != null) loadControl.parkedForReuse = true;
                            exo.pause();
                            suppressAutoTransitionCallback = true;
                            try {
                                while (exo.getMediaItemCount() > 1) {
                                    exo.removeMediaItem(1);
                                }
                            } finally {
                                suppressAutoTransitionCallback = false;
                            }
                        } else {
                            awaitingNextMediaSource = false;
                            if (loadControl != null) loadControl.parkedForReuse = false;
                            exo.stop();
                            exo.clearMediaItems();
                            exo.setVideoSurface(null);
                            currentSurface = null;
                        }
                        exo.setPlaybackParameters(
                                androidx.media3.common.PlaybackParameters.DEFAULT);
                        exo.setRepeatMode(Player.REPEAT_MODE_OFF);
                        exo.setVolume(1.0f);
                        exo.setSeekParameters(androidx.media3.exoplayer.SeekParameters.DEFAULT);
                        firstFrameRenderedOnCurrentSurface = false;
                        videoOutputInvalid = false;
                        readySent = false;
                        bufferingActive = false;
                        unsupportedVideo = false;
                        hdrVideo = false;
                        unsupportedDvProfile5 = false;
                        dolbyVisionTrackDetected = false;
                        selectedSourceVideoFormat = null;
                        lastError = "";
                        lastErrorCode = 0;
                        lastErrorTrack = C.TRACK_TYPE_UNKNOWN;
                        lastHttpStatus = 0;
                        lastTlsError = false;
                        lastStuckPlayer = false;
                        hlsFallbackAttempted = false;
                        hardwareInitFailed = false;
                        videoDecoder = "";
                        audioDecoder = "";
                        activeAudioTrackConfig = null;
                        firstFrameMs = -1;
                        prepareStarted = 0L;
                        maxKnownDurationMs = 0;
                        contentLengthBytes = -1L;
                        lastBandwidthEstimateBps = -1L;
                        recentVideoProcessingOffsetMs = Double.NaN;
                        transferredBytesTotal.set(0L);
                        transferCounterInstalled = false;
                        trackUpstreamProxyBytes = false;
                        lastRateBytesSample = 0L;
                        lastRateTimeMs = 0L;
                        lastMeasuredBytesPerSec = -1L;
                        mediaSourceFactory = null;
                        directMovieFactory = null;
                        subtitleDataSourceFactory = null;
                        if (loadControl != null) {
                            loadControl.startupRate = null;
                        }
                        videoInitFailure.clear();
                        decoderStartupStall.reset();
                        hasVideoTrack = null;
                        uri = null;
                        headers = Collections.emptyMap();
                        options = new org.json.JSONObject();
                        mediaMime = null;
                        explicitMediaMime = false;
                        ambiguousMediaName = false;
                        adaptiveVideoBitrateMode = false;
                        manualVideoTrackOverride = false;
                        exo.setTrackSelectionParameters(
                                exo.getTrackSelectionParameters()
                                        .buildUpon()
                                        .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                        .build());
                        return true;
                    } catch (Throwable err) {
                        AppLog.w("MoviePlayer", "resetForKernelReuse failed", err);
                        return false;
                    }
                });
    }

    public void setSurface(Surface surface) {
        onMain(
                () -> {
                    if (released || exo == null) {
                        if (surface == null) {
                            currentSurface = null;
                            firstFrameRenderedOnCurrentSurface = false;
                            releaseDv5GlBridge();
                            return null;
                        }
                        check();
                    }
                    if (dv5GlToneMap) {
                        if (surface == null || !surface.isValid()) {
                            currentSurface = null;
                            firstFrameRenderedOnCurrentSurface = false;
                            exo.setVideoSurface(null);
                            releaseDv5GlBridge();
                            return null;
                        }
                        if (surface == currentSurface && dv5GlBridge != null) {
                            return null;
                        }
                        currentSurface = surface;
                        firstFrameRenderedOnCurrentSurface = false;
                        exo.setVideoSurface(null);
                        releaseDv5GlBridge();
                        Dv5GlSurfaceBridge bridge = Dv5GlSurfaceBridge.create(surface);
                        if (bridge != null && bridge.getDecoderSurface() != null) {
                            dv5GlBridge = bridge;
                            if (lastSurfaceWidth > 0 && lastSurfaceHeight > 0) {
                                bridge.setViewportSize(lastSurfaceWidth, lastSurfaceHeight);
                            }
                            exo.setVideoSurface(bridge.getDecoderSurface());
                        } else {
                            AppLog.w(
                                    "MoviePlayer",
                                    "Dv5GlSurfaceBridge unavailable; reporting fallback error");
                            lastError = "DV5_GL_BRIDGE_INIT_FAILED";
                            if (errorListener != null) {
                                errorListener.onError(
                                        MoviePlayer.this,
                                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                                        0);
                            }
                        }
                        return null;
                    }
                    boolean sameValidSurface =
                            surface != null && surface == currentSurface && surface.isValid();
                    if (!sameValidSurface) {
                        currentSurface = surface;
                        firstFrameRenderedOnCurrentSurface = false;
                        exo.setVideoSurface(surface);
                    }
                    if (surface != null && surface.isValid() && videoOutputInvalid) {
                        videoOutputInvalid = false;
                        try {
                            exo.setTrackSelectionParameters(
                                    exo.getTrackSelectionParameters()
                                            .buildUpon()
                                            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                                            .build());
                        } catch (Throwable ignored) {
                        }
                    }
                    return null;
                });
    }

    private void releaseDv5GlBridge() {
        Dv5GlSurfaceBridge old = dv5GlBridge;
        dv5GlBridge = null;
        if (old != null) {
            old.release();
        }
    }

    private volatile int lastSurfaceWidth;
    private volatile int lastSurfaceHeight;

    public void setSurfaceSize(int width, int height) {
        if (width > 0 && height > 0) {
            lastSurfaceWidth = width;
            lastSurfaceHeight = height;
        }
        Dv5GlSurfaceBridge bridge = dv5GlBridge;
        if (bridge != null) {
            bridge.setViewportSize(width, height);
        }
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
                    return null;
                });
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

    /** Only an already selected, clear SDR video track may supply a watched-episode tile. */
    boolean canRememberVisibleFrame() {
        if (exo == null) return false;
        return onMain(
                () -> {
                    if (released || exo.isCurrentMediaItemLive() || hdrVideo) return false;
                    androidx.media3.common.Format f = exo.getVideoFormat();
                    MediaItem current = exo.getCurrentMediaItem();
                    return current != null
                            && current.localConfiguration != null
                            && current.localConfiguration.drmConfiguration == null
                            && f != null
                            && f.width > 0
                            && f.height > 0
                            && f.drmInitData == null
                            && f.cryptoType == androidx.media3.common.C.CRYPTO_TYPE_NONE
                            && !androidx.media3.common.ColorInfo.isTransferHdr(f.colorInfo)
                            && !MimeTypes.VIDEO_DOLBY_VISION.equals(f.sampleMimeType);
                });
    }

    public boolean isHdrVideo() {
        if (exo == null) return false;
        return onMain(
                () -> {
                    if (released) return false;
                    if (dv5GlToneMap) return false;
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

    public boolean isDolbyVisionTrackDetected() {
        if (exo == null) return false;
        return onMain(() -> dolbyVisionTrackDetected);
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

    static Map<String, String> sanitizeHeadersForAddress(
            Uri address, Map<String, String> sourceHeaders) {
        Map<String, String> out =
                sourceHeaders == null ? new LinkedHashMap<>() : new LinkedHashMap<>(sourceHeaders);
        // Explicitly advertise Accept-Encoding: identity so OkHttp does not inject gzip on
        // media byte-range requests (fixes HTTP 400 on Douyin/DLNA cast CDNs, Issue #305).
        for (java.util.Iterator<Map.Entry<String, String>> it = out.entrySet().iterator();
                it.hasNext(); ) {
            if ("Accept-Encoding".equalsIgnoreCase(it.next().getKey())) {
                it.remove();
            }
        }
        out.put("Accept-Encoding", "identity");
        if (address != null && ProxyAddress.isLoopbackHost(address.getHost())) {
            String capturedOrigin = null;
            String capturedHost = null;
            for (java.util.Iterator<Map.Entry<String, String>> it = out.entrySet().iterator();
                    it.hasNext(); ) {
                Map.Entry<String, String> e = it.next();
                String k = e.getKey();
                if ("Origin".equalsIgnoreCase(k)) {
                    String v = e.getValue();
                    it.remove();
                    if (capturedOrigin == null && v != null && !v.isEmpty()) capturedOrigin = v;
                } else if ("Host".equalsIgnoreCase(k)) {
                    String v = e.getValue();
                    it.remove();
                    if (capturedHost == null && v != null && !v.isEmpty()) capturedHost = v;
                }
            }
            if (capturedOrigin != null) out.put("X-Movie-Origin", capturedOrigin);
            if (capturedHost != null) out.put("X-Movie-Host", capturedHost);
        }
        // DLNA cast may carry a mobile app User-Agent. OkHttp adds "Accept-Encoding: gzip"
        // when the header is absent, and some CDNs reject the mobile-UA + gzip pair as a
        // spoofed client (connection dropped / 400), leaving the renderer buffering forever.
        // Video streams gain nothing from compression, so declare identity explicitly.
        for (java.util.Iterator<String> it = out.keySet().iterator(); it.hasNext(); ) {
            String k = it.next();
            if ("Accept-Encoding".equalsIgnoreCase(k)) {
                it.remove();
            }
        }
        out.put("Accept-Encoding", "identity");
        return out;
    }

    /**
     * Arm Media3 before buffering so audio focus and the playback clock are ready at STATE_READY.
     */
    void prepareForForegroundVod(boolean startWhenReady) {
        if (startWhenReady && exo != null) {
            onMain(
                    () -> {
                        if (released || exo == null) return null;
                        if (awaitingNextMediaSource) {
                            // Defer playWhenReady until startExoPrepare() installs the new episode
                            // MediaSource so Episode 1 never resumes audio/video during async
                            // probe.
                            pendingPlayWhenReady = true;
                        } else {
                            exo.setPlayWhenReady(true);
                        }
                        return null;
                    });
        }
        prepareAsync();
    }

    public void prepareAsync() {
        onMain(
                () -> {
                    check();
                    if (uri == null) throw new IllegalStateException("No media item");
                    final int ticket = ++preparation;
                    RequestScope previousScope = probeScope;
                    if (previousScope != null) previousScope.cancel();
                    final RequestScope scope = new RequestScope();
                    probeScope = scope;
                    final Uri address = uri;
                    final Map<String, String> requestHeaders =
                            sanitizeHeadersForAddress(address, headers);
                    final String epName =
                            options.optString("_episodeName", "").toLowerCase(Locale.ROOT);
                    final boolean isLive = options.optBoolean("live", false);
                    readySent = false;
                    videoDecoder = "";
                    audioDecoder = "";
                    videoInitFailure.clear();
                    hardwareInitFailed = false;
                    decoderStartupStall.reset();
                    main.removeCallbacks(checkDecoderStartup);
                    resetSeekClockState();
                    exoPendingSeekGen = 0L;
                    exoSeekDiscontinuitySeen = false;
                    lastRequestedSeekTargetMs = -1;
                    zeroSnapbackRecoveryAttempted = false;
                    hlsFallbackAttempted = false;
                    maxKnownDurationMs = 0;
                    prepareStarted = android.os.SystemClock.elapsedRealtime();
                    firstFrameMs = -1;
                    firstFrameRenderedOnCurrentSurface = false;
                    hasVideoTrack = null;
                    lastTlsError = false;
                    lastErrorCode = 0;
                    lastErrorTrack = C.TRACK_TYPE_UNKNOWN;

                    String declared = MediaOptions.mime(options);
                    String fullLower = address.toString().toLowerCase(Locale.ROOT);
                    // Query tokens and display names are not container signatures.
                    int uriType = Util.inferContentType(address);
                    boolean explicitHls = uriType == C.CONTENT_TYPE_HLS;
                    boolean explicitDash = uriType == C.CONTENT_TYPE_DASH;
                    String fileName = options.optString("fileName", "");
                    boolean isMountedBluray = BlurayIsoProxy.isBlurayProxyUrl(address.toString());
                    boolean disguised =
                            !isMountedBluray
                                    && MediaContentProbe.needsSignature(
                                            address.getPath(), epName, fileName, declared);
                    if (!disguised
                            && address.isHierarchical()
                            && address.getEncodedQuery() != null) {
                        disguised =
                                MediaContentProbe.disguisedPath(
                                                address.getQueryParameter("filename"))
                                        || MediaContentProbe.disguisedPath(
                                                address.getQueryParameter("fileName"))
                                        || MediaContentProbe.disguisedPath(
                                                address.getQueryParameter("name"));
                    }
                    ambiguousMediaName = disguised;
                    boolean hintedHls =
                            !disguised
                                    && (explicitHls
                                            || fullLower.contains(".m3u8")
                                            || fullLower.contains("type=m3u8")
                                            || fullLower.contains("format=m3u8")
                                            || fullLower.contains("/hls/"));
                    boolean knownContainer =
                            !hintedHls
                                    && !explicitDash
                                    && !detectKnownContainer(epName, address).isEmpty();
                    boolean cloudOrLocalProxy =
                            !isLive
                                    && !hintedHls
                                    && !explicitDash
                                    && isCloudDriveOrLocalProxyContainer(address, fullLower);
                    boolean isLocalScheme =
                            "file".equalsIgnoreCase(address.getScheme())
                                    || "content".equalsIgnoreCase(address.getScheme());
                    // SAF document IDs can be opaque even when the display name was a video.
                    boolean opaqueDocument =
                            "content".equalsIgnoreCase(address.getScheme())
                                    && !knownContainer
                                    && !explicitHls
                                    && !explicitDash
                                    && declared == null;
                    if (!disguised
                            && !opaqueDocument
                            && (isLocalScheme
                                    || isLive
                                    || declared != null
                                    || hintedHls
                                    || explicitDash
                                    || knownContainer
                                    || cloudOrLocalProxy)) {
                        String fastMime =
                                declared != null
                                        ? declared
                                        : hintedHls
                                                ? MimeTypes.APPLICATION_M3U8
                                                : explicitDash ? MimeTypes.APPLICATION_MPD : null;
                        startExoPrepare(address, requestHeaders, scope, fastMime, false, ticket);
                        return null;
                    }

                    // Signed URLs, aliases and opaque SAF IDs can hide the actual container.
                    // Read a bounded prefix off the UI thread before selecting a media source.
                    Thread sniff =
                            new Thread(
                                    () -> {
                                        String mime = null;
                                        try {
                                            mime =
                                                    scope.call(
                                                            () ->
                                                                    sniffMime(
                                                                            context,
                                                                            address,
                                                                            requestHeaders,
                                                                            scope));
                                        } catch (Exception ignored) {
                                        }
                                        if (scope.cancelled) return;
                                        final boolean probed = mime != null;
                                        final String resolvedMime = probed ? mime : declared;
                                        main.post(
                                                () ->
                                                        startExoPrepare(
                                                                address,
                                                                requestHeaders,
                                                                scope,
                                                                resolvedMime,
                                                                probed,
                                                                ticket));
                                    },
                                    "media-type-probe");
                    sniff.setDaemon(true);
                    sniff.start();
                    return null;
                });
    }

    private void startExoPrepare(
            Uri address,
            Map<String, String> requestHeaders,
            RequestScope scope,
            String resolvedMime,
            boolean probed,
            int ticket) {
        if (released || (scope != null && scope.cancelled) || ticket != preparation) return;
        try {
            String userAgent =
                    options.optBoolean("live", false) ? Cms.USER_AGENT : defaultUserAgent(context);
            boolean explicitUa = false;
            for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
                if (header.getKey().equalsIgnoreCase("User-Agent")) {
                    userAgent = header.getValue();
                    explicitUa = true;
                }
            }
            if (!explicitUa && address != null) {
                String cloudUa = TvCloudShareResolver.defaultMediaUaForUrl(address.toString());
                if (!cloudUa.isEmpty()) userAgent = cloudUa;
            }
            OkHttpClient client = mediaHttpClient();
            if (options.has("embySession") && requestHeaders.containsKey("X-Emby-Token")) {
                okhttp3.HttpUrl server = okhttp3.HttpUrl.get(address.toString());
                client =
                        client.newBuilder()
                                .addNetworkInterceptor(
                                        chain -> {
                                            okhttp3.Request req = chain.request();
                                            okhttp3.HttpUrl dest = req.url();
                                            if (!server.scheme().equals(dest.scheme())
                                                    || !server.host().equals(dest.host())
                                                    || server.port() != dest.port()) {
                                                req =
                                                        req.newBuilder()
                                                                .removeHeader("X-Emby-Token")
                                                                .build();
                                            }
                                            return chain.proceed(req);
                                        })
                                .build();
            }
            if (options.has("fnosSession")) {
                final org.json.JSONObject fnosSess = options.optJSONObject("fnosSession");
                final String fnosToken =
                        fnosSess != null
                                ? FnosClient.sanitizeHeaderValue(fnosSess.optString("token", ""))
                                : "";
                final String fnosBase =
                        fnosSess != null
                                ? FnosClient.normalizeBaseUrl(fnosSess.optString("baseUrl", ""))
                                : "";
                final String fnosFnId =
                        fnosSess != null
                                ? FnosClient.extractFnId(fnosSess.optString("fnId", ""))
                                : "";
                if (!fnosToken.isEmpty() && !fnosBase.isEmpty()) {
                    final okhttp3.HttpUrl fnosServer = okhttp3.HttpUrl.parse(fnosBase);
                    if (fnosServer != null
                            && ("http".equals(fnosServer.scheme())
                                    || "https".equals(fnosServer.scheme()))) {
                        client =
                                client.newBuilder()
                                        .addNetworkInterceptor(
                                                chain -> {
                                                    okhttp3.Request req = chain.request();
                                                    okhttp3.HttpUrl dest = req.url();
                                                    boolean same =
                                                            fnosServer
                                                                            .scheme()
                                                                            .equals(dest.scheme())
                                                                    && fnosServer
                                                                            .host()
                                                                            .equals(dest.host())
                                                                    && fnosServer.port()
                                                                            == dest.port();
                                                    if (!same && "https".equals(dest.scheme())) {
                                                        String effectiveFnId =
                                                                !fnosFnId.isEmpty()
                                                                        ? fnosFnId
                                                                        : FnosClient.extractFnId(
                                                                                fnosBase);
                                                        same =
                                                                FnosAccounts
                                                                        .sameOriginOrTrustedFnRelay(
                                                                                fnosBase,
                                                                                effectiveFnId,
                                                                                dest.toString());
                                                    }
                                                    okhttp3.Request.Builder rb = req.newBuilder();
                                                    if (same) {
                                                        String path = dest.encodedPath();
                                                        String query = dest.query();
                                                        rb.header(
                                                                        "Authx",
                                                                        FnosClient.genAuthx(
                                                                                path, query))
                                                                .header("Authorization", fnosToken)
                                                                .header(
                                                                        "Cookie",
                                                                        FnosClient.COOKIE_RELAY)
                                                                .header(
                                                                        "x-trim-client",
                                                                        FnosClient.CLIENT_TYPE)
                                                                .header(
                                                                        "x-trim-client-version",
                                                                        FnosClient.CLIENT_VERSION);
                                                    } else {
                                                        rb.removeHeader("Authorization")
                                                                .removeHeader("Authx")
                                                                .removeHeader("x-trim-client")
                                                                .removeHeader(
                                                                        "x-trim-client-version");
                                                        if (FnosClient.COOKIE_RELAY.equals(
                                                                req.header("Cookie"))) {
                                                            rb.removeHeader("Cookie");
                                                        }
                                                    }
                                                    return chain.proceed(rb.build());
                                                })
                                        .build();
                    }
                }
            }
            // An in-process or plugin loopback proxy can read cached/chunked slices at memory
            // speed, hiding its uplink throughput.
            final StartupTransferRate startupRate =
                    !ijkMode
                                    && !options.optBoolean("live", false)
                                    && ("http".equalsIgnoreCase(address.getScheme())
                                            || "https".equalsIgnoreCase(address.getScheme()))
                                    && Util.inferContentTypeForUriAndMimeType(address, resolvedMime)
                                            == C.CONTENT_TYPE_OTHER
                                    && !ProxyAddress.isLoopbackHost(address.getHost())
                                    && !ProxyAddress.isInProcessMediaProxy(address.toString())
                                    && !ProxyAddress.isSourceProxy(address.toString())
                                    && !BlurayIsoProxy.isBlurayProxyUrl(address.toString())
                            ? new StartupTransferRate()
                            : null;
            loadControl.startupRate = startupRate;
            final boolean trackProgressiveContentLength =
                    !options.optBoolean("live", false)
                            && Util.inferContentTypeForUriAndMimeType(address, resolvedMime)
                                    == C.CONTENT_TYPE_OTHER;
            contentLengthBytes = resolveLocalContentLength(address);
            lastBandwidthEstimateBps = -1L;
            recentVideoProcessingOffsetMs = Double.NaN;
            activeAudioTrackConfig = null;
            androidx.media3.datasource.TransferListener speedTransferListener =
                    new androidx.media3.datasource.TransferListener() {
                        @Override
                        public void onTransferInitializing(
                                androidx.media3.datasource.DataSource source,
                                androidx.media3.datasource.DataSpec dataSpec,
                                boolean isNetwork) {}

                        @Override
                        public void onTransferStart(
                                androidx.media3.datasource.DataSource source,
                                androidx.media3.datasource.DataSpec dataSpec,
                                boolean isNetwork) {
                            if (trackProgressiveContentLength
                                    && isNetwork
                                    && contentLengthBytes <= 0L
                                    && address.equals(dataSpec.uri)) {
                                long totalLen =
                                        extractTotalContentLength(source.getResponseHeaders());
                                if (totalLen > 0L) {
                                    contentLengthBytes = totalLen;
                                }
                            }
                            if (startupRate != null && isNetwork && address.equals(dataSpec.uri)) {
                                startupRate.open(
                                        source,
                                        dataSpec.position == 0
                                                && dataSpec.length == C.LENGTH_UNSET
                                                && dataSpec.httpMethod
                                                        == androidx.media3.datasource.DataSpec
                                                                .HTTP_METHOD_GET,
                                        StartupTransferRate.fullLength(
                                                source.getResponseHeaders()));
                            }
                        }

                        @Override
                        public void onBytesTransferred(
                                androidx.media3.datasource.DataSource source,
                                androidx.media3.datasource.DataSpec dataSpec,
                                boolean isNetwork,
                                int bytesTransferred) {
                            if (bytesTransferred > 0) {
                                transferredBytesTotal.addAndGet(bytesTransferred);
                                if (startupRate != null && startupRate.observing(source))
                                    startupRate.bytes(
                                            source,
                                            android.os.SystemClock.elapsedRealtime(),
                                            bytesTransferred);
                            }
                        }

                        @Override
                        public void onTransferEnd(
                                androidx.media3.datasource.DataSource source,
                                androidx.media3.datasource.DataSpec dataSpec,
                                boolean isNetwork) {
                            if (startupRate != null) startupRate.end(source);
                        }
                    };
            transferredBytesTotal.set(0L);
            lastRateBytesSample = 0L;
            lastRateTimeMs = 0L;
            lastMeasuredBytesPerSec = -1L;
            String addrStr = address != null ? address.toString() : "";
            boolean inProcessProxy = false;
            try {
                java.net.URI parsedAddr = new java.net.URI(addrStr.trim());
                String scheme = parsedAddr.getScheme();
                String host = parsedAddr.getHost();
                int uriPort = parsedAddr.getPort();
                int activeProxyPort = 9978;
                try {
                    activeProxyPort =
                            Class.forName("com.pilipala.marcomovie.ProxyAddress")
                                    .getDeclaredField("port")
                                    .getInt(null);
                } catch (Throwable ignored) {
                }
                boolean loopbackHost =
                        "127.0.0.1".equals(host)
                                || "localhost".equalsIgnoreCase(host)
                                || "::1".equals(host)
                                || "[::1]".equals(host);
                if ("http".equalsIgnoreCase(scheme)
                        && loopbackHost
                        && activeProxyPort > 0
                        && uriPort == activeProxyPort) {
                    String parsedPath = parsedAddr.getPath();
                    if (parsedPath != null
                            && parsedPath.startsWith("/kcache/")
                            && parsedPath.length() > "/kcache/".length()) {
                        inProcessProxy = true;
                    } else if (HlsStreamProxy.isHlsPlaylistPath(parsedPath)) {
                        String rawQuery = parsedAddr.getRawQuery();
                        if (rawQuery != null && !rawQuery.isEmpty()) {
                            for (String pair : rawQuery.split("&")) {
                                int eq = pair.indexOf('=');
                                if (eq > 0
                                        && "sid".equals(pair.substring(0, eq))
                                        && eq + 1 < pair.length()) {
                                    inProcessProxy = true;
                                    break;
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            trackUpstreamProxyBytes = inProcessProxy;
            upstreamProxyBaselineBytes =
                    inProcessProxy ? MediaDiskCache.totalUpstreamNetworkBytes() : 0L;
            transferCounterInstalled =
                    !inProcessProxy && !NetworkSpeedMonitor.isLocalMediaUrl(addrStr);
            OkHttpDataSource.Factory http =
                    new OkHttpDataSource.Factory(client)
                            .setUserAgent(userAgent)
                            .setDefaultRequestProperties(requestHeaders)
                            .setTransferListener(speedTransferListener);
            StartupState startupState = () -> readySent;
            DefaultDataSource.Factory data =
                    new DefaultDataSource.Factory(
                            context, new ChunkedProxyDataSource.Factory(http, startupState));
            mediaMime = resolvedMime;
            explicitMediaMime = probed;
            boolean liveStream = options.optBoolean("live", false);
            boolean mountedBlurayStream = BlurayIsoProxy.isBlurayProxyUrl(addrStr);
            androidx.media3.extractor.text.SubtitleParser.Factory subtitleParsers =
                    new androidx.media3.extractor.text.DefaultSubtitleParserFactory();
            androidx.media3.extractor.DefaultExtractorsFactory extractors =
                    new androidx.media3.extractor.DefaultExtractorsFactory()
                            .setSubtitleParserFactory(subtitleParsers)
                            .setConstantBitrateSeekingEnabled(true)
                            .setTsExtractorTimestampSearchBytes(
                                    resolveTsTimestampSearchBytes(liveStream, mountedBlurayStream))
                            .setTsExtractorFlags(
                                    androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
                                                    .FLAG_ALLOW_NON_IDR_KEYFRAMES
                                            | androidx.media3.extractor.ts
                                                    .DefaultTsPayloadReaderFactory
                                                    .FLAG_DETECT_ACCESS_UNITS
                                            | androidx.media3.extractor.ts
                                                    .DefaultTsPayloadReaderFactory
                                                    .FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS
                                            | androidx.media3.extractor.ts
                                                    .DefaultTsPayloadReaderFactory
                                                    .FLAG_IGNORE_SPLICE_INFO_STREAM);
            androidx.media3.extractor.ExtractorsFactory containers =
                    wrapDisguisedMp3Extractors(extractors, subtitleParsers);
            ResilientLoadErrorPolicy loadErrors =
                    new ResilientLoadErrorPolicy(liveStream, startupState);
            mediaSourceFactory =
                    new DefaultMediaSourceFactory(data, containers)
                            .setSubtitleParserFactory(subtitleParsers)
                            .setLoadErrorHandlingPolicy(loadErrors);
            String lineNameForRouting = options != null ? options.optString("_lineName", "") : "";
            directMovieFactory =
                    shouldUseLargeChunkDirectMovie(
                                    ijkMode,
                                    liveStream,
                                    address,
                                    resolvedMime,
                                    loadControl.canReadLargeChunks(),
                                    lineNameForRouting)
                            ? new androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(
                                            data, containers)
                                    .setLoadErrorHandlingPolicy(loadErrors)
                                    .setContinueLoadingCheckIntervalBytes(
                                            startupRate != null ? 4 * 1024 * 1024 : 2 * 1024 * 1024)
                            : null;
            String logExt =
                    detectKnownContainer(
                            options != null ? options.optString("_episodeName", "") : "", address);
            AppLog.i(
                    "MoviePlayer",
                    "prepare engine="
                            + (ijkMode ? "ijk" : "exo")
                            + " dec="
                            + effectiveDecoderMode
                            + " route="
                            + classifyRouteForLog(address)
                            + " ext="
                            + (logExt.isEmpty() ? "unknown" : logExt)
                            + " live="
                            + liveStream
                            + " direct="
                            + (directMovieFactory != null));
            subtitleDataSourceFactory = data;
            boolean forceHighest =
                    shouldForceHighestSupportedBitrate(
                            liveStream,
                            options.optBoolean("livePreferHighQuality", true),
                            options.optBoolean("vodPreferHighQuality", true));
            adaptiveVideoBitrateMode = !forceHighest;
            manualVideoTrackOverride = false;
            androidx.media3.common.TrackSelectionParameters.Builder paramBuilder =
                    exo.getTrackSelectionParameters()
                            .buildUpon()
                            .setForceHighestSupportedBitrate(forceHighest);
            if (liveStream) {
                // Tunneling on interlaced 1080i IPTV broadcasts causes white mosaic artifacts on
                // many Amlogic/Rockchip/MediaTek TV SoCs; keep tunneling off for live TV.
                if (paramBuilder
                        instanceof
                        androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters
                                .Builder) {
                    ((androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters
                                            .Builder)
                                    paramBuilder)
                            .setTunnelingEnabled(false);
                }
            }
            exo.setTrackSelectionParameters(paramBuilder.build());
            awaitingNextMediaSource = false;
            if (loadControl != null) loadControl.parkedForReuse = false;
            exo.setMediaSource(playbackSource(address));
            exo.prepare();
            if (pendingPlayWhenReady) {
                pendingPlayWhenReady = false;
                exo.setPlayWhenReady(true);
            }
        } catch (Throwable error) {
            if (error instanceof ThreadDeath) throw (ThreadDeath) error;
            lastError = error.getClass().getSimpleName();
            if (errorListener != null)
                errorListener.onError(
                        MoviePlayer.this, PlaybackException.ERROR_CODE_UNSPECIFIED, 0);
        }
    }

    static boolean shouldForceHighestSupportedBitrate(
            boolean liveStream, boolean livePreferHighQuality, boolean vodPreferHighQuality) {
        return liveStream ? livePreferHighQuality : vodPreferHighQuality;
    }

    static boolean retryUnverifiedManifest(
            boolean ambiguousName, boolean verifiedType, int errorCode) {
        return ambiguousName
                && !verifiedType
                && (errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                        || errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED);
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

    private static boolean isCloudDriveOrLocalProxyHost(String host, String fullLower) {
        if (fullLower == null || fullLower.isEmpty()) return false;
        if (fullLower.contains("m3u8") || fullLower.contains(".mpd")) return false;
        if (ProxyAddress.isLoopbackHost(host)
                && (isBinaryNetdiskLoopbackProxy(fullLower)
                        || fullLower.contains("/kcache/")
                        || fullLower.contains("/bluray/"))) {
            return true;
        }
        return host.contains("quark.cn")
                || host.contains("uc.cn")
                || host.contains("ucweb.com")
                || host.contains("aliyundrive")
                || host.contains("alipan")
                || host.contains("alicdn")
                || host.contains("baidupcs")
                || host.contains("pcs.baidu")
                || host.contains("pan.baidu")
                || host.contains("bdstatic")
                || host.contains("bcebos")
                || host.contains("115.com")
                || host.contains("115cdn")
                || host.contains("anxia.com")
                || host.contains("123pan")
                || host.contains("123957")
                || host.contains("123865")
                || host.contains("189.cn")
                || host.contains("ctyunxs")
                || host.contains("189cube")
                || host.contains("139.com")
                || host.contains("mypikpak")
                || host.contains("xunlei")
                || host.contains("sandai.net");
    }

    static boolean isNetdiskLineName(String lineName) {
        if (lineName == null || lineName.trim().isEmpty()) return false;
        String lower = lineName.trim().toLowerCase(Locale.ROOT);
        return lower.contains("夸克")
                || lower.contains("夸父")
                || lower.contains("quark")
                || lower.contains("优汐")
                || lower.contains("uc")
                || lower.contains("百度")
                || lower.contains("嘟嘟")
                || lower.contains("baidu")
                || lower.contains("阿里")
                || lower.contains("阿狸")
                || lower.contains("ali")
                || lower.contains("115")
                || lower.contains("天翼")
                || lower.contains("189")
                || lower.contains("移动")
                || lower.contains("139")
                || lower.contains("和彩云")
                || lower.contains("123")
                || lower.contains("迅雷")
                || lower.contains("光鸭")
                || lower.contains("pikpak")
                || lower.contains("网盘");
    }

    static boolean shouldUseLargeChunkDirectMovie(
            boolean ijkMode,
            boolean liveStream,
            Uri address,
            String resolvedMime,
            boolean canReadLargeChunks) {
        return shouldUseLargeChunkDirectMovie(
                ijkMode, liveStream, address, resolvedMime, canReadLargeChunks, "");
    }

    static boolean shouldUseLargeChunkDirectMovie(
            boolean ijkMode,
            boolean liveStream,
            Uri address,
            String resolvedMime,
            boolean canReadLargeChunks,
            String lineName) {
        if (ijkMode || liveStream || !canReadLargeChunks || address == null) return false;
        if (isNetdiskLineName(lineName)) return false;
        String scheme = address.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
        if (Util.inferContentTypeForUriAndMimeType(address, resolvedMime) != C.CONTENT_TYPE_OTHER) {
            return false;
        }
        if (ProxyAddress.isLoopbackHost(address.getHost())) return false;
        String fullLower = address.toString().toLowerCase(Locale.ROOT);
        return !isCloudDriveOrLocalProxyContainer(address, fullLower);
    }

    static boolean shouldEnableProgressiveVodReserve(
            boolean ijkMode, boolean liveStream, Uri address, String mimeType) {
        return shouldEnableProgressiveVodReserve(ijkMode, liveStream, address, mimeType, "");
    }

    static boolean shouldEnableProgressiveVodReserve(
            boolean ijkMode, boolean liveStream, Uri address, String mimeType, String lineName) {
        if (ijkMode || liveStream || address == null) return false;
        if (isNetdiskLineName(lineName)) return false;
        if (Util.inferContentTypeForUriAndMimeType(address, mimeType) != C.CONTENT_TYPE_OTHER) {
            return false;
        }
        if (ProxyAddress.isLoopbackHost(address.getHost())) return false;
        String fullLower = address.toString().toLowerCase(Locale.ROOT);
        return !isCloudDriveOrLocalProxyContainer(address, fullLower);
    }

    static String classifyRouteForLog(Uri address) {
        if (address == null) return "empty";
        String scheme = address.getScheme();
        if ("file".equalsIgnoreCase(scheme) || "content".equalsIgnoreCase(scheme)) {
            return "local";
        }
        String host = address.getHost() == null ? "" : address.getHost().toLowerCase(Locale.ROOT);
        String fullLower = address.toString().toLowerCase(Locale.ROOT);
        if (ProxyAddress.isLoopbackHost(host)) {
            if (fullLower.contains("/kcache/")) return "kcache";
            if (fullLower.contains("/hls")) return "hls-proxy";
            if (fullLower.contains("/bluray/")) return "bluray-proxy";
            if (fullLower.contains("/proxy")) return "proxy";
            return "loopback";
        }
        if (isCloudDriveOrLocalProxyHost(host, fullLower)) return "cloud";
        return "direct";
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
                return appendBdavM2tsExtractor(
                        reorderDisguisedMp3Extractors(base.createExtractors()),
                        parserRef[0],
                        java.util.Collections.emptyMap());
            }

            @Override
            public androidx.media3.extractor.Extractor[] createExtractors(
                    Uri uri, Map<String, java.util.List<String>> responseHeaders) {
                Map<Integer, String> pidLanguages =
                        uri != null
                                ? BlurayIsoProxy.resolveLeasePidLanguages(uri.toString())
                                : java.util.Collections.emptyMap();
                return appendBdavM2tsExtractor(
                        reorderDisguisedMp3Extractors(base.createExtractors(uri, responseHeaders)),
                        parserRef[0],
                        pidLanguages);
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

    private static String sniffMime(
            Context context, Uri address, Map<String, String> requestHeaders, RequestScope scope) {
        if (scope != null && scope.cancelled) return null;
        try {
            if ("file".equalsIgnoreCase(address.getScheme())
                    || "content".equalsIgnoreCase(address.getScheme())) {
                android.os.CancellationSignal signal = new android.os.CancellationSignal();
                Runnable cancel = signal::cancel;
                RequestScope.onCancel(cancel);
                try (android.content.res.AssetFileDescriptor fd =
                        context.getContentResolver()
                                .openAssetFileDescriptor(address, "r", signal)) {
                    if (fd == null || fd.getParcelFileDescriptor().getStatSize() < 0) return null;
                    try (java.io.InputStream stream = fd.createInputStream()) {
                        return MediaContentProbe.probeFile(stream);
                    }
                } finally {
                    RequestScope.offCancel(cancel);
                }
            }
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
                    // Replaying from EOF can retain playWhenReady and emit no change callback.
                    notifyPlayIntent(true);
                    return null;
                });
    }

    public void pause() {
        onMain(
                () -> {
                    if (!released && exo != null) {
                        exo.pause();
                        notifyPlayIntent(false);
                    }
                    return null;
                });
    }

    private static final long LEGACY_SEEK_COALESCE_MS = 180L;
    private static final long SEEK_BREADCRUMB_SETTLE_MS = 2200L;
    private long lastExoSeekAtMs;
    private long lastExoFlushAtMs;
    private boolean rapidKeyframeSeekActive;
    private int coalescedSeekTargetMs = -1;
    private final Runnable restoreExactSeekParameters =
            () -> {
                if (!released && exo != null) {
                    if (!exoSeekDiscontinuitySeen || coalescedSeekTargetMs >= 0) {
                        main.postDelayed(this.restoreExactSeekParameters, 500L);
                        return;
                    }
                    rapidKeyframeSeekActive = false;
                    exo.setSeekParameters(androidx.media3.exoplayer.SeekParameters.DEFAULT);
                } else {
                    rapidKeyframeSeekActive = false;
                }
            };
    private final Runnable clearSeekBreadcrumbTask = this::clearSeekBreadcrumbNow;

    private void clearSeekBreadcrumbNow() {
        if (!released) {
            CrashReportStore.clearPreApi30BreadcrumbSyncIfSamePid(context);
        }
    }

    private final Runnable flushCoalescedSeekTask =
            () -> {
                int target = coalescedSeekTargetMs;
                coalescedSeekTargetMs = -1;
                if (released || exo == null || target < 0) return;
                dispatchExoSeekNow(target);
            };

    private void scheduleSeekBreadcrumbClear() {
        main.removeCallbacks(clearSeekBreadcrumbTask);
        if (android.os.Build.VERSION.SDK_INT < 30 && !released) {
            main.postDelayed(clearSeekBreadcrumbTask, SEEK_BREADCRUMB_SETTLE_MS);
        }
    }

    static int resolveTsTimestampSearchBytes(boolean liveStream, boolean mountedBlurayStream) {
        if (liveStream) return 3600 * 188;
        return mountedBlurayStream ? 24000 * 188 : 32000 * 188;
    }

    static boolean shouldRecoverUnexpectedZeroSnapback(
            int requestedSeekTargetMs,
            long landedPositionMs,
            long durationMs,
            boolean seekable,
            boolean alreadyRecovered) {
        if (alreadyRecovered || !seekable) return false;
        if (requestedSeekTargetMs < 15_000) return false;
        if (durationMs > 0L && requestedSeekTargetMs >= durationMs - 2_000L) return false;
        return landedPositionMs >= 0L && landedPositionMs <= 2_500L;
    }

    private void dispatchExoSeekNow(int clamped) {
        int prePos = milliseconds(exo.getCurrentPosition());
        lastRequestedSeekTargetMs = clamped;
        zeroSnapbackRecoveryAttempted = false;
        lastExoFlushAtMs = android.os.SystemClock.elapsedRealtime();
        main.removeCallbacks(clearSeekBreadcrumbTask);
        if (android.os.Build.VERSION.SDK_INT < 30 && readySent) {
            CrashReportStore.notePreApi30SeekStarted(
                    context,
                    televisionSubtitles,
                    ijkMode ? 2 : 0,
                    effectiveDecoderMode,
                    prePos,
                    clamped);
        }
        loadControl.finishInitialTransfer();
        exoPendingSeekGen = beginSeek(clamped, prePos);
        exoSeekDiscontinuitySeen = false;
        exo.seekTo(clamped);
    }

    public void seekTo(int ms) {
        onMain(
                () -> {
                    check();
                    int clamped = Math.max(0, ms);
                    long now = android.os.SystemClock.elapsedRealtime();
                    boolean rapidConsecutive =
                            lastExoSeekAtMs > 0L && (now - lastExoSeekAtMs) < 650L;
                    lastExoSeekAtMs = now;
                    if (rapidConsecutive && !rapidKeyframeSeekActive) {
                        // Switch rapid consecutive seeks to CLOSEST_SYNC so hardware MediaCodec
                        // renders sync keyframes in 1 packet instead of thrashing mid-GOP preroll.
                        rapidKeyframeSeekActive = true;
                        exo.setSeekParameters(
                                androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC);
                    }
                    if (rapidKeyframeSeekActive) {
                        main.removeCallbacks(restoreExactSeekParameters);
                        main.postDelayed(restoreExactSeekParameters, 850L);
                    }
                    long sinceFlush = lastExoFlushAtMs > 0L ? (now - lastExoFlushAtMs) : -1L;
                    if (shouldCoalesceInFlightSeek(
                            android.os.Build.VERSION.SDK_INT,
                            exoSeekDiscontinuitySeen,
                            sinceFlush,
                            LEGACY_SEEK_COALESCE_MS)) {
                        coalescedSeekTargetMs = clamped;
                        main.removeCallbacks(flushCoalescedSeekTask);
                        long delay = Math.max(40L, LEGACY_SEEK_COALESCE_MS - sinceFlush);
                        main.postDelayed(flushCoalescedSeekTask, delay);
                        return null;
                    }
                    coalescedSeekTargetMs = -1;
                    main.removeCallbacks(flushCoalescedSeekTask);
                    dispatchExoSeekNow(clamped);
                    return null;
                });
    }

    public boolean isPlaying() {
        return onMain(() -> !released && exo != null && exo.isPlaying());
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
                () ->
                        released || exo == null
                                ? 0
                                : Math.round(
                                        exo.getVideoSize().width
                                                * exo.getVideoSize().pixelWidthHeightRatio));
    }

    float videoFrameRate() {
        return onMain(
                () -> {
                    if (released || exo == null) return 0f;
                    androidx.media3.common.Format vf = exo.getVideoFormat();
                    if (vf != null && vf.frameRate > 0f) return vf.frameRate;
                    androidx.media3.common.Format srcVf = selectedSourceVideoFormat;
                    return srcVf != null && srcVf.frameRate > 0f ? srcVf.frameRate : 0f;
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
        if (m.contains("dts-hd") || m.contains("dtshd")) return "DTS-HD";
        if (m.contains("dts")) return "DTS";
        if (m.contains("raw") || m.contains("pcm")) return "LPCM";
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
                    return sb.toString();
                });
    }

    public java.util.List<String> mediaBadges() {
        return onMain(
                () -> {
                    java.util.List<String> out = new java.util.ArrayList<>(4);
                    if (released || exo == null) return out;
                    androidx.media3.common.Format vf = exo.getVideoFormat();
                    androidx.media3.common.Format srcVf = selectedSourceVideoFormat;
                    if (dv5GlToneMap && srcVf != null) {
                        vf = srcVf;
                    }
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
                    } else if (vf != null) {
                        String vc = shortVideoCodec(vf.sampleMimeType);
                        if (!vc.isEmpty() && !"杜比视界".equals(vc)) out.add(vc);
                    }

                    if (af != null && af.sampleMimeType != null) {
                        String am = af.sampleMimeType.toLowerCase(Locale.ROOT);
                        int ch = af.channelCount;
                        String chTag =
                                ch == 8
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

                    boolean swDec = isSoftwareVideoDecoderName(videoDecoder);
                    out.add(ijkMode ? "IJK 播放" : (swDec ? "软解播放" : "原生播放"));
                    return out;
                });
    }

    public int getVideoHeight() {
        return onMain(() -> released || exo == null ? 0 : exo.getVideoSize().height);
    }

    public String getLastError() {
        return onMain(() -> lastError);
    }

    static boolean isAudioPlaybackError(int errorCode, int errorTrack) {
        return errorTrack == C.TRACK_TYPE_AUDIO || (errorCode >= 5000 && errorCode < 6000);
    }

    public int getLastErrorTrack() {
        return onMain(() -> lastErrorTrack);
    }

    public int getLastHttpStatus() {
        return onMain(() -> lastHttpStatus);
    }

    public boolean isUsingFfmpegAudio() {
        return onMain(
                () ->
                        effectiveDecoderMode == 2
                                || effectiveDecoderMode == 3
                                || (audioDecoder != null
                                        && audioDecoder
                                                .toLowerCase(Locale.ROOT)
                                                .contains("ffmpeg")));
    }

    public int softFallbackMode() {
        return onMain(() -> isAudioPlaybackError(lastErrorCode, lastErrorTrack) ? 3 : 2);
    }

    public String getFailureMessage(int code) {
        return onMain(() -> PlaybackFailure.message(code, lastHttpStatus, lastTlsError));
    }

    public org.json.JSONObject decoderDiagnostics() {
        return onMain(
                () -> {
                    org.json.JSONObject info =
                            new org.json.JSONObject()
                                    .put("video_decoder", videoDecoder)
                                    .put("audio_decoder", audioDecoder)
                                    .put("output_state", videoOutputStateName())
                                    .put("tls_error", lastTlsError);
                    if (!videoInitFailure.name.isEmpty()) {
                        info.put("video_init_failed_decoder", videoInitFailure.name)
                                .put("video_init_failure_code", videoInitFailure.code);
                    }
                    if (hasVideoTrack != null) {
                        info.put("has_video_track", hasVideoTrack.booleanValue());
                    }
                    if (released || exo == null) return info;
                    androidx.media3.common.Format vf = exo.getVideoFormat(),
                            af = exo.getAudioFormat();
                    if (vf != null) {
                        info.put("video_mime", vf.sampleMimeType)
                                .put("width", vf.width)
                                .put("height", vf.height)
                                .put("frame_rate", vf.frameRate);
                        if (vf.colorInfo != null)
                            info.put("color_space", vf.colorInfo.colorSpace)
                                    .put("color_transfer", vf.colorInfo.colorTransfer)
                                    .put("color_range", vf.colorInfo.colorRange)
                                    .put("luma_bitdepth", vf.colorInfo.lumaBitdepth)
                                    .put(
                                            "hdr",
                                            androidx.media3.common.ColorInfo.isTransferHdr(
                                                    vf.colorInfo));
                    }
                    info.put("first_frame_ms", firstFrameMs);
                    if (af != null)
                        info.put("audio_mime", af.sampleMimeType).put("channels", af.channelCount);
                    androidx.media3.exoplayer.DecoderCounters vc = exo.getVideoDecoderCounters(),
                            ac = exo.getAudioDecoderCounters();
                    if (vc != null) {
                        vc.ensureUpdated();
                        info.put("video_rendered", vc.renderedOutputBufferCount)
                                .put("video_dropped", vc.droppedBufferCount);
                    }
                    if (ac != null) {
                        ac.ensureUpdated();
                        info.put("audio_rendered", ac.renderedOutputBufferCount);
                    }
                    return info;
                });
    }

    static long extractTotalContentLength(Map<String, java.util.List<String>> headers) {
        if (headers == null || headers.isEmpty()) return -1L;
        String range = "";
        String length = "";
        for (Map.Entry<String, java.util.List<String>> h : headers.entrySet()) {
            if (h.getKey() == null || h.getValue() == null || h.getValue().isEmpty()) continue;
            String value = h.getValue().get(0);
            if (value == null) continue;
            if ("Content-Encoding".equalsIgnoreCase(h.getKey())
                    && !"identity".equalsIgnoreCase(value.trim())) {
                return -1L;
            }
            if ("Content-Range".equalsIgnoreCase(h.getKey())) range = value.trim();
            else if ("Content-Length".equalsIgnoreCase(h.getKey())) length = value.trim();
        }
        try {
            if (!range.isEmpty()) {
                int slash = range.lastIndexOf('/');
                if (slash > 0 && slash + 1 < range.length()) {
                    String totalStr = range.substring(slash + 1).trim();
                    if (!"*".equals(totalStr)) {
                        long total = Long.parseLong(totalStr);
                        if (total > 0L) return total;
                    }
                }
            }
            if (!length.isEmpty()) {
                long bytes = Long.parseLong(length);
                if (bytes > 0L) return bytes;
            }
        } catch (RuntimeException ignored) {
        }
        return -1L;
    }

    private static long resolveLocalContentLength(Uri address) {
        if (address == null) return -1L;
        try {
            if ("file".equalsIgnoreCase(address.getScheme())) {
                String path = address.getPath();
                if (path != null && !path.isEmpty()) {
                    java.io.File f = new java.io.File(path);
                    if (f.isFile() && f.length() > 0L) return f.length();
                }
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    boolean isIjkCompatMode() {
        return ijkMode;
    }

    /** Optional asynchronous live telemetry refresh hook (used by MPV off the main thread). */
    public void refreshLiveTelemetryAsync(Runnable onReady) {
        if (onReady != null) main.post(onReady);
    }

    /** Rich real-time telemetry snapshot for the Android TV playback details dashboard. */
    public org.json.JSONObject playbackTelemetry() {
        return onMain(
                () -> {
                    org.json.JSONObject info = new org.json.JSONObject();
                    info.put("engine", ijkMode ? "ijk_compat" : "exo");
                    info.put(
                            "engine_label",
                            ijkMode ? "IJK 兼容 (Media3 + FFmpeg)" : "Exo (Media3 1.10)");
                    info.put("video_decoder", videoDecoder);
                    info.put("video_decoder_software", isSoftwareVideoDecoderName(videoDecoder));
                    info.put("audio_decoder", audioDecoder);
                    info.put("output_state", videoOutputStateName());
                    info.put("first_frame_ms", firstFrameMs);
                    info.put("dv5_gl_tonemap", dv5GlToneMap || dv5GlBridge != null);
                    info.put("media_url", uri != null ? uri.toString() : "");
                    info.put("media_mime", mediaMime != null ? mediaMime : "");
                    info.put("last_error", lastError != null ? lastError : "");
                    info.put("content_length_bytes", contentLengthBytes);
                    info.put("transferred_bytes", transferredBytesTotal.get());
                    if (lastBandwidthEstimateBps > 0L) {
                        info.put("bandwidth_estimate_bps", lastBandwidthEstimateBps);
                    }
                    TvAudioEffectProcessor dsp = audioEffects;
                    if (dsp != null) {
                        info.put("audio_effect_preset", dsp.getAudioEffect());
                        info.put("audio_loudness_boost_db", dsp.getLoudnessBoostDb());
                        info.put("audio_in_app_dsp", true);
                    }
                    TvExoLoadControl lc = loadControl;
                    if (lc != null) {
                        int alloc = lc.getAllocatedBufferBytes();
                        int target = lc.getTargetBufferBytes();
                        if (alloc >= 0) info.put("buffer_allocated_bytes", alloc);
                        if (target > 0) info.put("buffer_target_bytes", target);
                        long selBps = lc.getSelectedTracksBitrateBps();
                        if (selBps > 0L) info.put("selected_tracks_bps", selBps);
                    }
                    if (released || exo == null) return info;

                    info.put("playing", exo.isPlaying());
                    info.put("speed", exo.getPlaybackParameters().speed);
                    info.put("position_ms", milliseconds(exo.getCurrentPosition()));
                    info.put("duration_ms", getDuration());
                    info.put("buffered_duration_ms", Math.max(0L, exo.getTotalBufferedDuration()));
                    info.put("buffered_percent", exo.getBufferedPercentage());
                    androidx.media3.common.TrackSelectionParameters tsp =
                            exo.getTrackSelectionParameters();
                    info.put(
                            "tunneling_enabled",
                            (tsp
                                            instanceof
                                            androidx.media3.exoplayer.trackselection
                                                    .DefaultTrackSelector.Parameters)
                                    && ((androidx.media3.exoplayer.trackselection
                                                            .DefaultTrackSelector.Parameters)
                                                    tsp)
                                            .tunnelingEnabled);

                    androidx.media3.common.Format vf = exo.getVideoFormat();
                    androidx.media3.common.Format srcVf = selectedSourceVideoFormat;
                    androidx.media3.common.Format metaVf =
                            (dv5GlToneMap && srcVf != null) ? srcVf : (vf != null ? vf : srcVf);
                    androidx.media3.common.VideoSize vs = exo.getVideoSize();
                    int w =
                            vf != null && vf.width > 0
                                    ? vf.width
                                    : (metaVf != null && metaVf.width > 0
                                            ? metaVf.width
                                            : vs.width);
                    int h =
                            vf != null && vf.height > 0
                                    ? vf.height
                                    : (metaVf != null && metaVf.height > 0
                                            ? metaVf.height
                                            : vs.height);
                    info.put("width", Math.max(0, w));
                    info.put("height", Math.max(0, h));
                    if (vs.width > 0 && vs.height > 0) {
                        info.put("display_width", Math.round(vs.width * vs.pixelWidthHeightRatio));
                        info.put("display_height", vs.height);
                        info.put("pixel_ratio", vs.pixelWidthHeightRatio);
                    }
                    if (metaVf != null) {
                        if (metaVf.sampleMimeType != null) {
                            info.put("video_mime", metaVf.sampleMimeType);
                        }
                        if (metaVf.codecs != null && !metaVf.codecs.isEmpty()) {
                            info.put("video_codecs", metaVf.codecs);
                        } else if (srcVf != null
                                && srcVf.codecs != null
                                && !srcVf.codecs.isEmpty()) {
                            info.put("video_codecs", srcVf.codecs);
                        }
                        if (metaVf.containerMimeType != null
                                && !metaVf.containerMimeType.isEmpty()) {
                            info.put("container_mime", metaVf.containerMimeType);
                        }
                        float fps =
                                vf != null && vf.frameRate > 0f ? vf.frameRate : metaVf.frameRate;
                        if (fps > 0f) info.put("frame_rate", fps);
                        int vBitrate =
                                metaVf.bitrate > 0
                                        ? metaVf.bitrate
                                        : (metaVf.averageBitrate > 0
                                                ? metaVf.averageBitrate
                                                : metaVf.peakBitrate);
                        if (vBitrate <= 0 && srcVf != null) {
                            vBitrate =
                                    srcVf.bitrate > 0
                                            ? srcVf.bitrate
                                            : (srcVf.averageBitrate > 0
                                                    ? srcVf.averageBitrate
                                                    : srcVf.peakBitrate);
                        }
                        if (vBitrate > 0) info.put("video_bitrate", vBitrate);
                        int dvProf = DecoderRenderersFactory.extractDolbyVisionProfile(metaVf);
                        if (dvProf < 0 && srcVf != null) {
                            dvProf = DecoderRenderersFactory.extractDolbyVisionProfile(srcVf);
                        }
                        if (dvProf >= 0) info.put("dv_profile", dvProf);
                        int dvCompat =
                                DecoderRenderersFactory.extractDolbyVisionCompatibilityId(
                                        srcVf != null ? srcVf : metaVf);
                        if (dvCompat >= 0) info.put("dv_compat_id", dvCompat);

                        androidx.media3.common.ColorInfo ci =
                                metaVf.colorInfo != null
                                        ? metaVf.colorInfo
                                        : (srcVf != null ? srcVf.colorInfo : null);
                        if (ci != null) {
                            info.put("color_space", ci.colorSpace);
                            info.put("color_transfer", ci.colorTransfer);
                            info.put("color_range", ci.colorRange);
                            info.put("luma_bitdepth", ci.lumaBitdepth);
                            info.put("chroma_bitdepth", ci.chromaBitdepth);
                            info.put("hdr", androidx.media3.common.ColorInfo.isTransferHdr(ci));
                            info.put(
                                    "has_hdr_static_info",
                                    ci.hdrStaticInfo != null && ci.hdrStaticInfo.length > 0);
                        }
                    }

                    androidx.media3.common.Format af = exo.getAudioFormat();
                    if (af != null) {
                        if (af.sampleMimeType != null) info.put("audio_mime", af.sampleMimeType);
                        if (af.codecs != null && !af.codecs.isEmpty()) {
                            info.put("audio_codecs", af.codecs);
                        }
                        if (af.channelCount > 0) info.put("audio_channels", af.channelCount);
                        if (af.sampleRate > 0) info.put("audio_sample_rate", af.sampleRate);
                        int aBitrate =
                                af.bitrate > 0
                                        ? af.bitrate
                                        : (af.averageBitrate > 0
                                                ? af.averageBitrate
                                                : af.peakBitrate);
                        if (aBitrate > 0) info.put("audio_bitrate", aBitrate);
                        if (af.pcmEncoding != androidx.media3.common.Format.NO_VALUE) {
                            info.put("audio_pcm_encoding", af.pcmEncoding);
                        }
                        if (af.language != null && !af.language.isEmpty()) {
                            info.put("audio_language", af.language);
                        }
                        if (af.label != null && !af.label.isEmpty()) {
                            info.put("audio_label", af.label);
                        }
                    }

                    androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig atCfg =
                            activeAudioTrackConfig;
                    if (atCfg != null) {
                        info.put("audio_track_encoding", atCfg.encoding);
                        info.put("audio_track_sample_rate", atCfg.sampleRate);
                        int maskBits = atCfg.channelConfig & ~0x03;
                        int outCh = maskBits != 0 ? Integer.bitCount(maskBits) : 0;
                        if (outCh > 0) info.put("audio_track_channels", outCh);
                        info.put("audio_track_tunneling", atCfg.tunneling);
                        info.put("audio_track_offload", atCfg.offload);
                        if (atCfg.bufferSize > 0) {
                            info.put("audio_track_buffer_bytes", atCfg.bufferSize);
                        }
                    }

                    androidx.media3.exoplayer.DecoderCounters vc = exo.getVideoDecoderCounters();
                    if (vc != null) {
                        vc.ensureUpdated();
                        info.put("video_rendered", vc.renderedOutputBufferCount);
                        info.put("video_dropped", vc.droppedBufferCount);
                        info.put("video_dropped_input", vc.droppedInputBufferCount);
                        info.put("video_dropped_to_keyframe", vc.droppedToKeyframeCount);
                        info.put(
                                "video_max_consecutive_dropped",
                                vc.maxConsecutiveDroppedBufferCount);
                        double offsetMs = recentVideoProcessingOffsetMs;
                        if (Double.isNaN(offsetMs) && vc.videoFrameProcessingOffsetCount > 0) {
                            offsetMs =
                                    (vc.totalVideoFrameProcessingOffsetUs
                                                    / (double) vc.videoFrameProcessingOffsetCount)
                                            / 1000.0;
                        }
                        if (!Double.isNaN(offsetMs) && !Double.isInfinite(offsetMs)) {
                            info.put("video_processing_offset_ms", offsetMs);
                        }
                    }
                    androidx.media3.exoplayer.DecoderCounters ac = exo.getAudioDecoderCounters();
                    if (ac != null) {
                        ac.ensureUpdated();
                        info.put("audio_rendered", ac.renderedOutputBufferCount);
                    }
                    return info;
                });
    }

    public String playbackInfo() {
        org.json.JSONObject d = decoderDiagnostics();
        return (ijkMode ? "IJK 兼容模式 (Media3 + FFmpeg)\n视频：" : "Exo (Media3)\n视频：")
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

    public boolean supportsInAppAudioEffects() {
        return exo != null && audioEffects != null && !released;
    }

    public void applyInAppAudioEffect(int preset) {
        TvAudioEffectProcessor dsp = audioEffects;
        if (dsp != null) dsp.setAudioEffect(preset);
    }

    public void applyInAppLoudnessBoost(int boostDb) {
        TvAudioEffectProcessor dsp = audioEffects;
        if (dsp != null) dsp.setLoudnessBoostDb(boostDb);
    }

    public long getFirstFrameMs() {
        return firstFrameMs;
    }

    static boolean isSystemPlayerUnsupportedContainer(
            String url, String episodeName, String declaredMime) {
        String mime = declaredMime == null ? "" : declaredMime.trim().toLowerCase(Locale.ROOT);
        if ("application/x-iso9660-image".equals(mime)
                || mime.contains("iso9660")
                || mime.contains("bdmv")) {
            return true;
        }
        String path = url == null ? "" : url.trim().toLowerCase(Locale.ROOT);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int h = path.indexOf('#');
        if (h >= 0) path = path.substring(0, h);
        String epLower = episodeName == null ? "" : episodeName.trim().toLowerCase(Locale.ROOT);
        return path.endsWith(".iso")
                || path.endsWith(".bdmv")
                || path.endsWith(".m2ts")
                || path.endsWith(".mpls")
                || path.contains("/bdmv/")
                || path.endsWith("/index.bdmv")
                || epLower.endsWith(".iso")
                || epLower.endsWith(".m2ts")
                || epLower.contains("index.bdmv");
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
        loadControl.localFile =
                "file".equalsIgnoreCase(address.getScheme())
                        || (address.getScheme() == null && address.toString().startsWith("/"));
        loadControl.progressiveVod =
                shouldEnableProgressiveVodReserve(
                        ijkMode,
                        options.optBoolean("live", false),
                        address,
                        item.localConfiguration.mimeType,
                        options.optString("_lineName", ""));
        // Reduce loader handoffs while the playback thread configures a codec for a direct movie.
        boolean directMovie =
                directMovieFactory != null
                        && loadControl.progressiveVod
                        && item.localConfiguration.drmConfiguration == null
                        && localClearKeyJson == null
                        && item.localConfiguration.subtitleConfigurations.isEmpty();
        androidx.media3.exoplayer.source.MediaSource video =
                directMovie
                        ? directMovieFactory.createMediaSource(item)
                        : televisionSubtitles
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
        return buildMediaItemFor(
                address, options, mediaMime, explicitMediaMime, usingLocalClearKey, null);
    }

    private static MediaItem buildMediaItemFor(
            Uri address,
            org.json.JSONObject itemOptions,
            String resolvedMime,
            boolean isExplicitMime,
            boolean usingLocalClearKey,
            String mediaId)
            throws Exception {
        org.json.JSONObject opts = itemOptions != null ? itemOptions : new org.json.JSONObject();
        MediaItem.Builder item = new MediaItem.Builder().setUri(address);
        if (mediaId != null && !mediaId.isEmpty()) {
            item.setMediaId(mediaId);
        }
        if (resolvedMime != null
                && (isExplicitMime
                        || MimeTypes.APPLICATION_M3U8.equalsIgnoreCase(resolvedMime)
                        || MimeTypes.APPLICATION_MPD.equalsIgnoreCase(resolvedMime)
                        || MimeTypes.APPLICATION_SS.equalsIgnoreCase(resolvedMime))) {
            item.setMimeType(resolvedMime);
        }
        if (opts.optBoolean("live", false)) {
            item.setLiveConfiguration(
                    new MediaItem.LiveConfiguration.Builder()
                            .setTargetOffsetMs(8000)
                            .setMinPlaybackSpeed(0.97f)
                            .setMaxPlaybackSpeed(1.0f)
                            .build());
        }
        java.util.List<MediaItem.SubtitleConfiguration> tracks = new java.util.ArrayList<>();
        org.json.JSONArray subtitles = opts.optJSONArray("subtitles");
        if (subtitles != null) {
            int lastValid = -1;
            for (int i = 0; i < subtitles.length(); i++) {
                org.json.JSONObject sub = subtitles.optJSONObject(i);
                if (sub != null && !sub.optString("url").isEmpty()) lastValid = i;
            }
            for (int i = 0; i < subtitles.length(); i++) {
                org.json.JSONObject sub = subtitles.optJSONObject(i);
                if (sub == null || sub.optString("url").isEmpty()) continue;
                boolean isDefault = sub.optBoolean("preferSelect", false) || i == lastValid;
                tracks.add(
                        new MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.optString("url")))
                                .setMimeType(
                                        MediaOptions.subtitleMime(
                                                sub.optString("url"), sub.optString("mimeType")))
                                .setLabel(sub.optString("name", "外挂字幕"))
                                .setLanguage(sub.optString("language", "zh"))
                                .setSelectionFlags(isDefault ? C.SELECTION_FLAG_DEFAULT : 0)
                                .build());
            }
        }
        item.setSubtitleConfigurations(tracks);
        if (!usingLocalClearKey) {
            org.json.JSONObject drm = opts.optJSONObject("drm");
            String scheme =
                    drm == null
                            ? opts.optString("drmScheme")
                            : drm.optString("scheme", drm.optString("type"));
            String license =
                    drm == null
                            ? opts.optString("drmLicenseUrl")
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

    private void clearQueuedStateOnMain() {
        queuedMediaToken = "";
        queuedUri = null;
        queuedHeaders = Collections.emptyMap();
        queuedOptions = new org.json.JSONObject();
        queuedStartPositionMs = 0;
        queuedPeriodLoadErrors = 0;
    }

    private void dropQueuedNextOnMain(String failedToken) {
        clearQueuedStateOnMain();
        if (!released && exo != null) {
            suppressAutoTransitionCallback = true;
            try {
                while (exo.getMediaItemCount() > 1) {
                    exo.removeMediaItem(1);
                }
            } catch (Throwable ignored) {
            } finally {
                suppressAutoTransitionCallback = false;
            }
        }
        OnQueuedMediaErrorListener listener = queuedMediaErrorListener;
        if (listener != null && failedToken != null && !failedToken.isEmpty()) {
            try {
                listener.onQueuedMediaSourceFailed(failedToken);
            } catch (Throwable ignored) {
            }
        }
    }

    public void clearQueuedNextMediaSource() {
        if (exo == null || released) return;
        onMain(
                () -> {
                    clearQueuedStateOnMain();
                    if (!released && exo != null) {
                        suppressAutoTransitionCallback = true;
                        try {
                            while (exo.getMediaItemCount() > 1) {
                                exo.removeMediaItem(1);
                            }
                        } finally {
                            suppressAutoTransitionCallback = false;
                        }
                    }
                    return null;
                });
    }

    private androidx.media3.datasource.TransferListener createQueuedTransferListener() {
        return new androidx.media3.datasource.TransferListener() {
            @Override
            public void onTransferInitializing(
                    androidx.media3.datasource.DataSource source,
                    androidx.media3.datasource.DataSpec dataSpec,
                    boolean isNetwork) {}

            @Override
            public void onTransferStart(
                    androidx.media3.datasource.DataSource source,
                    androidx.media3.datasource.DataSpec dataSpec,
                    boolean isNetwork) {
                if (isNetwork
                        && contentLengthBytes <= 0L
                        && uri != null
                        && dataSpec != null
                        && uri.equals(dataSpec.uri)) {
                    long totalLen = extractTotalContentLength(source.getResponseHeaders());
                    if (totalLen > 0L) {
                        contentLengthBytes = totalLen;
                    }
                }
            }

            @Override
            public void onBytesTransferred(
                    androidx.media3.datasource.DataSource source,
                    androidx.media3.datasource.DataSpec dataSpec,
                    boolean isNetwork,
                    int bytesTransferred) {
                if (bytesTransferred > 0 && isNetwork && transferCounterInstalled) {
                    transferredBytesTotal.addAndGet(bytesTransferred);
                }
            }

            @Override
            public void onTransferEnd(
                    androidx.media3.datasource.DataSource source,
                    androidx.media3.datasource.DataSpec dataSpec,
                    boolean isNetwork) {}
        };
    }

    private androidx.media3.exoplayer.source.MediaSource buildStandaloneQueuedSource(
            String token,
            Uri targetUri,
            Map<String, String> rawHeaders,
            org.json.JSONObject targetOptions,
            DefaultMediaSourceFactory[] outFactory,
            androidx.media3.datasource.DataSource.Factory[] outSubData,
            androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory[] outDirectFactory,
            String[] outResolvedMime,
            boolean[] outExplicitMime)
            throws Exception {
        Map<String, String> reqHeaders = sanitizeHeadersForAddress(targetUri, rawHeaders);
        String userAgent = defaultUserAgent(context);
        boolean explicitUa = false;
        for (Map.Entry<String, String> header : reqHeaders.entrySet()) {
            if (header.getKey() != null && header.getKey().equalsIgnoreCase("User-Agent")) {
                userAgent = header.getValue();
                explicitUa = true;
            }
        }
        if (!explicitUa && targetUri != null) {
            String cloudUa = TvCloudShareResolver.defaultMediaUaForUrl(targetUri.toString());
            if (!cloudUa.isEmpty()) userAgent = cloudUa;
        }
        OkHttpDataSource.Factory http =
                new OkHttpDataSource.Factory(mediaHttpClient())
                        .setUserAgent(userAgent)
                        .setDefaultRequestProperties(reqHeaders)
                        .setTransferListener(createQueuedTransferListener());
        StartupState startupState = () -> true;
        DefaultDataSource.Factory data =
                new DefaultDataSource.Factory(
                        context, new ChunkedProxyDataSource.Factory(http, startupState));
        androidx.media3.extractor.text.SubtitleParser.Factory subtitleParsers =
                new androidx.media3.extractor.text.DefaultSubtitleParserFactory();
        androidx.media3.extractor.DefaultExtractorsFactory extractors =
                new androidx.media3.extractor.DefaultExtractorsFactory()
                        .setSubtitleParserFactory(subtitleParsers)
                        .setConstantBitrateSeekingEnabled(true)
                        .setTsExtractorTimestampSearchBytes(3600 * 188)
                        .setTsExtractorFlags(
                                androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
                                                .FLAG_ALLOW_NON_IDR_KEYFRAMES
                                        | androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
                                                .FLAG_DETECT_ACCESS_UNITS
                                        | androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
                                                .FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS
                                        | androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
                                                .FLAG_IGNORE_SPLICE_INFO_STREAM);
        androidx.media3.extractor.ExtractorsFactory containers =
                wrapDisguisedMp3Extractors(extractors, subtitleParsers);
        ResilientLoadErrorPolicy loadErrors = new ResilientLoadErrorPolicy(false, startupState);
        DefaultMediaSourceFactory factory =
                new DefaultMediaSourceFactory(data, containers)
                        .setSubtitleParserFactory(subtitleParsers)
                        .setLoadErrorHandlingPolicy(loadErrors);
        if (outFactory != null && outFactory.length > 0) outFactory[0] = factory;
        if (outSubData != null && outSubData.length > 0) outSubData[0] = data;

        String declared = MediaOptions.mime(targetOptions);
        String resolvedMime = declared;
        boolean explicitMime = declared != null && !declared.isEmpty();
        String addrStr = targetUri.toString();
        String fullLower = addrStr.toLowerCase(Locale.ROOT);
        String epName = targetOptions != null ? targetOptions.optString("_episodeName", "") : "";
        String fileName = targetOptions != null ? targetOptions.optString("fileName", "") : "";
        boolean disguised =
                MediaContentProbe.needsSignature(targetUri.getPath(), epName, fileName, declared);
        if (!disguised && targetUri.isHierarchical() && targetUri.getEncodedQuery() != null) {
            disguised =
                    MediaContentProbe.disguisedPath(targetUri.getQueryParameter("filename"))
                            || MediaContentProbe.disguisedPath(
                                    targetUri.getQueryParameter("fileName"))
                            || MediaContentProbe.disguisedPath(targetUri.getQueryParameter("name"));
        }
        if (disguised && !explicitMime) {
            return null;
        }
        if (!explicitMime) {
            String path = targetUri.getPath();
            if (HlsStreamProxy.isHlsPlaylistPath(path)
                    || HlsStreamProxy.looksLikeHls(addrStr, declared)
                    || fullLower.contains(".m3u8")
                    || fullLower.contains("type=m3u8")
                    || fullLower.contains("format=m3u8")
                    || fullLower.contains("/hls/")
                    || Util.inferContentType(targetUri) == C.CONTENT_TYPE_HLS) {
                resolvedMime = MimeTypes.APPLICATION_M3U8;
            } else if (Util.inferContentType(targetUri) == C.CONTENT_TYPE_DASH) {
                resolvedMime = MimeTypes.APPLICATION_MPD;
            }
        }
        if (outResolvedMime != null && outResolvedMime.length > 0)
            outResolvedMime[0] = resolvedMime;
        if (outExplicitMime != null && outExplicitMime.length > 0)
            outExplicitMime[0] = explicitMime;

        MediaItem item =
                buildMediaItemFor(
                        targetUri,
                        targetOptions,
                        resolvedMime,
                        explicitMime,
                        false,
                        QUEUED_MEDIA_ID_PREFIX + token);
        org.json.JSONObject extraObj =
                targetOptions != null ? targetOptions.optJSONObject("extra") : null;
        String extraAudioRaw = extraObj == null ? "" : extraObj.optString("audio", "");
        String extraAudio =
                extraAudioRaw == null || extraAudioRaw.isEmpty()
                        ? ""
                        : LocalProxy.rewrite(extraAudioRaw);
        boolean hasExtraAudio = Cms.isHttp(extraAudio);
        String lineNameForRouting =
                targetOptions != null ? targetOptions.optString("_lineName", "") : "";
        boolean canUseDirectLarge =
                !hasExtraAudio
                        && shouldUseLargeChunkDirectMovie(
                                ijkMode,
                                false,
                                targetUri,
                                resolvedMime,
                                loadControl.canReadLargeChunks(),
                                lineNameForRouting);
        androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory directFactory =
                canUseDirectLarge
                        ? new androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(
                                        data, containers)
                                .setLoadErrorHandlingPolicy(loadErrors)
                                .setContinueLoadingCheckIntervalBytes(2 * 1024 * 1024)
                        : null;
        if (outDirectFactory != null && outDirectFactory.length > 0) {
            outDirectFactory[0] = directFactory;
        }
        boolean useDirectLarge =
                directFactory != null
                        && item.localConfiguration != null
                        && item.localConfiguration.drmConfiguration == null
                        && item.localConfiguration.subtitleConfigurations.isEmpty();
        androidx.media3.exoplayer.source.MediaSource videoSource =
                useDirectLarge
                        ? directFactory.createMediaSource(item)
                        : (televisionSubtitles
                                ? androidx.media3.exoplayer.source.TvSubtitleSource.create(
                                        factory, data, item)
                                : factory.createMediaSource(item));
        if (!hasExtraAudio) {
            return videoSource;
        }
        return new androidx.media3.exoplayer.source.MergingMediaSource(
                true, videoSource, factory.createMediaSource(MediaItem.fromUri(extraAudio)));
    }

    /**
     * Appends the next episode's {@code MediaSource} onto the active Media3 playlist so Media3
     * pre-buffers and primes the decoder boundary before the current episode finishes or hits its
     * Outro Skip marker.
     */
    boolean queueNextMediaSource(
            final String token,
            final Uri nextUri,
            final Map<String, String> nextHeaders,
            final org.json.JSONObject nextOptions,
            final int startPositionMs) {
        if (exo == null
                || released
                || dv5GlToneMap
                || token == null
                || token.isEmpty()
                || nextUri == null) {
            return false;
        }
        if (nextOptions != null
                && (nextOptions.has("embySession")
                        || nextOptions.has("fnosSession")
                        || nextOptions.optJSONObject("drm") != null
                        || !nextOptions.optString("drmScheme", "").isEmpty())) {
            return false;
        }
        return onMain(
                () -> {
                    if (released || exo == null || dv5GlToneMap || exo.getMediaItemCount() < 1) {
                        return false;
                    }
                    if (token.equals(queuedMediaToken) && exo.getMediaItemCount() >= 2) {
                        queuedStartPositionMs = Math.max(0, startPositionMs);
                        return true;
                    }
                    try {
                        androidx.media3.exoplayer.source.MediaSource nextSource =
                                buildStandaloneQueuedSource(
                                        token,
                                        nextUri,
                                        nextHeaders,
                                        nextOptions,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null);
                        if (nextSource == null) {
                            return false;
                        }
                        suppressAutoTransitionCallback = true;
                        try {
                            while (exo.getMediaItemCount() > 1) {
                                exo.removeMediaItem(1);
                            }
                            exo.addMediaSource(nextSource);
                        } finally {
                            suppressAutoTransitionCallback = false;
                        }
                        queuedMediaToken = token;
                        queuedUri = nextUri;
                        queuedHeaders =
                                nextHeaders == null
                                        ? Collections.emptyMap()
                                        : Collections.unmodifiableMap(
                                                new LinkedHashMap<>(nextHeaders));
                        queuedOptions =
                                nextOptions == null
                                        ? new org.json.JSONObject()
                                        : new org.json.JSONObject(nextOptions.toString());
                        queuedStartPositionMs = Math.max(0, startPositionMs);
                        queuedPeriodLoadErrors = 0;
                        AppLog.i(
                                "MoviePlayer",
                                "queue_next_armed route="
                                        + classifyRouteForLog(nextUri)
                                        + " startMs="
                                        + queuedStartPositionMs);
                        return true;
                    } catch (Throwable err) {
                        AppLog.w("MoviePlayer", "queueNextMediaSource failed", err);
                        clearQueuedStateOnMain();
                        return false;
                    }
                });
    }

    private void promoteQueuedStateOnMain() {
        RequestScope prev = probeScope;
        if (prev != null) prev.cancel();
        probeScope = null;
        preparation++;
        uri = queuedUri;
        headers = queuedHeaders;
        options = queuedOptions;
        try {
            DefaultMediaSourceFactory[] fHolder = new DefaultMediaSourceFactory[1];
            androidx.media3.datasource.DataSource.Factory[] sHolder =
                    new androidx.media3.datasource.DataSource.Factory[1];
            androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory[] dHolder =
                    new androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory[1];
            String[] mHolder = new String[1];
            boolean[] expHolder = new boolean[1];
            if (uri != null) {
                buildStandaloneQueuedSource(
                        "active", uri, headers, options, fHolder, sHolder, dHolder, mHolder,
                        expHolder);
                if (fHolder[0] != null) mediaSourceFactory = fHolder[0];
                if (sHolder[0] != null) subtitleDataSourceFactory = sHolder[0];
                directMovieFactory = dHolder[0];
                mediaMime = mHolder[0];
                explicitMediaMime = expHolder[0];
            }
        } catch (Throwable ignored) {
        }
        try {
            exo.setTrackSelectionParameters(
                    exo.getTrackSelectionParameters()
                            .buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .build());
        } catch (Throwable ignored) {
        }
        ambiguousMediaName = false;
        String addrStr = uri != null ? uri.toString() : "";
        boolean inProcProxy = ProxyAddress.isInProcessMediaProxy(addrStr);
        transferredBytesTotal.set(0L);
        lastRateBytesSample = 0L;
        lastRateTimeMs = 0L;
        lastMeasuredBytesPerSec = -1L;
        trackUpstreamProxyBytes = inProcProxy;
        upstreamProxyBaselineBytes = inProcProxy ? MediaDiskCache.totalUpstreamNetworkBytes() : 0L;
        transferCounterInstalled = !inProcProxy && !NetworkSpeedMonitor.isLocalMediaUrl(addrStr);
        contentLengthBytes = uri != null ? resolveLocalContentLength(uri) : -1L;
        selectedSourceVideoFormat = null;
        firstFrameMs = 0L;
        clearQueuedStateOnMain();
        maxKnownDurationMs = 0;
        lastError = "";
        lastErrorCode = 0;
        lastErrorTrack = C.TRACK_TYPE_UNKNOWN;
        lastHttpStatus = 0;
        lastTlsError = false;
        lastStuckPlayer = false;
        hlsFallbackAttempted = false;
        unsupportedVideo = false;
        unsupportedDvProfile5 = false;
        dolbyVisionTrackDetected = false;
        resetSeekClockState();
        exoPendingSeekGen = 0L;
        exoSeekDiscontinuitySeen = false;
        lastRequestedSeekTargetMs = -1;
        zeroSnapbackRecoveryAttempted = false;
    }

    /**
     * Immediately transitions the live {@code ExoPlayer} and attached {@code SurfaceView} to the
     * pre-queued next episode at {@code overrideStartPositionMs} (e.g. when Outro Skip fires,
     * jumping straight past both current Outro and next episode's Intro in one atomic step).
     *
     * @return the actual applied start position in ms ({@code >= 0}) on success, or {@code -1} if
     *     the queued item was not ready or transition failed.
     */
    int advanceToQueuedMediaSource(final String expectedToken, final int overrideStartPositionMs) {
        if (exo == null
                || released
                || dv5GlToneMap
                || expectedToken == null
                || expectedToken.isEmpty()) {
            return -1;
        }
        return onMain(
                () -> {
                    if (released
                            || exo == null
                            || !expectedToken.equals(queuedMediaToken)
                            || exo.getMediaItemCount() < 2) {
                        return -1;
                    }
                    int targetStart =
                            overrideStartPositionMs >= 0
                                    ? overrideStartPositionMs
                                    : Math.max(0, queuedStartPositionMs);
                    if (targetStart > 0) {
                        long windowDurMs = C.TIME_UNSET;
                        try {
                            androidx.media3.common.Timeline tl = exo.getCurrentTimeline();
                            if (tl != null && tl.getWindowCount() > 1) {
                                androidx.media3.common.Timeline.Window win =
                                        new androidx.media3.common.Timeline.Window();
                                windowDurMs = tl.getWindow(1, win).getDurationMs();
                            }
                        } catch (Throwable ignored) {
                        }
                        if (windowDurMs == C.TIME_UNSET
                                || windowDurMs <= 0L
                                || targetStart >= windowDurMs - 1500L) {
                            // Duration unknown or shorter than targetStart: open at 0 and let
                            // PlaybackControls defer intro-skip safely once duration resolves.
                            targetStart = 0;
                        }
                    }
                    suppressAutoTransitionCallback = true;
                    try {
                        promoteQueuedStateOnMain();
                        exo.seekTo(1, Math.max(0, targetStart));
                        if (exo.getMediaItemCount() > 1) {
                            exo.removeMediaItem(0);
                        }
                        exo.setPlayWhenReady(true);
                        readySent = true;
                        return targetStart;
                    } catch (Throwable err) {
                        AppLog.w("MoviePlayer", "advanceToQueuedMediaSource failed", err);
                        return -1;
                    } finally {
                        suppressAutoTransitionCallback = false;
                    }
                });
    }

    public void addExternalSubtitle(Uri subtitle, String name, String mime) {
        onMain(
                () -> {
                    check();
                    if (mediaSourceFactory == null) throw new IllegalStateException("请等待视频开始播放");
                    org.json.JSONArray existing = options.optJSONArray("subtitles");
                    org.json.JSONArray nextTracks = new org.json.JSONArray();
                    String targetUrl = subtitle.toString();
                    if (existing != null) {
                        for (int i = 0; i < existing.length(); i++) {
                            org.json.JSONObject prev = existing.optJSONObject(i);
                            if (prev == null || targetUrl.equals(prev.optString("url"))) continue;
                            prev.put("preferSelect", false);
                            nextTracks.put(prev);
                        }
                    }
                    nextTracks.put(
                            new org.json.JSONObject()
                                    .put("url", targetUrl)
                                    .put("name", name)
                                    .put("mimeType", mime)
                                    .put("preferSelect", true));
                    options.put("subtitles", nextTracks);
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
                    return null;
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
        final float clamped = Math.max(0.25f, Math.min(4.0f, speed));
        onMain(
                () -> {
                    check();
                    if (Math.abs(clamped - 1.0f) > 0.01f) {
                        androidx.media3.common.TrackSelectionParameters curParams =
                                exo.getTrackSelectionParameters();
                        if (curParams
                                        instanceof
                                        androidx.media3.exoplayer.trackselection
                                                .DefaultTrackSelector.Parameters
                                && ((androidx.media3.exoplayer.trackselection.DefaultTrackSelector
                                                        .Parameters)
                                                curParams)
                                        .tunnelingEnabled) {
                            exo.setTrackSelectionParameters(
                                    ((androidx.media3.exoplayer.trackselection.DefaultTrackSelector
                                                            .Parameters)
                                                    curParams)
                                            .buildUpon()
                                            .setTunnelingEnabled(false)
                                            .build());
                        }
                    }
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

    private static String readableLanguage(String lang) {
        if (lang == null) return "";
        String l = lang.trim().toLowerCase(Locale.ROOT);
        if (l.isEmpty() || "und".equals(l) || "unknown".equals(l)) return "";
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
        if (l.equals("th") || l.equals("tha")) return "泰语";
        if (l.equals("vi") || l.equals("vie")) return "越南语";
        return lang.trim();
    }

    public java.util.List<String> trackLabels(int type) {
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
                                    } else if (f.channelCount > 0) {
                                        label += " · " + f.channelCount + " 声道";
                                    }
                                    out.add((group.isTrackSelected(i) ? "✓ " : "") + label);
                                }
                    return out;
                });
    }

    public void selectTrack(int type, int index) {
        onMain(
                () -> {
                    check();
                    androidx.media3.common.TrackSelectionParameters.Builder p =
                            exo.getTrackSelectionParameters()
                                    .buildUpon()
                                    .clearOverridesOfType(type)
                                    .setTrackTypeDisabled(type, index == -2);
                    if (type == C.TRACK_TYPE_VIDEO) {
                        if (index == TRACK_ADAPTIVE_ABR) {
                            adaptiveVideoBitrateMode = true;
                            manualVideoTrackOverride = false;
                            p.setForceHighestSupportedBitrate(false);
                        } else if (index == TRACK_AUTO_HIGHEST) {
                            boolean liveStream =
                                    options != null && options.optBoolean("live", false);
                            boolean forceHighest =
                                    shouldForceHighestSupportedBitrate(
                                            liveStream,
                                            options == null
                                                    || options.optBoolean(
                                                            "livePreferHighQuality", true),
                                            options == null
                                                    || options.optBoolean(
                                                            "vodPreferHighQuality", true));
                            adaptiveVideoBitrateMode = !forceHighest;
                            manualVideoTrackOverride = false;
                            p.setForceHighestSupportedBitrate(forceHighest);
                        } else {
                            adaptiveVideoBitrateMode = false;
                            manualVideoTrackOverride = true;
                            p.setForceHighestSupportedBitrate(false);
                        }
                    }
                    if (index >= 0) {
                        int count = 0;
                        for (androidx.media3.common.Tracks.Group group :
                                exo.getCurrentTracks().getGroups())
                            if (group.getType() == type)
                                for (int i = 0; i < group.length; i++)
                                    if (group.isTrackSupported(i) && count++ == index)
                                        p.addOverride(
                                                new androidx.media3.common.TrackSelectionOverride(
                                                        group.getMediaTrackGroup(), i));
                    }
                    exo.setTrackSelectionParameters(p.build());
                    return null;
                });
    }

    public void release() {
        RequestScope activeScope = probeScope;
        if (activeScope != null) activeScope.cancel();
        onMain(
                () -> {
                    if (!released) {
                        released = true;
                        main.removeCallbacks(checkDecoderStartup);
                        main.removeCallbacks(restoreExactSeekParameters);
                        main.removeCallbacks(flushCoalescedSeekTask);
                        main.removeCallbacks(clearSeekBreadcrumbTask);
                        coalescedSeekTargetMs = -1;
                        CrashReportStore.clearPreApi30BreadcrumbSyncIfSamePid(context);
                        preparation++;
                        RequestScope current = probeScope;
                        if (current != null) current.cancel();
                        if (exo != null) exo.release();
                        releaseDv5GlBridge();
                    }
                    return null;
                });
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

    /**
     * Resolves the effective Media3 decoder mode. In compat/IJK mode ({@code engine=2}) with Auto
     * decoder ({@code 0}), keeps hardware-first {@code 0} ({@code EXTENSION_RENDERER_MODE_ON}) on
     * {@code <=192MB} / low-RAM TVs so opening playback does not force {@code
     * EXTENSION_RENDERER_MODE_PREFER} and eagerly load FFmpeg/software decoders ahead of platform
     * hardware codecs (Issue #356).
     */
    static int resolveEffectiveDecoderMode(
            int requestedDecoder,
            int userDecoder,
            boolean ijkMode,
            int memoryClassMb,
            boolean lowRamDevice) {
        if (requestedDecoder >= 0) return requestedDecoder;
        if (ijkMode && userDecoder == 0) {
            if (lowRamDevice || (memoryClassMb > 0 && memoryClassMb <= 192)) {
                return 0;
            }
            return 3;
        }
        return userDecoder;
    }

    /**
     * Scales Media3 buffer ceilings to device heap limits so 1GB-RAM Android 6.0.1 TVs (e.g., MiTV
     * OS 1.3.130 with 96–128MB heap) and 2GB TV boxes streaming multi-GB 4K MKVs never OOM from
     * unbounded time-prioritized allocations.
     */
    static LoadControlProfile resolveLoadControlProfile(
            int memoryClassMb, boolean lowRamDevice, int userBufferSeconds, boolean ijkMode) {
        int userBufferMs = Math.max(15, Math.min(50, userBufferSeconds)) * 1000;
        int startBufferMs = ijkMode ? 250 : 300;
        int rebufferMs = ijkMode ? 800 : 1000;
        if (lowRamDevice || (memoryClassMb > 0 && memoryClassMb <= 128)) {
            int maxBuf = Math.max(10000, Math.min(userBufferMs, 16000));
            return new LoadControlProfile(
                    6000, maxBuf, startBufferMs, rebufferMs, 16 * 1024 * 1024, false);
        }
        if (memoryClassMb > 0 && memoryClassMb <= 192) {
            int maxBuf = Math.max(12000, Math.min(userBufferMs, 20000));
            return new LoadControlProfile(
                    Math.min(8000, maxBuf),
                    maxBuf,
                    startBufferMs,
                    rebufferMs,
                    24 * 1024 * 1024,
                    false);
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
                if (code == 400
                        || code == 401
                        || code == 403
                        || code == 404
                        || code == 410
                        || code == 412) {
                    return C.TIME_UNSET;
                }
            }
            if (!isStarted()) {
                if (isSocketTimeout(ex) || loadErrorInfo.errorCount > 1) {
                    return C.TIME_UNSET;
                }
                return 400L;
            }
            if (loadErrorInfo.errorCount > super.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA)) {
                return C.TIME_UNSET;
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
                return new ChunkedProxyDataSource(innerFactory, startupState);
            }
        }

        private final androidx.media3.datasource.DataSource.Factory innerFactory;
        private final androidx.media3.datasource.DataSource inner;
        private final java.util.List<androidx.media3.datasource.TransferListener> listeners =
                new java.util.ArrayList<>();
        private QuarkRangeReadAhead readAhead;
        private java.io.ByteArrayInputStream bufferedSlice;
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

        ChunkedProxyDataSource(
                androidx.media3.datasource.DataSource.Factory innerFactory,
                StartupState startupState) {
            this.innerFactory = innerFactory;
            this.inner = innerFactory.createDataSource();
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
            try {
                Thread.sleep(CHUNK_RETRY_BACKOFF_MS[idx]);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("Interrupted during chunk retry");
            }
        }

        @Override
        public void addTransferListener(androidx.media3.datasource.TransferListener listener) {
            if (!listeners.contains(listener)) listeners.add(listener);
            inner.addTransferListener(listener);
        }

        @Override
        public long open(androidx.media3.datasource.DataSpec spec) throws java.io.IOException {
            stopReadAhead();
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
                        if (QuarkRangeReadAhead.applies(spec, cr)) {
                            readAhead =
                                    QuarkRangeReadAhead.forProxy(
                                            innerFactory,
                                            spec,
                                            cr,
                                            listeners,
                                            QuarkRangeReadAhead.etag(lastHeaders));
                        }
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
                    int n =
                            bufferedSlice != null
                                    ? bufferedSlice.read(buffer, offset, toRead)
                                    : inner.read(buffer, offset, toRead);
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
            stopReadAhead();
            chunkMode = false;
            chunkRemaining = 0L;
            consecutiveReadRecoveries = 0;
            closeInner();
        }

        private void stopReadAhead() {
            if (readAhead != null) readAhead.close();
            readAhead = null;
            bufferedSlice = null;
        }

        private boolean openNextChunk() throws java.io.IOException {
            if (readAhead != null) {
                closeInnerQuietly();
                byte[] bytes = readAhead.take(currentPos);
                if (bytes != null) {
                    bufferedSlice = new java.io.ByteArrayInputStream(bytes);
                    chunkRemaining = bytes.length;
                    return true;
                }
                stopReadAhead();
            }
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

        static long[] parseResponseContentRange(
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
