package com.pilipala.marcomovie;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

import androidx.media3.common.C;

import dev.jdtech.mpv.MPVLib;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Optional native libmpv playback engine for high-bitrate 4K/HDR, libplacebo tone-mapping, libass
 * styled subtitles, and Anime4K GLSL super-resolution shaders.
 */
public final class MpvPlayer extends MoviePlayer {
    static final String ANIME4K_ASSET = "shaders/Anime4K_Upscale_CNN_x2_S.glsl";
    static final String DOVI_P5_SHADER_ASSET = "shaders/DolbyVision_P5_IPT.glsl";
    static final String DOVI_P5_FORCE_IPT_SHADER_ASSET = "shaders/DolbyVision_P5_ForceIPT.glsl";
    static final String DOVI_P5_FORCE_IPT_SDR_SHADER_ASSET =
            "shaders/DolbyVision_P5_ForceIPT_SDR.glsl";
    static final String SDR_TO_HDR_SHADER_ASSET = "shaders/SDR_to_HDR.glsl";
    private static final String DOVI_P5_SHADER_CACHE_NAME = "DolbyVision_P5_IPT_v3.glsl";
    private static final String DOVI_P5_FORCE_IPT_SHADER_CACHE_NAME =
            "DolbyVision_P5_ForceIPT_v2.glsl";
    private static final String DOVI_P5_FORCE_IPT_SDR_SHADER_CACHE_NAME =
            "DolbyVision_P5_ForceIPT_SDR_v1.glsl";
    private static final String SDR_TO_HDR_SHADER_CACHE_NAME = "SDR_to_HDR_v1.glsl";
    private static final Map<String, Boolean> VIDEO_FORCE_DOVI_TRANSCODE_FIX =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, Boolean>(32, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                            return size() > 64;
                        }
                    });

    static boolean isVideoForceDoviTranscodeFix(String siteKey, String videoKey) {
        if (videoKey == null || videoKey.trim().isEmpty()) return false;
        String k = (siteKey == null ? "" : siteKey.trim()) + "|" + videoKey.trim();
        return Boolean.TRUE.equals(VIDEO_FORCE_DOVI_TRANSCODE_FIX.get(k));
    }

    static void setVideoForceDoviTranscodeFix(String siteKey, String videoKey, boolean force) {
        if (videoKey == null || videoKey.trim().isEmpty()) return;
        String k = (siteKey == null ? "" : siteKey.trim()) + "|" + videoKey.trim();
        if (force) {
            VIDEO_FORCE_DOVI_TRANSCODE_FIX.put(k, Boolean.TRUE);
        } else {
            VIDEO_FORCE_DOVI_TRANSCODE_FIX.remove(k);
        }
    }
    static final int DOVI_SHADER_NONE = 0;
    static final int DOVI_SHADER_PASSTHROUGH_GUARD = 1;
    static final int DOVI_SHADER_FORCE_IPT = 2;
    static final int ERROR_WHAT_VIDEO_FREEZE = -2;
    static final int ERROR_WHAT_FD_LEAK = -3;

    private static volatile Boolean available;
    private static MpvPlayer activeInstance;
    private static final Object MPV_NATIVE_LOCK = new Object();
    private static final java.util.concurrent.ExecutorService MPV_TEARDOWN_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(
                    r -> {
                        Thread t = new Thread(r, "mpv-async-teardown");
                        t.setDaemon(true);
                        return t;
                    });

    public static boolean isAvailable() {
        Boolean cached = available;
        if (cached != null) return cached;
        synchronized (MpvPlayer.class) {
            if (available == null) {
                try {
                    Class.forName("dev.jdtech.mpv.MPVLib");
                    available = Boolean.TRUE;
                } catch (Throwable error) {
                    available = Boolean.FALSE;
                }
            }
            return available;
        }
    }

    static Set<String> loadUnsafeCodecs(String csv) {
        Set<String> out = new LinkedHashSet<>();
        if (csv == null || csv.trim().isEmpty()) return out;
        for (String part : csv.split(",")) {
            String clean = part.trim().toLowerCase(Locale.ROOT);
            if (!clean.isEmpty()) out.add(clean);
        }
        return out;
    }

    static String addUnsafeCodec(String csv, String codec) {
        Set<String> set = loadUnsafeCodecs(csv);
        if (codec != null && !codec.trim().isEmpty()) {
            set.add(codec.trim().toLowerCase(Locale.ROOT));
        }
        StringBuilder sb = new StringBuilder();
        for (String item : set) {
            if (sb.length() > 0) sb.append(',');
            sb.append(item);
        }
        return sb.toString();
    }

    static String resolveHdrComputePeak(boolean is64Bit) {
        return "no";
    }

    /**
     * Shipped Android {@code libmpv.so} uses {@code gpu-context=android} + {@code opengl-es=yes}
     * without {@code EGL_EXT_gl_colorspace_bt2020_pq}, so the EGL swapchain is always SDR sRGB.
     */
    static boolean supportsAndroidEglHdrPassthrough() {
        return false;
    }

    static boolean isLocalMediaUri(Uri mediaUri) {
        return isLocalMediaUri(mediaUri == null ? "" : mediaUri.toString());
    }

    static boolean isLocalMediaUri(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        String s = rawUrl.trim();
        if (s.startsWith("/")) return true;
        String lower = s.toLowerCase(Locale.ROOT);
        return lower.startsWith("file://") || lower.startsWith("content://");
    }

    /**
     * Unwraps percent-encoded {@code file://} URIs (e.g. downloaded Chinese filenames and offline
     * {@code .hls/master.m3u8} bundles) into raw decoded filesystem paths before passing them to
     * {@code libmpv loadfile}. FFmpeg's {@code hls}/{@code file} protocol does not percent-decode
     * {@code file://} paths when resolving relative playlists/segments, whereas decoded absolute
     * paths work reliably across both {@code stream_file} and {@code libavformat/hls.c}.
     */
    static String resolveMpvLoadTarget(Uri mediaUri) {
        if (mediaUri == null) return "";
        if ("file".equalsIgnoreCase(mediaUri.getScheme())) {
            String path = mediaUri.getPath();
            if (path != null && !path.isEmpty()) {
                return path;
            }
        }
        return resolveMpvLoadTarget(mediaUri.toString());
    }

    static String resolveMpvLoadTarget(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return "";
        String s = rawUrl.trim();
        if (!s.regionMatches(true, 0, "file:", 0, 5)) {
            return s;
        }
        String rest = s.regionMatches(true, 0, "file://", 0, 7) ? s.substring(7) : s.substring(5);
        int q = rest.indexOf('?');
        if (q >= 0) rest = rest.substring(0, q);
        int hash = rest.indexOf('#');
        if (hash >= 0) rest = rest.substring(0, hash);
        if (rest.startsWith("localhost/")) {
            rest = rest.substring("localhost".length());
        }
        String decoded = decodePercentPathUtf8(rest);
        if (!decoded.startsWith("/") && !decoded.isEmpty()) {
            decoded = "/" + decoded;
        }
        return decoded.isEmpty() ? s : decoded;
    }

    private static String decodePercentPathUtf8(String input) {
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

    /**
     * Local cached files keep libmpv's async demuxer thread enabled ({@code cache=yes}) with a
     * compact bounded buffer so Android FUSE storage reads &amp; HLS segment switches never block
     * presentation, while disabling {@code cache-pause} so local playback never falsely stalls.
     */
    static boolean shouldDisableMpvCachePause(String rawUrl) {
        return isLocalMediaUri(rawUrl);
    }

    static int resolveLocalDemuxerBufferBytes(boolean is64Bit) {
        return is64Bit ? 64 * 1024 * 1024 : 8 * 1024 * 1024;
    }

    static int resolveLocalDemuxerBackBytes(boolean is64Bit) {
        return is64Bit ? 24 * 1024 * 1024 : 2 * 1024 * 1024;
    }

    static int resolveLocalDemuxerReadaheadSecs(boolean is64Bit) {
        return is64Bit ? 20 : 8;
    }

    static String resolveLavfDemuxerOptions(Uri mediaUri) {
        return resolveLavfDemuxerOptions(mediaUri == null ? "" : mediaUri.toString());
    }

    static String resolveLavfDemuxerOptions(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return "";
        String clean = rawUrl.trim();
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        int hash = clean.indexOf('#');
        if (hash >= 0) clean = clean.substring(0, hash);
        String lower = clean.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".iso")) {
            // Defense-in-depth for raw .iso fallback (when BlurayIsoProxy cannot mount a
            // UDF/ISO9660
            // volume): prevent FFmpeg's mpegts demuxer from seeking to EOF and entering an infinite
            // max-resync backtrack loop over non-TS trailing metadata on cloud/local proxies.
            return "skip_estimate_duration_from_pts=1";
        }
        String rawTrimmed = rawUrl.trim();
        if ((rawTrimmed.regionMatches(true, 0, "http://", 0, 7)
                        || rawTrimmed.regionMatches(true, 0, "https://", 0, 8))
                && (lower.endsWith(".m3u8")
                        || lower.endsWith(".m3u")
                        || HlsStreamProxy.isLocalHlsProxyUrl(rawTrimmed)
                        || HlsStreamProxy.looksLikeHls(rawTrimmed, ""))) {
            // Only pass allowed_extensions=ALL to HTTP(S) HLS playlists: in libmpv demux_lavf.c,
            // allowed_extensions is an hls-only AVOption, and any unread AVDictionary entry on
            // non-HLS streams (/kcache/, /proxy, MP4, MKV, fMP4) aborts avformat_open_input.
            return "allowed_extensions=ALL";
        }
        if (isLocalMediaUri(rawUrl)
                && (lower.endsWith(".m3u8")
                        || lower.endsWith(".m3u")
                        || lower.endsWith(".ts")
                        || lower.endsWith(".m2ts"))) {
            // Preserve valid DTS for H.264/HEVC B-frame reordering while regenerating missing PES
            // PTS across concatenated HLS/TS segment boundaries and discarding corrupt TS packets.
            return "fflags=+genpts+discardcorrupt";
        }
        return "";
    }

    static String resolveTargetColorspaceHint(boolean eglHdrPassthrough) {
        return eglHdrPassthrough ? "yes" : "no";
    }

    static final int INTERPOLATION_OFF = 0;
    static final int INTERPOLATION_NATURAL_60 = 1;
    static final int INTERPOLATION_SMOOTH_60 = 2;

    /**
     * Resolves the libmpv temporal interpolation kernel ({@code tscale}) for on-demand 24/25/30fps
     * -&gt; 60fps frame interpolation:
     *
     * <ul>
     *   <li>{@code 0}: disabled ({@code ""}) — default zero extra GPU/battery load.
     *   <li>{@code 1}: {@code oversample} — crisp cadence smoothing without soap-opera artifacts.
     *   <li>{@code 2}: {@code mitchell} — continuous temporal motion blending for maximum fluidity.
     * </ul>
     */
    static String resolveInterpolationTscale(int mode) {
        int clamped = Prefs.clampMotionInterpolationMode(mode);
        if (clamped == INTERPOLATION_SMOOTH_60) return "catmull_rom";
        if (clamped == INTERPOLATION_NATURAL_60) return "linear";
        return "";
    }

    /**
     * Determines whether GPU temporal frame interpolation should be actively engaged right now.
     * Automatically suspends interpolation during high-speed scrubbing (&gt; {@code 1.35x}) or when
     * the source stream is already high-frame-rate (&gt;= {@code 54fps}) to save mobile GPU power.
     */
    static boolean shouldActivateTemporalInterpolation(
            int mode, float playbackSpeed, double sourceFps) {
        if (Prefs.clampMotionInterpolationMode(mode) <= INTERPOLATION_OFF) return false;
        if (playbackSpeed > 1.35f) return false;
        if (sourceFps >= 54.0) return false;
        return true;
    }

    /**
     * Full runtime guard deciding whether {@code video-sync=display-resample} + {@code
     * interpolation=yes} may be engaged right now. Requires a valid attached Surface that has
     * already presented its first real video frame, a non-zero-copy decode pipeline ({@code
     * mediacodec-copy} or software {@code no}), and an untripped anomaly circuit breaker.
     */
    static boolean shouldActivateTemporalInterpolation(
            int mode,
            float playbackSpeed,
            double sourceFps,
            boolean surfaceFirstFrameReady,
            boolean circuitBroken,
            boolean zeroCopyMediaCodecActive) {
        if (circuitBroken || !surfaceFirstFrameReady || zeroCopyMediaCodecActive) return false;
        return shouldActivateTemporalInterpolation(mode, playbackSpeed, sourceFps);
    }

    /**
     * Normalizes Android display refresh rate (60 / 90 / 120 / 144Hz, etc.) for libmpv {@code
     * display-fps-override}. Never hardcodes 60Hz on 90/120Hz panels (which causes 1.5x–2x clock
     * fast-forward under {@code video-sync=display-resample}).
     */
    static double resolveTargetDisplayRefreshHz(float reportedRefreshHz) {
        if (!Float.isNaN(reportedRefreshHz)
                && !Float.isInfinite(reportedRefreshHz)
                && reportedRefreshHz >= 24f
                && reportedRefreshHz <= 240f) {
            return Math.round(reportedRefreshHz * 100.0) / 100.0;
        }
        return 60.0;
    }

    /**
     * Returns {@code true} when {@code hwdec} is zero-copy {@code mediacodec} (single-slot {@code
     * GL_TEXTURE_EXTERNAL_OES} surface texture), which cannot hold the multi-frame GPU texture ring
     * required by libmpv temporal interpolation.
     */
    static boolean isZeroCopyMediaCodecHwdec(String hwdec) {
        if (hwdec == null) return false;
        String lower = hwdec.trim().toLowerCase(Locale.ROOT);
        return "mediacodec".equals(lower) || lower.startsWith("mediacodec,");
    }

    /**
     * Pure-JVM health monitor &amp; circuit breaker for libmpv {@code video-sync=display-resample}
     * temporal interpolation. Detects runaway fast-forward clock drift (e.g. LTPO / OEM VSync
     * mismatch), severe A/V desync, and spurious rapid {@code eof-reached} false completions so the
     * player cleanly falls back to {@code video-sync=audio} without skipping to the next episode.
     */
    static final class InterpolationHealthGuard {
        private static final long MIN_SAMPLE_WINDOW_MS = 450L;
        private static final long MAX_SAMPLE_WINDOW_MS = 6_000L;
        private static final long SEEK_GRACE_MS = 1_800L;
        private static final long RECENT_ACTIVE_GRACE_MS = 3_000L;

        private long lastSampleWallMs = -1L;
        private double lastSamplePosSec = -1.0;
        private long playbackActiveSinceMs = -1L;
        private double playbackStartPosSec = 0.0;
        private double lastHealthyPosSec = 0.0;
        private long lastSeekWallMs = -1L;
        private long lastActiveWallMs = -1L;
        private boolean currentlyActive = false;
        private int fastForwardStrikes = 0;
        private int avsyncStrikes = 0;
        private boolean circuitBroken = false;
        private String tripReason = "";

        void resetForNewLoad(long nowMs, double initialPosSec) {
            lastSampleWallMs = -1L;
            lastSamplePosSec = -1.0;
            playbackActiveSinceMs = nowMs;
            playbackStartPosSec = Math.max(0.0, initialPosSec);
            lastHealthyPosSec = playbackStartPosSec;
            lastSeekWallMs = -1L;
            lastActiveWallMs = -1L;
            currentlyActive = false;
            fastForwardStrikes = 0;
            avsyncStrikes = 0;
            circuitBroken = false;
            tripReason = "";
        }

        void resetClockWindow(long nowMs, double currentPosSec) {
            lastSampleWallMs = nowMs;
            lastSamplePosSec = Math.max(0.0, currentPosSec);
            fastForwardStrikes = 0;
            avsyncStrikes = 0;
        }

        void markSeek(long nowMs, double targetPosSec) {
            lastSeekWallMs = nowMs;
            double safe = Math.max(0.0, targetPosSec);
            lastHealthyPosSec = safe;
            playbackActiveSinceMs = nowMs;
            playbackStartPosSec = safe;
            lastSampleWallMs = nowMs;
            lastSamplePosSec = safe;
            fastForwardStrikes = 0;
            avsyncStrikes = 0;
        }

        void markInterpolationState(boolean active, long nowMs, double currentPosSec) {
            currentlyActive = active;
            if (active) {
                lastActiveWallMs = nowMs;
                if (playbackActiveSinceMs < 0L) {
                    playbackActiveSinceMs = nowMs;
                    playbackStartPosSec = Math.max(0.0, currentPosSec);
                }
                if (currentPosSec >= 0.0) {
                    lastHealthyPosSec = currentPosSec;
                }
                resetClockWindow(nowMs, Math.max(0.0, currentPosSec));
            } else if (lastActiveWallMs > 0L) {
                lastActiveWallMs = nowMs;
            }
        }

        boolean isActiveOrRecentlyActive(long nowMs) {
            if (currentlyActive) return true;
            return lastActiveWallMs > 0L
                    && nowMs >= lastActiveWallMs
                    && (nowMs - lastActiveWallMs) <= RECENT_ACTIVE_GRACE_MS;
        }

        boolean isCircuitBroken() {
            return circuitBroken;
        }

        String getTripReason() {
            return tripReason;
        }

        void trip(String reason) {
            circuitBroken = true;
            currentlyActive = false;
            tripReason = reason == null ? "INTERPOLATION_ANOMALY" : reason;
            fastForwardStrikes = 0;
            avsyncStrikes = 0;
        }

        double getSafeFallbackPositionSec(double observedPosSec, double durationSec) {
            double candidate = lastHealthyPosSec > 0.0 ? lastHealthyPosSec : observedPosSec;
            if (Double.isNaN(candidate) || candidate < 0.0) candidate = 0.0;
            if (durationSec > 4.0 && candidate >= durationSec - 2.0) {
                candidate = Math.max(0.0, Math.min(lastHealthyPosSec, durationSec - 5.0));
            }
            return Math.max(0.0, candidate);
        }

        boolean evaluateTick(
                long nowMs,
                boolean interpolationActive,
                boolean playing,
                boolean pausedForCache,
                double posSec,
                double durationSec,
                float playbackSpeed,
                double avsyncSec) {
            if (circuitBroken) return false;
            if (!interpolationActive || !playing || pausedForCache || posSec < 0.0) {
                if (posSec >= 0.0 && !pausedForCache && !interpolationActive) {
                    lastHealthyPosSec = posSec;
                }
                lastSampleWallMs = -1L;
                lastSamplePosSec = -1.0;
                fastForwardStrikes = 0;
                avsyncStrikes = 0;
                return false;
            }
            lastActiveWallMs = nowMs;
            if (playbackActiveSinceMs < 0L) {
                playbackActiveSinceMs = nowMs;
                playbackStartPosSec = posSec;
            }
            if (lastSeekWallMs > 0L
                    && nowMs >= lastSeekWallMs
                    && (nowMs - lastSeekWallMs) < SEEK_GRACE_MS) {
                lastSampleWallMs = nowMs;
                lastSamplePosSec = posSec;
                lastHealthyPosSec = posSec;
                fastForwardStrikes = 0;
                avsyncStrikes = 0;
                return false;
            }
            if (lastSampleWallMs < 0L || lastSamplePosSec < 0.0) {
                lastSampleWallMs = nowMs;
                lastSamplePosSec = posSec;
                lastHealthyPosSec = posSec;
                return false;
            }
            long wallDeltaMs = nowMs - lastSampleWallMs;
            if (wallDeltaMs < MIN_SAMPLE_WINDOW_MS) {
                return false;
            }
            if (wallDeltaMs > MAX_SAMPLE_WINDOW_MS) {
                lastSampleWallMs = nowMs;
                lastSamplePosSec = posSec;
                fastForwardStrikes = 0;
                avsyncStrikes = 0;
                return false;
            }
            double safeSpeed =
                    (!Float.isNaN(playbackSpeed) && playbackSpeed > 0.2f) ? playbackSpeed : 1.0;
            double expectedDelta = (wallDeltaMs / 1000.0) * safeSpeed;
            double actualDelta = posSec - lastSamplePosSec;
            lastSampleWallMs = nowMs;
            lastSamplePosSec = posSec;

            if (actualDelta >= Math.max(expectedDelta * 2.2 + 1.0, 2.6)) {
                trip("RUNAWAY_FAST_FORWARD");
                return true;
            }
            if (actualDelta > Math.max(expectedDelta * 1.38 + 0.35, expectedDelta + 0.55)) {
                fastForwardStrikes++;
                if (fastForwardStrikes >= 2) {
                    trip("SUSTAINED_FAST_FORWARD");
                    return true;
                }
            } else {
                fastForwardStrikes = 0;
                if (actualDelta >= 0.0 && actualDelta <= expectedDelta * 1.35 + 0.45) {
                    lastHealthyPosSec = posSec;
                }
            }

            if (!Double.isNaN(avsyncSec) && Math.abs(avsyncSec) >= 0.85) {
                avsyncStrikes++;
                if (avsyncStrikes >= 2) {
                    trip("AVSYNC_DRIFT");
                    return true;
                }
            } else {
                avsyncStrikes = 0;
            }
            return false;
        }

        boolean shouldInterceptSpuriousEof(
                long nowMs,
                boolean interpolationActive,
                double currentPosSec,
                double durationSec,
                float playbackSpeed) {
            if (!interpolationActive && !isActiveOrRecentlyActive(nowMs)) {
                return false;
            }
            if (durationSec <= 0.0 || durationSec < 15.0) {
                return false;
            }
            boolean recentSeekNearTail =
                    lastSeekWallMs > 0L
                            && nowMs >= lastSeekWallMs
                            && (nowMs - lastSeekWallMs) <= 4_500L
                            && lastHealthyPosSec >= durationSec - 15.0;
            if (recentSeekNearTail) {
                return false;
            }
            if (currentPosSec >= 0.0 && (durationSec - currentPosSec) > 15.0) {
                trip("PREMATURE_EOF");
                return true;
            }
            long activeWallMs =
                    playbackActiveSinceMs > 0L && nowMs >= playbackActiveSinceMs
                            ? (nowMs - playbackActiveSinceMs)
                            : 0L;
            double safeSpeed =
                    (!Float.isNaN(playbackSpeed) && playbackSpeed > 0.2f) ? playbackSpeed : 1.0;
            double remainingFromStart = durationSec - Math.max(0.0, playbackStartPosSec);
            double maxPlausibleAdvance = (activeWallMs / 1000.0) * safeSpeed * 1.45 + 10.0;
            if (durationSec >= 30.0
                    && activeWallMs < 20_000L
                    && remainingFromStart > maxPlausibleAdvance) {
                trip("RAPID_RUNAWAY_EOF");
                return true;
            }
            return false;
        }
    }

    static String resolveAndroidHwdecMode(
            int decoderMode,
            boolean anime4k,
            boolean hdrToneMapping,
            boolean eglHdrPassthrough,
            String unsafeCsv,
            String knownCodec) {
        return selectHwdecMode(
                decoderMode, anime4k, hdrToneMapping, eglHdrPassthrough, unsafeCsv, knownCodec);
    }

    static boolean isDolbyVisionColorMatrix(String colormatrix) {
        if (colormatrix == null || colormatrix.trim().isEmpty()) return false;
        String cm = colormatrix.trim().toLowerCase(Locale.ROOT);
        return cm.contains("dolbyvision") || cm.contains("dovi");
    }

    static boolean isMediaCodecHwdec(String hwdec) {
        if (hwdec == null || hwdec.trim().isEmpty()) return false;
        return hwdec.trim().toLowerCase(Locale.ROOT).startsWith("mediacodec");
    }

    private static final java.util.regex.Pattern HDR_PREFLIGHT_TOKEN =
            java.util.regex.Pattern.compile(
                    "(?i)(?:^|[^a-z0-9])(?:(?:4k|2160p|1080p)?hdr(?:10\\+|10plus|10p|10)?|hlg|smpte2084|st2084|bt\\.?2020|10bit|10-bit|dovi|dvhe|dvh1|dv|dolby[\\s._-]*vision)(?:$|[^a-z0-9])|真彩|臻彩视听|杜比视界");

    /**
     * Pure-JVM preflight hint predicting whether a stream is likely HDR10/HLG/Dolby Vision (or a
     * Bilibili VOD source, which routinely delivers 4K HDR10 PQ streams without container-level DV
     * markers) so MPV starts directly on {@code hwdec=mediacodec-copy} + {@code vo=gpu-next} from
     * frame 0 instead of landing on opaque zero-copy {@code hwdec=mediacodec} ({@code
     * GL_TEXTURE_EXTERNAL_OES}), where Android GPU drivers double-map PQ/BT.2020 textures into
     * crushed dark output. Plain SDR, 4KSDR, Dolby Atmos SDR, and Live TV sources return {@code
     * false} and remain on zero-copy {@code mediacodec} + {@code vo=gpu}.
     */
    static boolean isLikelyHdrPreflight(
            String uriText,
            String episodeName,
            String lineName,
            String siteKey,
            String videoTitle) {
        String uri = uriText == null ? "" : uriText.trim();
        String uriLower = uri.toLowerCase(Locale.ROOT);
        boolean isLiveSite =
                siteKey != null && "live".equalsIgnoreCase(siteKey.trim().split("\\s+", 2)[0]);
        if (uriLower.contains("bilivideo.com")
                || uriLower.contains("bilivideo.cn")
                || uriLower.contains("hdslb.com")
                || uriLower.contains("biliapi.net")
                || (!isLiveSite && uriLower.contains("do=bili"))) {
            return true;
        }
        if (!isLiveSite && (BiliPlayback.label(siteKey) || BiliPlayback.label(lineName))) {
            return true;
        }
        // Strip query/fragment from URI before token matching so query flags like ?hdr=0 never
        // false-trigger HDR preflight.
        String uriPath = uri;
        int q = uriPath.indexOf('?');
        if (q >= 0) uriPath = uriPath.substring(0, q);
        int hash = uriPath.indexOf('#');
        if (hash >= 0) uriPath = uriPath.substring(0, hash);
        String[] fields = new String[] {uriPath, episodeName, lineName, videoTitle};
        for (String f : fields) {
            if (f == null || f.trim().isEmpty()) continue;
            if (HDR_PREFLIGHT_TOKEN.matcher(f).find()) {
                return true;
            }
        }
        return false;
    }

    private static final class PendingSeek {
        final double targetSec;
        final long issuedAtMs;

        PendingSeek(double targetSec, long issuedAtMs) {
            this.targetSec = targetSec;
            this.issuedAtMs = issuedAtMs;
        }
    }

    static boolean isFreshPendingSeek(
            double pendingSeekTargetSec, long pendingSeekIssuedAtMs, long nowElapsedMs) {
        return pendingSeekTargetSec >= 0.0
                && pendingSeekIssuedAtMs > 0L
                && nowElapsedMs >= pendingSeekIssuedAtMs
                && (nowElapsedMs - pendingSeekIssuedAtMs) <= 5000L;
    }

    static double resolveResyncTargetSec(
            double currentPositionSec,
            double pendingSeekTargetSec,
            long pendingSeekIssuedAtMs,
            long nowElapsedMs) {
        if (isFreshPendingSeek(pendingSeekTargetSec, pendingSeekIssuedAtMs, nowElapsedMs)) {
            return pendingSeekTargetSec;
        }
        return Math.max(0.0, currentPositionSec);
    }

    static boolean shouldPromoteHdrHardwarePipeline(
            boolean hdrToneMapping,
            boolean isHdrVideo,
            boolean voFallbackForcedToGpu,
            String configuredHwdec,
            String configuredVo) {
        if (!hdrToneMapping || !isHdrVideo) return false;
        boolean needsHwdec =
                !"no".equalsIgnoreCase(configuredHwdec)
                        && !"mediacodec-copy".equalsIgnoreCase(configuredHwdec);
        boolean needsVo = !voFallbackForcedToGpu && !"gpu-next".equalsIgnoreCase(configuredVo);
        return needsHwdec || needsVo;
    }

    static boolean isHdrTransferGamma(String videoGamma) {
        if (videoGamma == null || videoGamma.trim().isEmpty()) return false;
        String g = videoGamma.trim().toLowerCase(Locale.ROOT);
        return g.contains("pq")
                || g.contains("smpte2084")
                || g.contains("st2084")
                || g.contains("hlg")
                || g.contains("arib-std-b67");
    }

    /**
     * Android FFmpeg {@code hevc_mediacodec} ({@code mediacodec} / {@code mediacodec-copy})
     * truncates 10-bit HEVC to 8-bit {@code nv12} and strips Dolby Vision RPU side-data and {@code
     * colormatrix=dolbyvision}, turning Profile 5 IPT-PQ-C2 frames purple/blue/green under {@code
     * libplacebo}. Switching to software HEVC decode ({@code hwdec=no}) preserves 10-bit {@code
     * yuv420p10}, {@code dolbyvision/bt.2020/pq}, and per-frame DOVI RPUs so {@code vo=gpu-next}
     * reshapes and tone-maps colors accurately.
     */
    static boolean requiresSoftwareDecodeForDolbyVision(
            int dolbyVisionProfile,
            String videoColorMatrix,
            String videoPrimaries,
            String videoGamma,
            String videoColorLevels,
            String pixelFormat,
            String hwdecCurrent,
            boolean forcedDoviSw) {
        if (forcedDoviSw) return true;
        if (dolbyVisionProfile > 0) return true;
        if (isDolbyVisionColorMatrix(videoColorMatrix)) return true;
        boolean usingMediaCodec = isMediaCodecHwdec(hwdecCurrent);
        if (usingMediaCodec) {
            String prim =
                    videoPrimaries == null ? "" : videoPrimaries.trim().toLowerCase(Locale.ROOT);
            String cm =
                    videoColorMatrix == null
                            ? ""
                            : videoColorMatrix.trim().toLowerCase(Locale.ROOT);
            String pix = pixelFormat == null ? "" : pixelFormat.trim().toLowerCase(Locale.ROOT);
            String levels =
                    videoColorLevels == null
                            ? ""
                            : videoColorLevels.trim().toLowerCase(Locale.ROOT);
            String gamma = videoGamma == null ? "" : videoGamma.trim();
            boolean bt2020 = prim.contains("bt.2020") || cm.contains("bt.2020");
            // Live-verified Android hevc_mediacodec DV5 corruption signature when container omits
            // dvcC: 8-bit nv12 (mediacodec-copy) or opaque mediacodec + bt.2020 + non-empty
            // fallback bt.1886/srgb gamma + full range. Keep "full".equals(levels) strict so
            // limited-range 4K Wide-Gamut SDR ("臻彩 4KSDR", bt.2020 + bt.1886 + limited) stays on
            // hardware MediaCodec decode.
            if ((pix.equals("nv12") || pix.equals("mediacodec"))
                    && bt2020
                    && "full".equals(levels)
                    && !gamma.isEmpty()
                    && !isHdrTransferGamma(gamma)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pure-JVM policy deciding whether the bundled Dolby Vision Profile 5 {@code IPT-PQ-C2 ->
     * BT.2390} GPU fallback shader should be armed on {@code vo=gpu-next}.
     *
     * <p>Armed strictly for Profile 5 ({@code dolbyVisionProfile == 5}) while software HEVC decode
     * ({@code hwdec=no}) is active on {@code vo=gpu-next}. Inside the shader itself, a
     * GPU-synchronous {@code linearize(vec4(1.0)).r > 2.0} guard passes PQ frames with parsed RPU
     * through untouched while instantaneously converting missing-RPU BT.1886 frames on frame 0
     * across startup resume, every seek, and B-frame reordering without any Java-to-VO race or
     * mid-stream shader reloading. Never activates for Profile 7/8/HDR10/HLG/SDR streams.
     */
    static boolean shouldEnableDolbyVisionP5FallbackShader(
            int dolbyVisionProfile,
            String videoColorMatrix,
            String hwdecActive,
            String configuredVo) {
        if (dolbyVisionProfile != 5) return false;
        if (isMediaCodecHwdec(hwdecActive)) return false;
        return "gpu-next".equalsIgnoreCase(configuredVo == null ? "" : configuredVo.trim());
    }

    /**
     * Resolves which Dolby Vision Profile 5 GPU shader variant must be mounted right now:
     *
     * <ul>
     *   <li>{@link #DOVI_SHADER_FORCE_IPT} ({@code DolbyVision_P5_ForceIPT.glsl}): engaged whenever
     *       confirmed Profile 5 {@code IPT-PQ-C2} video frames are rendered WITHOUT {@code
     *       libplacebo} RPU reshaping — i.e., on legacy {@code vo=gpu} (Android 16+ Mali/Kirin
     *       GPU-next guard or VO fallback, where {@code vo=gpu} lacks {@code IPT-PQ-C2} support),
     *       or on {@code vo=gpu-next} when container {@code dvcC} declares Profile 5 + PQ transfer
     *       ({@code linearize(1.0) > 2.0}) while in-band RPU NALs are absent ({@code colormatrix !=
     *       dolbyvision}, e.g. netdisk/remuxed streams or transient {@code mediacodec-copy}).
     *   <li>{@link #DOVI_SHADER_PASSTHROUGH_GUARD} ({@code DolbyVision_P5_IPT.glsl}): engaged on
     *       {@code vo=gpu-next} + {@code hwdec=no} when native {@code libplacebo} RPU reshaping is
     *       active (passing PQ RPU frames through untouched while catching missing-RPU BT.1886
     *       startup/seek frames on frame 0).
     *   <li>{@link #DOVI_SHADER_NONE}: all Profile 7/8, HDR10, HLG, and SDR streams.
     * </ul>
     */
    static int resolveDolbyVisionP5ShaderMode(
            int dolbyVisionProfile,
            String videoColorMatrix,
            String videoGamma,
            String hwdecActive,
            String configuredVo) {
        String vo = configuredVo == null ? "" : configuredVo.trim();
        boolean isDoviCm = isDolbyVisionColorMatrix(videoColorMatrix);
        if ("gpu".equalsIgnoreCase(vo)) {
            // Never mount Profile 5 IPT-PQ-C2 shaders on Profile 7/8 streams (which carry
            // standard BT.2020 YCbCr PQ/HLG base layers even when FFmpeg marks cm=dolbyvision).
            if (dolbyVisionProfile == 5 || (dolbyVisionProfile <= 0 && isDoviCm)) {
                return "mediacodec".equalsIgnoreCase(hwdecActive == null ? "" : hwdecActive.trim())
                        ? DOVI_SHADER_NONE
                        : DOVI_SHADER_FORCE_IPT;
            }
            return DOVI_SHADER_NONE;
        }
        if (dolbyVisionProfile != 5) {
            return DOVI_SHADER_NONE;
        }
        if (!"gpu-next".equalsIgnoreCase(vo)) {
            return DOVI_SHADER_NONE;
        }
        String hw = hwdecActive == null ? "" : hwdecActive.trim();
        if ("mediacodec".equalsIgnoreCase(hw)) {
            return DOVI_SHADER_NONE;
        }
        if (isMediaCodecHwdec(hw)) {
            return DOVI_SHADER_FORCE_IPT;
        }
        String cm = videoColorMatrix == null ? "" : videoColorMatrix.trim();
        if (!cm.isEmpty() && !isDoviCm && isHdrTransferGamma(videoGamma)) {
            return DOVI_SHADER_FORCE_IPT;
        }
        return DOVI_SHADER_PASSTHROUGH_GUARD;
    }

    static String resolveForceIptShaderPath(
            String videoGamma, String forceIptPqPath, String forceIptSdrPath) {
        String pq = forceIptPqPath == null ? "" : forceIptPqPath.trim();
        String sdr = forceIptSdrPath == null ? "" : forceIptSdrPath.trim();
        if (isHdrTransferGamma(videoGamma)) {
            return pq;
        }
        return !sdr.isEmpty() ? sdr : pq;
    }

    static String buildGlslShaderList(String doviP5ShaderPath, String anime4kShaderPath) {
        return buildGlslShaderList(doviP5ShaderPath, "", anime4kShaderPath);
    }

    static String buildGlslShaderList(
            String doviP5ShaderPath, String sdrToHdrShaderPath, String anime4kShaderPath) {
        String dovi = doviP5ShaderPath == null ? "" : doviP5ShaderPath.trim();
        String sdrHdr = sdrToHdrShaderPath == null ? "" : sdrToHdrShaderPath.trim();
        String anime = anime4kShaderPath == null ? "" : anime4kShaderPath.trim();
        StringBuilder sb = new StringBuilder();
        if (!dovi.isEmpty()) sb.append(dovi);
        if (!sdrHdr.isEmpty()) {
            if (sb.length() > 0) sb.append(File.pathSeparator);
            sb.append(sdrHdr);
        }
        if (!anime.isEmpty()) {
            if (sb.length() > 0) sb.append(File.pathSeparator);
            sb.append(anime);
        }
        return sb.toString();
    }

    static String selectHwdecMode(
            int decoderMode,
            boolean anime4k,
            boolean hdrToneMapping,
            boolean displaySupportsHdr,
            String unsafeCsv,
            String knownCodec) {
        return selectHwdecMode(
                decoderMode,
                anime4k,
                hdrToneMapping,
                displaySupportsHdr,
                unsafeCsv,
                knownCodec,
                false);
    }

    static String selectHwdecMode(
            int decoderMode,
            boolean anime4k,
            boolean hdrToneMapping,
            boolean displaySupportsHdr,
            String unsafeCsv,
            String knownCodec,
            boolean motionInterpolation) {
        // Motion interpolation requires multi-frame planar GPU texture history; Android FFmpeg
        // mediacodec-copy ByteBuffer output suffers vendor stride/slice-height/10-bit P010 chroma
        // corruption ("花屏") across Adreno/Mali/Kirin SoCs, so enforce clean multi-threaded
        // FFmpeg software decode ("no") whenever temporal interpolation is enabled.
        if (decoderMode == 2 || motionInterpolation) return "no";
        if (anime4k) return "mediacodec-copy";
        if (hdrToneMapping && !displaySupportsHdr) return "mediacodec-copy";
        Set<String> unsafeSet = loadUnsafeCodecs(unsafeCsv);
        if (knownCodec != null && !knownCodec.trim().isEmpty()) {
            if (unsafeSet.contains(knownCodec.trim().toLowerCase(Locale.ROOT))) {
                return "mediacodec-copy";
            }
        } else if (!unsafeSet.isEmpty()) {
            return "mediacodec-copy";
        }
        return "mediacodec,mediacodec-copy";
    }

    /**
     * Selects the initial MPV hardware-decode mode before stream color metadata arrives.
     *
     * <p>Plain SDR streams (including offline cached MP4/TS/HLS videos) start on zero-copy {@code
     * mediacodec,mediacodec-copy}, avoiding the heavy per-frame GPU-&gt;CPU-&gt;GLES readback copy
     * overhead and MediaCodec buffer exhaustion crashes of {@code mediacodec-copy}. Anime4K,
     * temporal frame interpolation (which requires multi-frame GPU texture history incompatible
     * with single-slot OES {@code mediacodec}), preflight HDR/Dolby Vision, blacklisted codecs, or
     * runtime-detected HDR streams promote to {@code mediacodec-copy} (or {@code no} for Dolby
     * Vision RPU reshaping).
     */
    static String selectInitialHwdecMode(
            int decoderMode,
            boolean anime4k,
            boolean hdrToneMapping,
            boolean forceHdrOrDovi,
            String unsafeCsv,
            String knownCodec) {
        return selectInitialHwdecMode(
                decoderMode, anime4k, hdrToneMapping, forceHdrOrDovi, unsafeCsv, knownCodec, false);
    }

    static String selectInitialHwdecMode(
            int decoderMode,
            boolean anime4k,
            boolean hdrToneMapping,
            boolean forceHdrOrDovi,
            String unsafeCsv,
            String knownCodec,
            boolean motionInterpolation) {
        if (decoderMode == 2 || motionInterpolation) return "no";
        if (anime4k) return "mediacodec-copy";
        if (hdrToneMapping && forceHdrOrDovi) return "mediacodec-copy";
        Set<String> unsafeSet = loadUnsafeCodecs(unsafeCsv);
        if (knownCodec != null && !knownCodec.trim().isEmpty()) {
            if (unsafeSet.contains(knownCodec.trim().toLowerCase(Locale.ROOT))) {
                return "mediacodec-copy";
            }
        } else if (!unsafeSet.isEmpty()) {
            return "mediacodec-copy";
        }
        return "mediacodec,mediacodec-copy";
    }

    static String resolveRetryHwdecAfterFreeze(String baseHwdec, boolean freezeRetry) {
        return resolveRetryHwdecAfterFreeze(baseHwdec, freezeRetry, null);
    }

    static String resolveRetryHwdecAfterFreeze(
            String baseHwdec, boolean freezeRetry, String failedHwdec) {
        if (!freezeRetry) return baseHwdec == null ? "mediacodec,mediacodec-copy" : baseHwdec;
        String source =
                (failedHwdec != null && !failedHwdec.trim().isEmpty()) ? failedHwdec : baseHwdec;
        if (source == null || source.trim().isEmpty()) return "mediacodec-copy";
        String lower = source.trim().toLowerCase(Locale.ROOT);
        if ("no".equals(lower)) return "no";
        if (lower.startsWith("mediacodec,") || "mediacodec".equals(lower)) {
            return "mediacodec-copy";
        }
        return "no";
    }

    static String selectVo(boolean hdrToneMapping, boolean anime4k) {
        return (hdrToneMapping || anime4k) ? "gpu-next" : "gpu";
    }

    /**
     * Selects the initial MPV video output backend before stream color metadata arrives.
     *
     * <p>Plain SDR streams start on {@code vo=gpu}, avoiding Android OpenGL ES {@code libplacebo}
     * ({@code vo=gpu-next}) presentation-queue stalls during long cached playback on {@code
     * TextureView}. {@code vo=gpu-next} is still enabled up front for Anime4K or preflight-detected
     * HDR/Dolby Vision, and dynamically promoted in {@link #evaluateDolbyVisionDecodePipeline()} as
     * soon as real HDR/DV metadata is observed.
     */
    static String selectInitialVo(boolean hdrToneMapping, boolean anime4k, boolean forceHdrOrDovi) {
        if (anime4k) return "gpu-next";
        if (hdrToneMapping && forceHdrOrDovi) return "gpu-next";
        return "gpu";
    }

    private static volatile Boolean cachedMaliGlesLibraryPresent;

    private static boolean hasSystemMaliGlesDriver() {
        Boolean cached = cachedMaliGlesLibraryPresent;
        if (cached != null) return cached;
        boolean present = false;
        try {
            present =
                    new File("/vendor/lib64/egl/libGLES_mali.so").exists()
                            || new File("/vendor/lib/egl/libGLES_mali.so").exists()
                            || new File("/system/vendor/lib64/egl/libGLES_mali.so").exists();
        } catch (Throwable ignored) {
        }
        cachedMaliGlesLibraryPresent = present;
        return present;
    }

    /**
     * Guards against deterministic {@code SIGSEGV} null-pointer dereferences inside ARM Mali /
     * Immortalis OpenGL ES drivers ({@code libGLES_mali.so glGetQueryObjectuiv+128 <- libmpv.so
     * pl_dispatch_finish}) on Android 16+ (API 36+) when {@code vo=gpu-next} ({@code libplacebo})
     * polls {@code GL_EXT_disjoint_timer_query} on every render pass. Keeping {@code vo=gpu} avoids
     * {@code pl_dispatch_finish} timer queries while retaining hardware decode and HDR tone
     * mapping.
     */
    static boolean isUnsafeGpuNextMaliPlatform(
            int sdkInt,
            String hardware,
            String board,
            String socModel,
            boolean maliGlesLibraryPresent) {
        if (sdkInt < 36) return false;
        if (maliGlesLibraryPresent) return true;
        String merged =
                ((hardware == null ? "" : hardware)
                                + " "
                                + (board == null ? "" : board)
                                + " "
                                + (socModel == null ? "" : socModel))
                        .toLowerCase(Locale.ROOT)
                        .trim();
        if (merged.isEmpty()) return false;
        if (merged.contains("mali")
                || merged.contains("immortalis")
                || merged.contains("o1_asic")
                || merged.contains("xring")) {
            return true;
        }
        return merged.matches(
                ".*\\b(?:o1|mt69\\d\\d|mt68\\d\\d|mt67\\d\\d|mt81\\d\\d|mt87\\d\\d"
                        + "|exynos[a-z0-9_]*|s5e[a-z0-9_]*|zuma[a-z0-9_]*|gs101|gs201"
                        + "|tensor[a-z0-9_]*|kirin[a-z0-9_]*)\\b.*");
    }

    private static volatile Boolean cachedAdrenoGlesLibraryPresent;
    private static volatile boolean processObservedGpuNextFdLeak;

    private static boolean hasSystemAdrenoGlesDriver() {
        Boolean cached = cachedAdrenoGlesLibraryPresent;
        if (cached != null) return cached;
        boolean present = false;
        try {
            present =
                    new File("/vendor/lib64/egl/libGLESv2_adreno.so").exists()
                            || new File("/vendor/lib/egl/libGLESv2_adreno.so").exists()
                            || new File("/system/vendor/lib64/egl/libGLESv2_adreno.so").exists();
        } catch (Throwable ignored) {
        }
        cachedAdrenoGlesLibraryPresent = present;
        return present;
    }

    /**
     * Bundled {@code dev.jdtech.mpv:libmpv:0.4.1} embeds {@code libplacebo v7.349.0}, which
     * predates upstream commit {@code c93aa134a} ("opengl/util: fix sync object leak", Feb 2026).
     * On OpenGL ES ({@code gpu-context=android} + {@code opengl-es=yes}), {@code gl_poll_callbacks}
     * omits {@code glDeleteSync(cb.sync)} after every async CPU-&gt;GPU upload ({@code
     * hwdec=mediacodec-copy} or {@code hwdec=no}) on {@code vo=gpu-next}. On Qualcomm Adreno GPUs
     * every leaked GL fence retains a kernel {@code anon_inode:sync_file} FD (~24-60 FDs/sec),
     * deterministically hitting Android's 32,768 FD limit and crashing {@code MediaCodec_loop}
     * after ~9-22.5 minutes; on other GLES GPUs it triggers {@code GL_OUT_OF_MEMORY} /
     * purple-screen stalls after ~15-20 min.
     */
    static boolean isBundledLibplaceboSyncLeakVulnerable() {
        return true;
    }

    /**
     * Detects Qualcomm Adreno platforms where leaked OpenGL ES {@code GLsync} handles consume
     * kernel {@code anon_inode:sync_file} file descriptors (e.g. OnePlus PLQ110 / Snapdragon 8
     * Elite {@code board=sun, hw=qcom}, Xiaomi Pad 6, OnePlus 13).
     */
    static boolean isAdrenoOpenGlSyncFdLeakPlatform(
            String hardware, String board, String socModel, boolean adrenoGlesLibraryPresent) {
        if (adrenoGlesLibraryPresent) return true;
        String merged =
                ((hardware == null ? "" : hardware)
                                + " "
                                + (board == null ? "" : board)
                                + " "
                                + (socModel == null ? "" : socModel))
                        .toLowerCase(Locale.ROOT)
                        .trim();
        if (merged.isEmpty()) return false;
        if (merged.contains("qcom") || merged.contains("qualcomm") || merged.contains("adreno")) {
            return true;
        }
        return merged.matches(
                ".*\\b(?:msm\\d+|sdm\\d+|sm\\d{4}[a-z0-9_]*|sun|pineapple|kalama|taro"
                        + "|lahaina|kona|waipio|crow|cliffs|pakala|canoe)\\b.*");
    }

    private static boolean isCurrentDeviceAdrenoOpenGl() {
        String soc = android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MODEL : "";
        return isAdrenoOpenGlSyncFdLeakPlatform(
                android.os.Build.HARDWARE,
                android.os.Build.BOARD,
                soc,
                hasSystemAdrenoGlesDriver());
    }

    /**
     * Returns {@code true} only when {@code vo=gpu-next} ({@code libplacebo}) is strictly required
     * for Dolby Vision IPT-PQ-C2 RPU reshaping. Profile 7/8 streams carrying a standard PQ/HLG
     * HDR10 base layer (without IPT {@code colormatrix=dolbyvision}) and mislabeled SDR/HDR10
     * streams whose real color metadata has arrived render cleanly on {@code vo=gpu} via BT.2390
     * tone-mapping without incurring the {@code libplacebo v7.349.0} OpenGL ES {@code sync_file} FD
     * leak.
     */
    static boolean requiresGpuNextForDolbyVision(
            int dolbyVisionProfile,
            String videoColorMatrix,
            String videoGamma,
            boolean forcedDoviSw,
            boolean doviSwActive) {
        if (dolbyVisionProfile == 5) return true;
        if (isDolbyVisionColorMatrix(videoColorMatrix)) return true;
        if (dolbyVisionProfile > 0) {
            // Known non-Profile-5 Dolby Vision (Profile 7/8 with HDR10/HLG base layer): never
            // force vo=gpu-next unless colormatrix=dolbyvision was explicitly reported above.
            return false;
        }
        String cm = videoColorMatrix == null ? "" : videoColorMatrix.trim();
        String gamma = videoGamma == null ? "" : videoGamma.trim();
        boolean colorMetadataObserved = !cm.isEmpty() || !gamma.isEmpty();
        if (colorMetadataObserved) {
            // Real stream color metadata arrived without profile==5 or colormatrix=dolbyvision:
            // stream is SDR or HDR10/HLG (not IPT-PQ-C2), so vo=gpu handles it without FD leak.
            return false;
        }
        return forcedDoviSw || doviSwActive;
    }

    /**
     * Resolves the effective MPV {@code vo} backend taking into account Mali Android 16+ crashes,
     * runtime VO fallback, and the bundled {@code libplacebo v7.349.0} OpenGL ES {@code sync_file}
     * FD leak. Keeping SDR, HDR10/HLG, Anime4K, and freeze-recovered {@code mediacodec-copy}
     * streams on {@code vo=gpu} retains full BT.2390 HDR-&gt;SDR tone-mapping and GLSL shaders
     * while eliminating both opaque-MediaCodec freezes and 32,768 FD crashes.
     */
    static String resolveEffectiveVoForPipeline(
            boolean unsafeGpuNextMali,
            boolean voFallbackForcedToGpu,
            boolean bundledLibplaceboSyncLeak,
            boolean requireDolbyVisionRpu,
            boolean anime4k,
            boolean hdrToneMapping,
            boolean forceHdrOrDovi) {
        if (unsafeGpuNextMali || voFallbackForcedToGpu) {
            return "gpu";
        }
        if (bundledLibplaceboSyncLeak) {
            return requireDolbyVisionRpu ? "gpu-next" : "gpu";
        }
        return selectSafeInitialVo(hdrToneMapping, anime4k, forceHdrOrDovi, false);
    }

    private static boolean isCurrentDeviceUnsafeGpuNextMali() {
        String soc = android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MODEL : "";
        return isUnsafeGpuNextMaliPlatform(
                android.os.Build.VERSION.SDK_INT,
                android.os.Build.HARDWARE,
                android.os.Build.BOARD,
                soc,
                hasSystemMaliGlesDriver());
    }

    static String selectSafeInitialVo(
            boolean hdrToneMapping,
            boolean anime4k,
            boolean forceHdrOrDovi,
            boolean unsafeGpuNextMali) {
        if (unsafeGpuNextMali) return "gpu";
        return selectInitialVo(hdrToneMapping, anime4k, forceHdrOrDovi);
    }

    static int parseProcStatusFdSize(String statusText) {
        if (statusText == null || statusText.isEmpty()) return -1;
        String[] lines = statusText.split("\n");
        for (String line : lines) {
            if (line == null) continue;
            String trimmed = line.trim();
            if (!trimmed.startsWith("FDSize:")) continue;
            String val = trimmed.substring("FDSize:".length()).trim();
            int space = val.indexOf(' ');
            if (space > 0) val = val.substring(0, space);
            try {
                int parsed = Integer.parseInt(val);
                return parsed >= 0 ? parsed : -1;
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * Counts live open file descriptors under {@code /proc/self/fd} without ever falling back to
     * {@code /proc/self/status} {@code FDSize:} (Linux's {@code fdt->max_fds} high-water mark never
     * shrinks after FDs are closed and would falsify recycle verification and poison subsequent
     * sessions). Uses streaming {@link java.nio.file.Files#newDirectoryStream} on API 26+ to avoid
     * allocating large {@code String[]} arrays under FD/memory pressure.
     */
    static int sampleCurrentProcessOpenFdCount() {
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try (java.nio.file.DirectoryStream<java.nio.file.Path> stream =
                    java.nio.file.Files.newDirectoryStream(
                            java.nio.file.Paths.get("/proc/self/fd"))) {
                int count = 0;
                for (java.nio.file.Path ignored : stream) {
                    count++;
                }
                return count > 0 ? count : -1;
            } catch (Throwable ignored) {
            }
        }
        try {
            File fdDir = new File("/proc/self/fd");
            String[] entries = fdDir.list();
            if (entries != null && entries.length > 0) {
                return entries.length;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /**
     * Pure-JVM state machine monitoring live process open file descriptors during active MPV
     * playback. Catches {@code anon_inode:sync_file} (or driver/MediaCodec) FD leaks long before
     * Android's hard 32,768 {@code RLIMIT_NOFILE} cliff crashes {@code MediaCodec_loop} with {@code
     * SIGSEGV}.
     */
    static final class FdLeakWatchdog {
        static final int ACTION_NONE = 0;
        static final int ACTION_DOWNGRADE_VO_GPU = 1;
        static final int ACTION_RECYCLE_VO_GPU_NEXT = 2;
        static final int ACTION_ESCALATE_ENGINE = 3;

        static final int MIN_ACTIVE_LEAK_DELTA = 500;
        static final int LEAK_DELTA_TRIGGER = 2_400;
        static final int SOFT_TOTAL_TRIGGER = 4_096;
        static final int DV5_RECYCLE_DELTA_TRIGGER = 4_800;
        static final int DV5_RECYCLE_TOTAL_TRIGGER = 6_144;
        static final int HARD_ESCALATE_TOTAL = 12_288;
        static final int HARD_ESCALATE_DELTA = 10_000;
        static final long RECOVERY_COOLDOWN_MS = 6_000L;

        private int baselineFds = -1;
        private int lastSampleFds = -1;
        private long lastRecoveryMs = -1L;
        private int fdsBeforeRecycle = -1;
        private int baselineBeforeRecycle = -1;
        private boolean awaitingRecycleVerification;
        private int ineffectiveRecycleCount;
        private boolean downgradedToGpu;

        void reset() {
            baselineFds = -1;
            lastSampleFds = -1;
            lastRecoveryMs = -1L;
            fdsBeforeRecycle = -1;
            baselineBeforeRecycle = -1;
            awaitingRecycleVerification = false;
            ineffectiveRecycleCount = 0;
            downgradedToGpu = false;
        }

        void cancelPendingRecycleVerification() {
            awaitingRecycleVerification = false;
            fdsBeforeRecycle = -1;
            baselineBeforeRecycle = -1;
        }

        int lastSampleFds() {
            return lastSampleFds;
        }

        int baselineFds() {
            return baselineFds;
        }

        boolean hasDowngradedToGpu() {
            return downgradedToGpu;
        }

        int evaluate(
                long nowMs,
                boolean playing,
                int openFds,
                boolean usingGpuNext,
                boolean requiresGpuNextDv5) {
            if (openFds < 0) {
                return ACTION_NONE;
            }
            lastSampleFds = openFds;
            if (!playing) {
                return ACTION_NONE;
            }
            if (baselineFds < 0) {
                baselineFds = openFds;
                return ACTION_NONE;
            }
            if (openFds < baselineFds) {
                baselineFds = openFds;
            }
            if (lastRecoveryMs >= 0L && (nowMs - lastRecoveryMs) < RECOVERY_COOLDOWN_MS) {
                return ACTION_NONE;
            }
            if (awaitingRecycleVerification) {
                awaitingRecycleVerification = false;
                int leakedBefore =
                        Math.max(0, fdsBeforeRecycle - Math.max(0, baselineBeforeRecycle));
                int requiredDrop = Math.max(500, (leakedBefore * 3) / 10);
                if (openFds <= fdsBeforeRecycle - requiredDrop) {
                    // EGL context teardown reclaimed leaked sync_file FDs; rebase and continue.
                    baselineFds = openFds;
                    ineffectiveRecycleCount = 0;
                    return ACTION_NONE;
                }
                ineffectiveRecycleCount++;
            }
            int delta = Math.max(0, openFds - baselineFds);
            boolean activeGrowth = delta >= MIN_ACTIVE_LEAK_DELTA;

            // Always evaluate hard emergency escalation FIRST so a stuck vo=gpu-next (e.g. failed
            // VO rebind) or runaway leak can NEVER loop forever into the 32,768 FD SIGSEGV cliff.
            if (openFds >= HARD_ESCALATE_TOTAL
                    || delta >= HARD_ESCALATE_DELTA
                    || (downgradedToGpu
                            && (delta >= LEAK_DELTA_TRIGGER
                                    || (activeGrowth && openFds >= SOFT_TOTAL_TRIGGER)))) {
                lastRecoveryMs = nowMs;
                return ACTION_ESCALATE_ENGINE;
            }

            if (usingGpuNext) {
                if (!requiresGpuNextDv5) {
                    if (delta >= LEAK_DELTA_TRIGGER
                            || (activeGrowth && openFds >= SOFT_TOTAL_TRIGGER)) {
                        lastRecoveryMs = nowMs;
                        downgradedToGpu = true;
                        baselineFds = openFds;
                        return ACTION_DOWNGRADE_VO_GPU;
                    }
                    return ACTION_NONE;
                }
                if (ineffectiveRecycleCount > 0
                        && (delta >= LEAK_DELTA_TRIGGER
                                || (activeGrowth && openFds >= SOFT_TOTAL_TRIGGER))) {
                    // For confirmed DV5, downgrading to legacy vo=gpu without IPT reshaping would
                    // produce a solid purple/green screen and poison future DV5 playback; cleanly
                    // escalate to tear down and recreate/fallback the native player instead.
                    lastRecoveryMs = nowMs;
                    return ACTION_ESCALATE_ENGINE;
                }
                if (delta >= DV5_RECYCLE_DELTA_TRIGGER
                        || (activeGrowth && openFds >= DV5_RECYCLE_TOTAL_TRIGGER)) {
                    lastRecoveryMs = nowMs;
                    fdsBeforeRecycle = openFds;
                    baselineBeforeRecycle = baselineFds;
                    awaitingRecycleVerification = true;
                    return ACTION_RECYCLE_VO_GPU_NEXT;
                }
                return ACTION_NONE;
            }
            return ACTION_NONE;
        }
    }

    /**
     * Pure-JVM state machine detecting "audio advancing while video frame presentation is frozen"
     * stalls in libmpv (e.g., Android EGL/TextureView presentation queue deadlock after ~20 min).
     */
    static final class VideoFreezeWatchdog {
        static final int ACTION_NONE = 0;
        static final int ACTION_FALLBACK_VO_GPU = 1;
        static final int ACTION_RECYCLE_VO = 2;
        static final int ACTION_ESCALATE_ERROR = 3;

        private static final double MIN_AUDIO_ADVANCE_SEC = 0.25;
        private static final double MAX_NORMAL_STEP_SEC = 10.0;
        private static final long STALL_TRIGGER_MS = 5_000L;
        private static final long RECOVERY_COOLDOWN_MS = 6_000L;
        private static final long DELAYED_RUNAWAY_DELTA = 30L;
        private static final long DELAYED_ONLY_RUNAWAY_DELTA = 60L;
        private static final long STEP_DROP_TRIGGER_DELTA = 15L;

        private double lastTimePosSec = -1.0;
        private long lastPresentedFrames = -1L;
        private long lastTotalDrops = -1L;
        private long stallStartMs = -1L;
        private long stallStartDelayedFrames = -1L;
        private long stallStartPresentedFrames = -1L;
        private long stallStartDrops = -1L;
        private long lastRecoveryMs = -1L;
        private int recoveryAttempts = 0;

        void reset() {
            lastTimePosSec = -1.0;
            lastPresentedFrames = -1L;
            lastTotalDrops = -1L;
            stallStartMs = -1L;
            stallStartDelayedFrames = -1L;
            stallStartPresentedFrames = -1L;
            stallStartDrops = -1L;
            lastRecoveryMs = -1L;
            recoveryAttempts = 0;
        }

        void resetStallWindow() {
            lastTimePosSec = -1.0;
            lastPresentedFrames = -1L;
            lastTotalDrops = -1L;
            stallStartMs = -1L;
            stallStartDelayedFrames = -1L;
            stallStartPresentedFrames = -1L;
            stallStartDrops = -1L;
        }

        int evaluate(
                long nowMs,
                boolean playing,
                boolean surfaceAttached,
                boolean eofReached,
                double timePosSec,
                double estimatedVfFps,
                boolean estimatedVfFpsKnown,
                long voDelayedFrames,
                boolean usingGpuNext,
                boolean forceSoftwareDovi) {
            return evaluate(
                    nowMs,
                    playing,
                    surfaceAttached,
                    eofReached,
                    timePosSec,
                    estimatedVfFps,
                    estimatedVfFpsKnown,
                    voDelayedFrames,
                    usingGpuNext,
                    forceSoftwareDovi,
                    false,
                    0L,
                    0L,
                    false,
                    true);
        }

        /**
         * Extended freeze detector combining real {@code TextureView.onSurfaceTextureUpdated} frame
         * presentation counts, {@code frame-drop-count + decoder-frame-drop-count}, {@code
         * vo-delayed-frame-count}, and {@code estimated-vf-fps}. Catches real Android {@code
         * AMediaCodec} / EGL video freezes during prolonged cached or online playback even when
         * libmpv's {@code estimated-vf-fps} remains frozen at a stale non-zero value (e.g. 24fps)
         * and {@code vo-delayed-frame-count} stays flat while audio keeps advancing.
         */
        int evaluate(
                long nowMs,
                boolean playing,
                boolean surfaceAttached,
                boolean eofReached,
                double timePosSec,
                double estimatedVfFps,
                boolean estimatedVfFpsKnown,
                long voDelayedFrames,
                boolean usingGpuNext,
                boolean forceSoftwareDovi,
                boolean surfaceFrameTrackingActive,
                long presentedFrames,
                long totalFrameDrops,
                boolean pausedForCache,
                boolean hasVideoTrack) {
            return evaluate(
                    nowMs,
                    playing,
                    surfaceAttached,
                    eofReached,
                    timePosSec,
                    estimatedVfFps,
                    estimatedVfFpsKnown,
                    voDelayedFrames,
                    usingGpuNext,
                    forceSoftwareDovi,
                    surfaceFrameTrackingActive,
                    presentedFrames,
                    totalFrameDrops,
                    pausedForCache,
                    hasVideoTrack,
                    1.0f);
        }

        int evaluate(
                long nowMs,
                boolean playing,
                boolean surfaceAttached,
                boolean eofReached,
                double timePosSec,
                double estimatedVfFps,
                boolean estimatedVfFpsKnown,
                long voDelayedFrames,
                boolean usingGpuNext,
                boolean forceSoftwareDovi,
                boolean surfaceFrameTrackingActive,
                long presentedFrames,
                long totalFrameDrops,
                boolean pausedForCache,
                boolean hasVideoTrack,
                float playbackSpeed) {
            if (!playing
                    || !surfaceAttached
                    || eofReached
                    || pausedForCache
                    || !hasVideoTrack
                    || timePosSec < 0.0) {
                resetStallWindow();
                return ACTION_NONE;
            }
            boolean accelerated = !Float.isNaN(playbackSpeed) && playbackSpeed > 1.15f;
            long safePresented = Math.max(0L, presentedFrames);
            long safeDrops = Math.max(0L, totalFrameDrops);
            if (lastRecoveryMs >= 0L && (nowMs - lastRecoveryMs) < RECOVERY_COOLDOWN_MS) {
                lastTimePosSec = timePosSec;
                lastPresentedFrames = safePresented;
                lastTotalDrops = safeDrops;
                stallStartMs = -1L;
                stallStartDelayedFrames = -1L;
                stallStartPresentedFrames = -1L;
                stallStartDrops = -1L;
                return ACTION_NONE;
            }
            if (lastTimePosSec < 0.0) {
                lastTimePosSec = timePosSec;
                lastPresentedFrames = safePresented;
                lastTotalDrops = safeDrops;
                return ACTION_NONE;
            }
            double deltaPos = timePosSec - lastTimePosSec;
            lastTimePosSec = timePosSec;
            long presentedStepDelta =
                    surfaceFrameTrackingActive && lastPresentedFrames >= 0L
                            ? Math.max(0L, safePresented - lastPresentedFrames)
                            : -1L;
            long dropsStepDelta =
                    lastTotalDrops >= 0L ? Math.max(0L, safeDrops - lastTotalDrops) : 0L;
            lastPresentedFrames = safePresented;
            lastTotalDrops = safeDrops;
            if (deltaPos < MIN_AUDIO_ADVANCE_SEC || deltaPos > MAX_NORMAL_STEP_SEC) {
                // Buffering/paused or user seeked: not an audio-advancing video freeze.
                stallStartMs = -1L;
                stallStartDelayedFrames = -1L;
                stallStartPresentedFrames = -1L;
                stallStartDrops = -1L;
                return ACTION_NONE;
            }
            boolean fpsStalled = estimatedVfFpsKnown && estimatedVfFps < 0.5;
            boolean surfaceStalled = surfaceFrameTrackingActive && presentedStepDelta == 0L;
            // During >1.15x accelerated playback, high-FPS streams intentionally drop excess
            // frames; do not mistake expected framedrop counts for a frozen video pipeline.
            boolean dropsSpiking = !accelerated && dropsStepDelta >= STEP_DROP_TRIGGER_DELTA;
            long safeDelayed = Math.max(0L, voDelayedFrames);
            if (stallStartMs < 0L) {
                if (fpsStalled
                        || surfaceStalled
                        || (!accelerated && safeDelayed > 0L)
                        || dropsSpiking) {
                    stallStartMs = nowMs;
                    stallStartDelayedFrames = safeDelayed;
                    stallStartPresentedFrames = safePresented;
                    stallStartDrops = safeDrops;
                }
                return ACTION_NONE;
            }
            long delayedDelta = Math.max(0L, safeDelayed - stallStartDelayedFrames);
            long dropsDelta = Math.max(0L, safeDrops - stallStartDrops);
            long presentedWindowDelta =
                    surfaceFrameTrackingActive
                            ? Math.max(0L, safePresented - stallStartPresentedFrames)
                            : -1L;
            boolean videoHealthy;
            if (surfaceFrameTrackingActive) {
                // When real TextureView surface frames are advancing, framedrop=vo (e.g. 60fps
                // playing smoothly at 30fps on 4K/SW DV5/Anime4K) is NOT a frozen video frame.
                videoHealthy = presentedStepDelta > 0L && !fpsStalled;
            } else if (accelerated) {
                // On SurfaceView during accelerated playback, healthy vf-fps (>=1fps) means video
                // is actively presenting even when framedrop=decoder+vo skips excess high-FPS
                // frames.
                videoHealthy = !fpsStalled && (estimatedVfFpsKnown ? estimatedVfFps >= 1.0 : true);
            } else {
                videoHealthy =
                        (estimatedVfFpsKnown
                                        && estimatedVfFps >= 1.0
                                        && delayedDelta < DELAYED_RUNAWAY_DELTA
                                        && dropsDelta < DELAYED_ONLY_RUNAWAY_DELTA)
                                || (!estimatedVfFpsKnown
                                        && delayedDelta == 0L
                                        && dropsDelta < DELAYED_ONLY_RUNAWAY_DELTA);
            }
            if (videoHealthy) {
                stallStartMs = -1L;
                stallStartDelayedFrames = -1L;
                stallStartPresentedFrames = -1L;
                stallStartDrops = -1L;
                return ACTION_NONE;
            }
            boolean surfaceFrozen = surfaceFrameTrackingActive && presentedWindowDelta == 0L;
            boolean confirmedFreeze =
                    (nowMs - stallStartMs) >= STALL_TRIGGER_MS
                            && (surfaceFrameTrackingActive
                                    ? (fpsStalled || surfaceFrozen)
                                    : (accelerated
                                            ? fpsStalled
                                            : (fpsStalled
                                                    || delayedDelta >= DELAYED_ONLY_RUNAWAY_DELTA
                                                    || dropsDelta >= DELAYED_ONLY_RUNAWAY_DELTA)));
            if (!confirmedFreeze) {
                return ACTION_NONE;
            }
            stallStartMs = -1L;
            stallStartDelayedFrames = -1L;
            stallStartPresentedFrames = -1L;
            stallStartDrops = -1L;
            lastRecoveryMs = nowMs;
            if (recoveryAttempts == 0) {
                recoveryAttempts = 1;
                if (usingGpuNext && !forceSoftwareDovi) {
                    return ACTION_FALLBACK_VO_GPU;
                }
                return ACTION_RECYCLE_VO;
            }
            recoveryAttempts++;
            return ACTION_ESCALATE_ERROR;
        }
    }

    static final class HighFpsSpeedTuning {
        final String framedrop;
        final String lavcFramedrop;
        final String skipLoopFilter;

        HighFpsSpeedTuning(String framedrop, String lavcFramedrop, String skipLoopFilter) {
            this.framedrop = framedrop;
            this.lavcFramedrop = lavcFramedrop;
            this.skipLoopFilter = skipLoopFilter;
        }
    }

    /**
     * Pure-JVM high-FPS accelerated playback tuning for libmpv: switches from VO-only framedrop
     * (which still decodes and copies 100% of 120-240fps frames) to decoder+vo and non-reference
     * B-frame skipping when effective frame rate exceeds real-time decode/upload budgets.
     */
    static HighFpsSpeedTuning resolveHighFpsSpeedTuning(
            float playbackSpeed, double sourceFps, String hwdecMode) {
        if (Float.isNaN(playbackSpeed) || playbackSpeed <= 1.05f) {
            return new HighFpsSpeedTuning("vo", "default", "default");
        }
        double baseFps = (sourceFps > 1.0 && !Double.isNaN(sourceFps)) ? sourceFps : 30.0;
        double effectiveFps = baseFps * playbackSpeed;
        String hwLower = hwdecMode == null ? "" : hwdecMode.trim().toLowerCase(Locale.ROOT);
        boolean softwareOrCopy =
                hwLower.isEmpty() || "no".equals(hwLower) || hwLower.contains("copy");
        if (effectiveFps >= 95.0
                || (softwareOrCopy && effectiveFps >= 65.0)
                || playbackSpeed >= 2.25f) {
            String skipLoop = (softwareOrCopy && effectiveFps >= 110.0) ? "nonref" : "default";
            return new HighFpsSpeedTuning("decoder+vo", "nonref", skipLoop);
        }
        if (effectiveFps >= 65.0 || sourceFps >= 45.0 || playbackSpeed >= 1.5f) {
            return new HighFpsSpeedTuning("decoder+vo", "default", "default");
        }
        return new HighFpsSpeedTuning("vo", "default", "default");
    }

    static String resolveLavcDecodeThreads(boolean is64Bit) {
        // Bound FFmpeg frame-threading decode pools instead of "0" (auto-detect), which spawns
        // 9-16 concurrent 4K 10-bit frame buffers inside libavcodec.so on 8-core flagship SoCs
        // (e.g. Snapdragon 8 Elite) and drives total process RSS past 1.3 GB.
        return is64Bit ? "6" : "4";
    }

    static int mpvBufferBytes(long maxHeapBytes, boolean is64Bit) {
        int base = safeBufferBytes(maxHeapBytes);
        if (is64Bit) {
            int cap64 = maxHeapBytes <= 256L * 1024L * 1024L ? 48 * 1024 * 1024 : 64 * 1024 * 1024;
            return Math.min(base, cap64);
        }
        int cap = maxHeapBytes <= 256L * 1024L * 1024L ? 32 * 1024 * 1024 : 48 * 1024 * 1024;
        return Math.min(base, cap);
    }

    /**
     * Trims native libmpv demuxer buffers under Android memory pressure ({@code onTrimMemory} /
     * {@code onLowMemory}) to keep total process RSS bounded on high-bitrate 4K streams.
     */
    static void trimMemory(int level) {
        if (level < 10) return;
        final MpvPlayer inst = activeInstance;
        if (inst == null || inst.released || !inst.initialized) return;
        final int trimFwd = level >= 15 ? 8 * 1024 * 1024 : 12 * 1024 * 1024;
        final int trimBack = 4 * 1024 * 1024;
        inst.main.post(
                () -> {
                    if (inst.released || !inst.initialized || activeInstance != inst) return;
                    try {
                        MPVLib.setPropertyString("demuxer-max-bytes", String.valueOf(trimFwd));
                        MPVLib.setPropertyString(
                                "demuxer-max-back-bytes", String.valueOf(trimBack));
                    } catch (Throwable ignored) {
                    }
                });
    }

    private static boolean is64BitProcess() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                return android.os.Process.is64Bit();
            }
        } catch (Throwable ignored) {
        }
        String arch = System.getProperty("os.arch", "");
        return arch != null && arch.contains("64");
    }

    static boolean isHdrGammaOrCodec(String videoGamma, String videoCodec) {
        return isHdrGammaOrCodec(videoGamma, videoCodec, "");
    }

    static boolean isHdrGammaOrCodec(
            String videoGamma, String videoCodec, String videoColorMatrix) {
        if (isDolbyVisionColorMatrix(videoColorMatrix)) {
            return true;
        }
        String g = videoGamma == null ? "" : videoGamma.trim().toLowerCase(Locale.ROOT);
        if (g.contains("pq")
                || g.contains("smpte2084")
                || g.contains("st2084")
                || g.contains("hlg")
                || g.contains("arib-std-b67")) {
            return true;
        }
        String vc = videoCodec == null ? "" : videoCodec.trim().toLowerCase(Locale.ROOT);
        return vc.contains("dolby")
                || vc.contains("dovi")
                || vc.contains("dvhe")
                || vc.contains("dvh1");
    }

    static String normalizeVideoMime(String videoCodec) {
        return normalizeVideoMime(videoCodec, "");
    }

    static String normalizeVideoMime(String videoCodec, String videoColorMatrix) {
        if (isDolbyVisionColorMatrix(videoColorMatrix)) {
            return "video/dolby-vision";
        }
        if (videoCodec == null || videoCodec.trim().isEmpty()) return "";
        String c = videoCodec.trim().toLowerCase(Locale.ROOT);
        if (c.contains("dolby") || c.contains("dovi") || c.contains("dvhe") || c.contains("dvh1")) {
            return "video/dolby-vision";
        }
        if (c.contains("hevc") || c.contains("h.265") || c.contains("h265")) return "video/hevc";
        if (c.contains("h.264") || c.contains("h264") || c.contains("avc")) return "video/avc";
        if (c.contains("av1") || c.contains("av01")) return "video/av01";
        if (c.contains("vp9")) return "video/x-vnd.on2.vp9";
        if (c.contains("mpeg4") || c.contains("mp4v")) return "video/mp4v-es";
        return "";
    }

    static List<String> buildMediaBadges(
            int width,
            int height,
            String videoCodec,
            String audioCodec,
            String videoGamma,
            String hwdecCurrent,
            boolean anime4kActive) {
        return buildMediaBadges(
                width, height, videoCodec, audioCodec, videoGamma, "", hwdecCurrent, anime4kActive);
    }

    static List<String> buildMediaBadges(
            int width,
            int height,
            String videoCodec,
            String audioCodec,
            String videoGamma,
            String videoColorMatrix,
            String hwdecCurrent,
            boolean anime4kActive) {
        List<String> out = new ArrayList<>(4);
        int longEdge = Math.max(width, height);
        String tier =
                longEdge >= 3800
                        ? "4K"
                        : longEdge >= 2500
                                ? "2K"
                                : longEdge >= 1900
                                        ? "1080P"
                                        : longEdge >= 1200
                                                ? "720P"
                                                : (width > 0 && height > 0 ? height + "P" : "");
        if (!tier.isEmpty()) out.add(tier);

        String vc = videoCodec == null ? "" : videoCodec.trim().toLowerCase(Locale.ROOT);
        String g = videoGamma == null ? "" : videoGamma.trim().toLowerCase(Locale.ROOT);
        if (isDolbyVisionColorMatrix(videoColorMatrix)
                || vc.contains("dolby")
                || vc.contains("dovi")
                || vc.contains("dvhe")
                || vc.contains("dvh1")) {
            out.add("DOLBY VISION");
        } else if (g.contains("hlg") || g.contains("arib-std-b67")) {
            out.add("HLG HDR");
        } else if (g.contains("pq") || g.contains("smpte2084") || g.contains("st2084")) {
            out.add("HDR10");
        }
        if (vc.contains("hevc") || vc.contains("h.265") || vc.contains("h265")) {
            out.add("HEVC");
        } else if (vc.contains("h.264") || vc.contains("h264") || vc.contains("avc")) {
            out.add("H.264");
        } else if (vc.contains("av1") || vc.contains("av01")) {
            out.add("AV1");
        } else if (vc.contains("vp9")) {
            out.add("VP9");
        } else if (vc.contains("mpeg4") || vc.contains("mp4v")) {
            out.add("MPEG4");
        }

        String ac = audioCodec == null ? "" : audioCodec.trim().toLowerCase(Locale.ROOT);
        if (ac.contains("eac3") || ac.contains("ec-3")) out.add("DD+");
        else if (ac.contains("ac3") || ac.contains("ac-3")) out.add("DOLBY AUDIO");
        else if (ac.contains("truehd")) out.add("TRUEHD");
        else if (ac.contains("dts-hd") || ac.contains("dtshd")) out.add("DTS-HD");
        else if (ac.contains("dts")) out.add("DTS");
        else if (ac.contains("flac")) out.add("FLAC");
        else if (ac.contains("opus")) out.add("OPUS");
        else if (ac.contains("aac") || ac.contains("mp4a")) out.add("AAC");
        else if (ac.contains("mp3")) out.add("MP3");

        String hw = hwdecCurrent == null ? "" : hwdecCurrent.trim().toLowerCase(Locale.ROOT);
        if (anime4kActive) {
            out.add("MPV Anime4K");
        } else if ("no".equals(hw)) {
            out.add("MPV 软解");
        } else {
            out.add("MPV 播放");
        }
        return out;
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final MpvOutputRefresh outputRefresh =
            new MpvOutputRefresh(main::post, this::refreshOutput);
    // DV5 can require a shader before the first frame. Never wait for a layout/size callback.
    private final MpvOutputRefresh colorRefresh =
            new MpvOutputRefresh(main::postAtFrontOfQueue, this::evaluateDolbyVisionDecodePipeline);
    private int deliveredWidth, deliveredHeight;
    private volatile long displayDrops = -1, decoderDrops = -1;
    private volatile long voDelayedFrames = 0;
    private volatile double estimatedVfFps = -1.0;
    private volatile boolean estimatedVfFpsKnown;
    private static final java.util.concurrent.ExecutorService FD_PROBE_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(
                    r -> {
                        Thread t = new Thread(r, "mpv-fd-probe");
                        t.setDaemon(true);
                        return t;
                    });
    private static final long FD_PROBE_INTERVAL_MS = 10_000L;
    private boolean voFallbackForcedToGpu;
    private volatile boolean surfaceVisible = true;
    private final VideoFreezeWatchdog freezeWatchdog = new VideoFreezeWatchdog();
    private final FdLeakWatchdog fdLeakWatchdog = new FdLeakWatchdog();
    private final java.util.concurrent.atomic.AtomicBoolean fdProbeInFlight =
            new java.util.concurrent.atomic.AtomicBoolean();
    private long fdProbeGeneration;
    private long lastFdProbeDispatchMs;
    private volatile int lastSampledOpenFds = -1;
    private final Runnable freezeWatchdogTick =
            new Runnable() {
                @Override
                public void run() {
                    if (released || !initialized || !prepared || paused) return;
                    boolean keepRunning = evaluateVideoFreezeWatchdog();
                    if (keepRunning && !released && initialized && prepared && !paused) {
                        maybeDispatchFdLeakProbe();
                        main.postDelayed(this, 2000L);
                    }
                }
            };
    private final AudioManager audio;
    private boolean nativeCreated;
    private boolean initialized;
    private boolean surfaceAttached;
    private boolean nativeSurfaceGlobalRefHeld;
    private Surface attachedSurface;
    private int lastSurfaceWidth;
    private int lastSurfaceHeight;
    private long surfaceReattachWindowUntilMs;
    private int aspectMode = VideoAspectPolicy.MODE_FIT;
    private boolean focusHeld;
    private boolean repeatOne;
    private boolean wantPlay;
    private float speed = 1.0f;
    private String configuredVo = "gpu";
    private String configuredHwdec = "mediacodec,mediacodec-copy";
    private boolean anime4kActive;
    private int motionInterpolationMode;
    private boolean motionInterpolationApplied;
    private String lastAppliedTscale = "";
    private double lastAppliedDisplayRefreshHz = 0.0;
    private volatile boolean surfaceFirstFrameReady;
    private volatile long lastInterpHealthCheckMs;
    private final InterpolationHealthGuard interpolationHealthGuard =
            new InterpolationHealthGuard();
    private final Runnable deferredInterpolationEnableTask =
            () -> {
                if (!this.released && this.initialized) {
                    syncMotionInterpolationRuntime();
                }
            };
    private boolean hdrToneMappingActive;
    private boolean hdrBrightBoostActive = true;
    private boolean sdrToHdrActive;
    private boolean autoDolbyTranscodeFixActive = true;
    private boolean manualVideoDoviTranscodeFix;
    private String anime4kShaderPath = "";
    private String sdrToHdrShaderPath = "";
    private String doviP5ShaderPath = "";
    private String doviP5ForceIptShaderPath = "";
    private String doviP5ForceIptSdrShaderPath = "";
    private String appliedGlslShaders = "";
    private volatile boolean doviP5ShaderActive;
    private volatile boolean prepared;
    private volatile boolean released;
    private volatile boolean paused = true;
    private volatile boolean pausedForCache;
    private volatile boolean eofReached;
    private volatile boolean eofObservedForLoad;
    private volatile boolean completionDispatched;
    private volatile long loadGeneration;
    private final java.util.concurrent.atomic.AtomicLong surfaceFrameCount =
            new java.util.concurrent.atomic.AtomicLong();
    private volatile int width;
    private volatile int height;
    private volatile double positionSec;
    private volatile int cacheEndMs;
    private volatile double durationSec;
    private final java.util.concurrent.atomic.AtomicReference<PendingSeek> pendingSeek =
            new java.util.concurrent.atomic.AtomicReference<>();
    private volatile String videoCodec = "";
    private volatile String audioCodec = "";
    private volatile String fileFormat = "";
    private volatile String videoGamma = "";
    private volatile String videoColorMatrix = "";
    private volatile String videoPrimaries = "";
    private volatile String videoColorLevels = "";
    private volatile String videoPixelFormat = "";
    private volatile String videoHwPixelFormat = "";
    private volatile double videoSigPeak = -1.0;
    private volatile int sourceVideoWidth;
    private volatile int sourceVideoHeight;
    private volatile double videoBitrateBps = -1.0;
    private volatile double audioBitrateBps = -1.0;
    private volatile double containerFps = -1.0;
    private volatile double avsyncSec = Double.NaN;
    private volatile int audioSampleRate = -1;
    private volatile int audioChannels = -1;
    private volatile String audioHrChannels = "";
    private volatile String currentAo = "";
    private volatile String currentVo = "";
    private volatile String audioOutFormat = "";
    private volatile int audioOutSampleRate = -1;
    private volatile int audioOutChannels = -1;
    private volatile String audioOutHrChannels = "";
    private volatile String audioFilters = "";
    private volatile double demuxerCacheDurationSec = -1.0;
    private volatile long demuxerCacheFwBytes = -1L;
    private volatile long demuxerCacheTotalBytes = -1L;
    private volatile long cacheSpeedBps = -1L;
    private volatile long mpvFileSizeBytes = -1L;
    private volatile int dolbyVisionProfile = -1;
    private volatile String hwdecCurrent = "";
    private boolean doviSwSwitched;
    private boolean brightToneMappingApplied;
    private boolean sdrTrackCheckedOnLoad;
    private boolean loadfileDispatched;
    private boolean pendingDoviKeyframeResync;
    private boolean pendingDoviDecoderReopen;
    private boolean autoSwitchedToSdrSibling;
    private Runnable deferredLoadTask;
    private long deferredLoadSerial;
    private static final long SURFACE_WAIT_FOR_LOAD_MS = 250L;
    private volatile String lastError = "";
    private volatile long prepareStarted;
    private volatile long firstFrameMs = -1;
    private Uri mediaUri;
    private Map<String, String> headers = Collections.emptyMap();
    private JSONObject options = new JSONObject();
    private OnPreparedListener preparedListener;
    private OnCompletionListener completionListener;
    private OnVideoSizeChangedListener sizeListener;
    private OnErrorListener errorListener;
    private OnHdrChangedListener hdrChangedListener;
    private OnTextTracksChangedListener textTracksChangedListener;
    private OnAudioTracksChangedListener audioTracksChangedListener;
    private SubtitleListener subtitleListener;

    private final AudioManager.OnAudioFocusChangeListener focusChange =
            change -> {
                if (released || !initialized) return;
                if (change == AudioManager.AUDIOFOCUS_LOSS
                        || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    pause();
                } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                    onMain(
                            () -> {
                                if (!released && initialized) MPVLib.setPropertyInt("volume", 25);
                                return null;
                            });
                } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                    onMain(
                            () -> {
                                if (!released && initialized) MPVLib.setPropertyInt("volume", 100);
                                return null;
                            });
                }
            };

    private final MPVLib.EventObserver observer =
            new MPVLib.EventObserver() {
                @Override
                public void eventProperty(String property) {
                    try {
                        if (released) return;
                        if ("demuxer-cache-time".equals(property)) {
                            cacheEndMs = 0;
                        } else if ("hwdec-current".equals(property)) {
                            hwdecCurrent = "";
                            colorRefresh.request();
                        } else if ("video-codec".equals(property)) {
                            videoCodec = "";
                        } else if ("audio-codec-name".equals(property)) {
                            audioCodec = "";
                        } else if ("file-format".equals(property)) {
                            fileFormat = "";
                        } else if ("video-params/gamma".equals(property)) {
                            videoGamma = "";
                        } else if ("video-params/colormatrix".equals(property)) {
                            videoColorMatrix = "";
                        } else if ("video-params/primaries".equals(property)) {
                            videoPrimaries = "";
                        } else if ("video-params/colorlevels".equals(property)) {
                            videoColorLevels = "";
                        } else if ("video-params/pixelformat".equals(property)) {
                            videoPixelFormat = "";
                        } else if ("video-params/hw-pixelformat".equals(property)) {
                            videoHwPixelFormat = "";
                        } else if ("video-params/sig-peak".equals(property)) {
                            videoSigPeak = -1.0;
                        } else if ("video-params/w".equals(property)) {
                            sourceVideoWidth = 0;
                        } else if ("video-params/h".equals(property)) {
                            sourceVideoHeight = 0;
                        } else if ("video-bitrate".equals(property)) {
                            videoBitrateBps = -1.0;
                        } else if ("audio-bitrate".equals(property)) {
                            audioBitrateBps = -1.0;
                        } else if ("container-fps".equals(property)) {
                            containerFps = -1.0;
                        } else if ("avsync".equals(property)) {
                            avsyncSec = Double.NaN;
                        } else if ("audio-params/samplerate".equals(property)) {
                            audioSampleRate = -1;
                        } else if ("audio-params/channel-count".equals(property)) {
                            audioChannels = -1;
                        } else if ("audio-params/hr-channels".equals(property)) {
                            audioHrChannels = "";
                        } else if ("current-ao".equals(property)) {
                            currentAo = "";
                        } else if ("current-vo".equals(property)) {
                            currentVo = "";
                        } else if ("audio-out-params/format".equals(property)) {
                            audioOutFormat = "";
                        } else if ("audio-out-params/samplerate".equals(property)) {
                            audioOutSampleRate = -1;
                        } else if ("audio-out-params/channel-count".equals(property)) {
                            audioOutChannels = -1;
                        } else if ("audio-out-params/hr-channels".equals(property)) {
                            audioOutHrChannels = "";
                        } else if ("af".equals(property)) {
                            audioFilters = "";
                        } else if ("demuxer-cache-duration".equals(property)) {
                            demuxerCacheDurationSec = -1.0;
                        } else if ("demuxer-cache-state/fw-bytes".equals(property)) {
                            demuxerCacheFwBytes = -1L;
                        } else if ("demuxer-cache-state/total-bytes".equals(property)) {
                            demuxerCacheTotalBytes = -1L;
                        } else if ("cache-speed".equals(property)) {
                            cacheSpeedBps = -1L;
                        } else if ("file-size".equals(property)) {
                            mpvFileSizeBytes = -1L;
                        } else if ("current-tracks/video/dolby-vision-profile".equals(property)) {
                            boolean wasHdr = isHdrVideo();
                            dolbyVisionProfile = -1;
                            colorRefresh.request();
                            boolean nowHdr = isHdrVideo();
                            if (nowHdr != wasHdr) {
                                notifyHdrChanged(nowHdr);
                            }
                        }
                    } catch (Throwable ignored) {
                        // Never allow Java exceptions to unwind into libplayer.so event_thread
                        // JNI, which lacks ExceptionCheck() and triggers ART SIGABRT.
                    }
                }

                @Override
                public void eventProperty(String property, long value) {
                    try {
                        if (released) return;
                        if ("dwidth".equals(property)) {
                            width = (int) Math.max(0L, value);
                            outputRefresh.request();
                        } else if ("dheight".equals(property)) {
                            height = (int) Math.max(0L, value);
                            outputRefresh.request();
                        } else if ("frame-drop-count".equals(property)) {
                            displayDrops = value;
                        } else if ("decoder-frame-drop-count".equals(property)) {
                            decoderDrops = value;
                        } else if ("vo-delayed-frame-count".equals(property)) {
                            voDelayedFrames = Math.max(0L, value);
                        } else if ("video-params/w".equals(property)) {
                            sourceVideoWidth = (int) Math.max(0L, value);
                        } else if ("video-params/h".equals(property)) {
                            sourceVideoHeight = (int) Math.max(0L, value);
                        } else if ("audio-params/samplerate".equals(property)) {
                            audioSampleRate = (int) value;
                        } else if ("audio-params/channel-count".equals(property)) {
                            audioChannels = (int) value;
                        } else if ("audio-out-params/samplerate".equals(property)) {
                            audioOutSampleRate = (int) value;
                        } else if ("audio-out-params/channel-count".equals(property)) {
                            audioOutChannels = (int) value;
                        } else if ("demuxer-cache-state/fw-bytes".equals(property)) {
                            demuxerCacheFwBytes = value;
                        } else if ("demuxer-cache-state/total-bytes".equals(property)) {
                            demuxerCacheTotalBytes = value;
                        } else if ("cache-speed".equals(property)) {
                            cacheSpeedBps = value;
                        } else if ("file-size".equals(property)) {
                            mpvFileSizeBytes = value;
                        } else if ("current-tracks/video/dolby-vision-profile".equals(property)) {
                            int nextProfile = (int) value;
                            boolean wasHdr = isHdrVideo();
                            dolbyVisionProfile = nextProfile;
                            colorRefresh.request();
                            boolean nowHdr = isHdrVideo();
                            if (nowHdr != wasHdr) {
                                notifyHdrChanged(nowHdr);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                public void eventProperty(String property, double value) {
                    try {
                        if (released) return;
                        if ("time-pos".equals(property) && value >= 0) {
                            positionSec = value;
                            PendingSeek ps = pendingSeek.get();
                            if (ps != null) {
                                long ageMs = SystemClock.elapsedRealtime() - ps.issuedAtMs;
                                if (Math.abs(value - ps.targetSec) <= 2.0 || ageMs > 5000L) {
                                    pendingSeek.compareAndSet(ps, null);
                                }
                            }
                            if (motionInterpolationApplied && prepared && !paused) {
                                long nowMs = SystemClock.elapsedRealtime();
                                if (nowMs - lastInterpHealthCheckMs >= 500L) {
                                    lastInterpHealthCheckMs = nowMs;
                                    final double snapPos = value;
                                    main.post(() -> checkInterpolationHealthOnMain(snapPos));
                                }
                            }
                        } else if ("estimated-vf-fps".equals(property) && !Double.isNaN(value)) {
                            estimatedVfFps = Math.max(0.0, value);
                            estimatedVfFpsKnown = true;
                        } else if ("container-fps".equals(property) && !Double.isNaN(value)) {
                            containerFps = value;
                            if (speed > 1.05f || motionInterpolationMode > INTERPOLATION_OFF) {
                                main.post(MpvPlayer.this::syncHighFpsSpeedTuning);
                            }
                        } else if ("video-bitrate".equals(property) && !Double.isNaN(value)) {
                            videoBitrateBps = value;
                        } else if ("audio-bitrate".equals(property) && !Double.isNaN(value)) {
                            audioBitrateBps = value;
                        } else if ("video-params/sig-peak".equals(property)
                                && !Double.isNaN(value)) {
                            videoSigPeak = value;
                        } else if ("avsync".equals(property) && !Double.isNaN(value)) {
                            avsyncSec = value;
                        } else if ("demuxer-cache-duration".equals(property)
                                && !Double.isNaN(value)) {
                            demuxerCacheDurationSec = value;
                        } else if ("demuxer-cache-time".equals(property)) {
                            cacheEndMs = HudBuffer.cacheEnd(value);
                        } else if ("duration".equals(property) && value > 0) {
                            durationSec = value;
                        }
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                public void eventProperty(String property, boolean value) {
                    try {
                        if (released) return;
                        if ("pause".equals(property)) {
                            paused = value;
                            final boolean isPaused = value;
                            main.post(
                                    () -> {
                                        if (released) return;
                                        if (isPaused) {
                                            main.removeCallbacks(freezeWatchdogTick);
                                            freezeWatchdog.resetStallWindow();
                                        } else if (prepared) {
                                            scheduleFreezeWatchdog();
                                        }
                                    });
                        } else if ("eof-reached".equals(property)) {
                            eofReached = value;
                            if (value && !released) {
                                eofObservedForLoad = true;
                                final long gen = loadGeneration;
                                main.post(() -> handleEofReached(gen));
                            }
                        } else if ("paused-for-cache".equals(property)) {
                            pausedForCache = value;
                            notifyBufferingChanged(value);
                        }
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                public void eventProperty(String property, String value) {
                    try {
                        if (released) return;
                        String text = value == null ? "" : value;
                        if ("video-codec".equals(property)) {
                            videoCodec = text;
                        } else if ("audio-codec-name".equals(property)) {
                            audioCodec = text;
                        } else if ("file-format".equals(property)) {
                            fileFormat = text;
                        } else if ("video-params/gamma".equals(property)) {
                            boolean wasHdr = isHdrVideo();
                            videoGamma = text;
                            outputRefresh.request();
                            if (isHdrTransferGamma(text)) {
                                colorRefresh.request();
                            }
                            boolean nowHdr = isHdrVideo();
                            if (nowHdr != wasHdr) {
                                notifyHdrChanged(nowHdr);
                            }
                        } else if ("video-params/colormatrix".equals(property)) {
                            boolean wasHdr = isHdrVideo();
                            videoColorMatrix = text;
                            colorRefresh.request();
                            boolean nowHdr = isHdrVideo();
                            if (nowHdr != wasHdr) {
                                notifyHdrChanged(nowHdr);
                            }
                        } else if ("video-params/primaries".equals(property)) {
                            videoPrimaries = text;
                            outputRefresh.request();
                        } else if ("video-params/colorlevels".equals(property)) {
                            videoColorLevels = text;
                            outputRefresh.request();
                        } else if ("video-params/pixelformat".equals(property)) {
                            videoPixelFormat = text;
                            outputRefresh.request();
                        } else if ("video-params/hw-pixelformat".equals(property)) {
                            videoHwPixelFormat = text;
                        } else if ("audio-params/hr-channels".equals(property)) {
                            audioHrChannels = text;
                        } else if ("current-ao".equals(property)) {
                            currentAo = text;
                        } else if ("current-vo".equals(property)) {
                            currentVo = text;
                        } else if ("audio-out-params/format".equals(property)) {
                            audioOutFormat = text;
                        } else if ("audio-out-params/hr-channels".equals(property)) {
                            audioOutHrChannels = text;
                        } else if ("af".equals(property)) {
                            audioFilters = text;
                        } else if ("hwdec-current".equals(property)) {
                            hwdecCurrent = text;
                            colorRefresh.request();
                            if (motionInterpolationMode > INTERPOLATION_OFF) {
                                main.post(MpvPlayer.this::syncMotionInterpolationRuntime);
                            }
                        } else if ("sub-text".equals(property)) {
                            final SubtitleListener listener = subtitleListener;
                            if (listener != null) {
                                main.post(
                                        () -> {
                                            if (!released) listener.text(text);
                                        });
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                public void event(int eventId) {
                    try {
                        if (released) return;
                        if (eventId == MPVLib.MPV_EVENT_FILE_LOADED) {
                            main.post(MpvPlayer.this::handleFileLoaded);
                        } else if (eventId == MPVLib.MPV_EVENT_VIDEO_RECONFIG) {
                            outputRefresh.request();
                        } else if (eventId == MPVLib.MPV_EVENT_END_FILE) {
                            final long snapGen = loadGeneration;
                            final boolean snapEof = eofReached || eofObservedForLoad;
                            final double snapPos = positionSec;
                            final double snapDur = durationSec;
                            main.post(() -> handleEndFile(snapGen, snapEof, snapPos, snapDur));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };

    public MpvPlayer(Context host) {
        super(host, false);
        this.context = host.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(Prefs.FILE, 0);
        this.audio = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
        if (!isAvailable()) {
            throw new IllegalStateException("libmpv native library unavailable");
        }
        onMain(
                () -> {
                    if (activeInstance != null && activeInstance != MpvPlayer.this) {
                        activeInstance.releaseInternal();
                    }
                    activeInstance = MpvPlayer.this;
                    initNativeMpv();
                    return null;
                });
    }

    private int remoteBufferSeconds = 30;
    private int remoteMaxBufferBytes = 64 * 1024 * 1024;
    private int remoteBackBufferBytes = 16 * 1024 * 1024;
    private volatile int subSize = 45;
    private volatile int subBottomDp = 24;
    private volatile int subStylePreset = 0;
    private volatile int subWeight = 50;
    private volatile int subOffsetX = 0;
    private volatile int lastAppliedSubSize = Integer.MIN_VALUE;
    private volatile int lastAppliedSubBottom = Integer.MIN_VALUE;
    private volatile int lastAppliedSubPreset = Integer.MIN_VALUE;
    private volatile int lastAppliedSubWeight = Integer.MIN_VALUE;
    private volatile int lastAppliedSubOffsetX = Integer.MIN_VALUE;

    static Map<String, String> buildMpvSubtitleOptions(
            int size, int bottomDp, int stylePreset, int weight, int offsetX) {
        int clampedSize = Prefs.clampSubtitleSize(size);
        int clampedBottom = Prefs.clampSubtitleBottom(bottomDp);
        int clampedPreset = Prefs.clampSubtitleStyle(stylePreset);
        int clampedWeight = Prefs.clampSubtitleWeight(weight);
        int clampedOffsetX = Prefs.clampSubtitleOffsetX(offsetX);

        double subScale = Math.max(0.55, Math.min(1.60, clampedSize / 45.0));
        // Cap sub-pos <= 100 so bottom subtitle lines are never clipped off 16:9 screens.
        // Monotonic across 0..180dp: 0dp -> 100, 24dp -> 91, 110dp -> 60, 180dp -> 35.
        int subPos = Math.max(35, Math.min(100, Math.round(100f - clampedBottom * 0.36f)));
        int fgArgb = SubtitleOverlayView.STYLE_COLORS[clampedPreset];
        String subColor = String.format(Locale.US, "#FF%06X", fgArgb & 0xFFFFFF);
        boolean boxBg = clampedPreset == 5 || clampedPreset == 6;
        boolean shadowOnly = clampedPreset == 7;
        // Note: in libmpv 0.39, sub-shadow-color is an alias of sub-back-color.
        // Set sub-border-style + sub-back-color once without emitting sub-shadow-color.
        String subBorderStyle = boxBg ? "background-box" : "outline-and-shadow";
        String subBackColor = boxBg ? "#88000000" : (shadowOnly ? "#DD000000" : "#00000000");
        String subBorderColor =
                shadowOnly ? "#00000000" : (clampedWeight < 30 ? "#CC000000" : "#F2000000");
        double borderSize = shadowOnly ? 0.0 : (1.2 + (clampedWeight / 100.0) * 3.0);
        String subShadowOffset = shadowOnly ? "3.0" : "0.0";
        String subBold = clampedWeight >= 55 ? "yes" : "no";

        // Always keep sub-ass-override=scale so ASS typesetting/positioning stays intact,
        // and apply explicit style overrides via sub-ass-style-overrides when customized.
        StringBuilder assStyleOv = new StringBuilder();
        if (clampedPreset != 0 || clampedWeight != 50) {
            int r = (fgArgb >> 16) & 0xFF;
            int g = (fgArgb >> 8) & 0xFF;
            int b = fgArgb & 0xFF;
            assStyleOv.append(String.format(Locale.US, "PrimaryColour=&H00%02X%02X%02X", b, g, r));
            assStyleOv.append(",Bold=").append(clampedWeight >= 55 ? "1" : "0");
            if (boxBg) {
                assStyleOv.append(",BorderStyle=3,BackColour=&H77000000");
            } else if (shadowOnly) {
                assStyleOv.append(",BorderStyle=1,Outline=0,Shadow=3,BackColour=&H22000000");
            } else {
                assStyleOv.append(
                        String.format(Locale.US, ",BorderStyle=1,Outline=%.1f", borderSize));
            }
        }

        String alignX;
        int marginX;
        if (clampedOffsetX < -30) {
            alignX = "left";
            // Monotonic leftward travel: -31 -> 97px, -100 -> 0px from left edge.
            marginX = Math.max(0, Math.round((100 + clampedOffsetX) * 1.4f));
        } else if (clampedOffsetX > 30) {
            alignX = "right";
            // Monotonic rightward travel: +31 -> 97px, +100 -> 0px from right edge.
            marginX = Math.max(0, Math.round((100 - clampedOffsetX) * 1.4f));
        } else {
            alignX = "center";
            marginX = 25;
        }

        Map<String, String> out = new LinkedHashMap<>();
        out.put("sub-scale", String.format(Locale.US, "%.2f", subScale));
        out.put("sub-scale-by-window", "yes");
        out.put("sub-use-margins", "yes");
        out.put("sub-pos", String.valueOf(subPos));
        out.put("sub-color", subColor);
        out.put("sub-border-style", subBorderStyle);
        out.put("sub-back-color", subBackColor);
        out.put("sub-border-color", subBorderColor);
        out.put("sub-border-size", String.format(Locale.US, "%.1f", borderSize));
        out.put("sub-shadow-offset", subShadowOffset);
        out.put("sub-bold", subBold);
        out.put("sub-ass-override", "scale");
        out.put("sub-ass-style-overrides", assStyleOv.toString());
        out.put("sub-align-x", alignX);
        out.put("sub-margin-x", String.valueOf(marginX));
        return out;
    }

    private void applyMpvSubtitlePropsLocked() {
        if (released || !initialized) return;
        if (lastAppliedSubSize == subSize
                && lastAppliedSubBottom == subBottomDp
                && lastAppliedSubPreset == subStylePreset
                && lastAppliedSubWeight == subWeight
                && lastAppliedSubOffsetX == subOffsetX) {
            return;
        }
        Map<String, String> opts =
                buildMpvSubtitleOptions(
                        subSize, subBottomDp, subStylePreset, subWeight, subOffsetX);
        for (Map.Entry<String, String> entry : opts.entrySet()) {
            try {
                MPVLib.setPropertyString(entry.getKey(), entry.getValue());
            } catch (Throwable ignored) {
            }
        }
        lastAppliedSubSize = subSize;
        lastAppliedSubBottom = subBottomDp;
        lastAppliedSubPreset = subStylePreset;
        lastAppliedSubWeight = subWeight;
        lastAppliedSubOffsetX = subOffsetX;
    }

    private void initNativeMpv() {
        int decoderMode = prefs.getInt(Prefs.DECODER_MODE, 0);
        anime4kActive = prefs.getBoolean(Prefs.ANIME4K_ENABLED, false);
        SharedPreferences mobileSp = context.getSharedPreferences(Prefs.MOBILE_FILE, 0);
        motionInterpolationMode =
                Prefs.clampMotionInterpolationMode(
                        mobileSp.getInt(Prefs.MOTION_INTERPOLATION_MODE, INTERPOLATION_OFF));
        hdrBrightBoostActive = mobileSp.getBoolean(Prefs.HDR_BRIGHT_BOOST, true);
        sdrToHdrActive = mobileSp.getBoolean(Prefs.SDR_TO_HDR_ENABLED, false);
        autoDolbyTranscodeFixActive = mobileSp.getBoolean(Prefs.DOLBY_TRANSCODE_COLOR_FIX, true);
        motionInterpolationApplied = false;
        lastAppliedTscale = "";
        hdrToneMappingActive = prefs.getBoolean(Prefs.HDR_TONE_MAPPING, true);
        boolean eglHdrPassthrough = supportsAndroidEglHdrPassthrough();
        boolean is64Bit = is64BitProcess();
        String unsafeCsv = prefs.getString(Prefs.MPV_UNSAFE_DIRECT_CODECS, "");
        voFallbackForcedToGpu = isCurrentDeviceUnsafeGpuNextMali() || processObservedGpuNextFdLeak;
        configuredVo =
                resolveEffectiveVoForPipeline(
                        isCurrentDeviceUnsafeGpuNextMali(),
                        voFallbackForcedToGpu,
                        isBundledLibplaceboSyncLeakVulnerable(),
                        false,
                        anime4kActive,
                        hdrToneMappingActive,
                        false);
        if (voFallbackForcedToGpu) {
            AppLog.i(
                    "MpvPlayer",
                    "GPU-next guard active; forcing vo=gpu to prevent native GLES driver crash / FD"
                            + " leak");
        } else if (isBundledLibplaceboSyncLeakVulnerable() && isCurrentDeviceAdrenoOpenGl()) {
            AppLog.i(
                    "MpvPlayer",
                    "Adreno OpenGL ES sync_file guard active; keeping non-DV5 pipelines on vo=gpu"
                            + " (BT.2390 HDR & Anime4K intact)");
        }
        configuredHwdec =
                selectInitialHwdecMode(
                        decoderMode,
                        anime4kActive || sdrToHdrActive,
                        hdrToneMappingActive,
                        false,
                        unsafeCsv,
                        "",
                        motionInterpolationMode > INTERPOLATION_OFF);
        int bufferSeconds = Math.max(15, Math.min(60, prefs.getInt(Prefs.BUFFER_SECONDS, 30)));
        int maxBytes = mpvBufferBytes(Runtime.getRuntime().maxMemory(), is64Bit);
        int backBytes = Math.min(16 * 1024 * 1024, maxBytes / 4);
        remoteBufferSeconds = bufferSeconds;
        remoteMaxBufferBytes = maxBytes;
        remoteBackBufferBytes = backBytes;
        File shader = anime4kActive ? extractAnime4kShader(context) : null;
        anime4kShaderPath = shader != null && shader.isFile() ? shader.getAbsolutePath() : "";
        File doviShader = extractDolbyVisionP5Shader(context);
        doviP5ShaderPath =
                doviShader != null && doviShader.isFile() ? doviShader.getAbsolutePath() : "";
        File doviForceShader = extractDolbyVisionP5ForceIptShader(context);
        doviP5ForceIptShaderPath =
                doviForceShader != null && doviForceShader.isFile()
                        ? doviForceShader.getAbsolutePath()
                        : "";
        File doviForceSdrShader = extractDolbyVisionP5ForceIptSdrShader(context);
        doviP5ForceIptSdrShaderPath =
                doviForceSdrShader != null && doviForceSdrShader.isFile()
                        ? doviForceSdrShader.getAbsolutePath()
                        : "";
        File sdrHdrShader = extractSdrToHdrShader(context);
        sdrToHdrShaderPath =
                sdrHdrShader != null && sdrHdrShader.isFile()
                        ? sdrHdrShader.getAbsolutePath()
                        : "";
        appliedGlslShaders = "";
        doviP5ShaderActive = false;

        synchronized (MPV_NATIVE_LOCK) {
            MPVLib.create(context);
            nativeCreated = true;
        }
        try {
            // Start with vo=null until an Android Surface is attached; enabling gpu/gpu-next with
            // wid=0 before attachSurface() can trigger EGL/libplacebo aborts on Mali/Adreno
            // drivers.
            MPVLib.setOptionString("vo", "null");
            MPVLib.setOptionString("gpu-context", "android");
            MPVLib.setOptionString("opengl-es", "yes");
            // Use 16-bit half-float FBOs (GL_RGBA16F, mandatory in GLES 3.0+) so paused-frame VO
            // redraw caches, temporal interpolation frame rings, and Dolby Vision / HDR10 linear
            // light passes preserve full dynamic range & shadow precision without 8-bit solarized
            // quantization, while clamping negative filter weights + disabling direct DMA rendering
            // to prevent NaN/stride-padding speckles on Adreno/Mali GPUs.
            MPVLib.setOptionString("fbo-format", "rgba16f");
            MPVLib.setOptionString("vd-lavc-dr", "no");
            MPVLib.setOptionString("background-color", "#FF000000");
            MPVLib.setOptionString("dither", "no");
            MPVLib.setOptionString("scale", "bilinear");
            MPVLib.setOptionString("cscale", "bilinear");
            MPVLib.setOptionString("scale-clamp", "1.0");
            MPVLib.setOptionString("cscale-clamp", "1.0");
            MPVLib.setOptionString("dscale-clamp", "1.0");
            MPVLib.setOptionString("scale-antiring", "1.0");
            MPVLib.setOptionString("cscale-antiring", "1.0");
            MPVLib.setOptionString("tscale-clamp", "1.0");
            MPVLib.setOptionString("tscale-antiring", "1.0");
            MPVLib.setOptionString("ao", "audiotrack,opensles");
            MPVLib.setOptionString("hwdec", configuredHwdec);
            MPVLib.setOptionString(
                    "hwdec-codecs", motionInterpolationMode > INTERPOLATION_OFF ? "" : "all");
            MPVLib.setOptionString("blend-subtitles", "no");
            MPVLib.setOptionString("vd-lavc-threads", resolveLavcDecodeThreads(is64Bit));
            MPVLib.setOptionString("cache", "yes");
            MPVLib.setOptionString("cache-pause", "yes");
            MPVLib.setOptionString("cache-pause-initial", "no");
            MPVLib.setOptionString("cache-pause-wait", "0.35");
            MPVLib.setOptionString("demuxer-lavf-probesize", "5242880");
            MPVLib.setOptionString("demuxer-lavf-analyzeduration", "3.0");
            MPVLib.setOptionString("demuxer-max-bytes", String.valueOf(maxBytes));
            MPVLib.setOptionString("demuxer-max-back-bytes", String.valueOf(backBytes));
            MPVLib.setOptionString("demuxer-readahead-secs", String.valueOf(bufferSeconds));
            MPVLib.setOptionString("network-timeout", "20");
            MPVLib.setOptionString("hls-bitrate", "max");
            MPVLib.setOptionString("deinterlace", "auto");
            MPVLib.setOptionString("framedrop", "vo");
            MPVLib.setOptionString("hr-seek", "no");
            MPVLib.setOptionString("hr-seek-framedrop", "yes");
            MPVLib.setOptionString("sub-auto", "no");
            MPVLib.setOptionString("sub-ass", "yes");
            MPVLib.setOptionString("sub-codepage", "utf8:gb18030");
            MPVLib.setOptionString("embeddedfonts", "yes");
            MPVLib.setOptionString("sub-font-size", "44");
            subSize = Prefs.clampSubtitleSize(prefs.getInt(Prefs.SUBTITLE_SIZE, 45));
            subBottomDp = Prefs.clampSubtitleBottom(prefs.getInt(Prefs.SUBTITLE_BOTTOM, 24));
            subStylePreset = Prefs.clampSubtitleStyle(prefs.getInt(Prefs.SUBTITLE_STYLE, 0));
            subWeight = Prefs.clampSubtitleWeight(prefs.getInt(Prefs.SUBTITLE_WEIGHT, 50));
            subOffsetX = Prefs.clampSubtitleOffsetX(prefs.getInt(Prefs.SUBTITLE_OFFSET_X, 0));
            for (Map.Entry<String, String> subOpt :
                    buildMpvSubtitleOptions(
                                    subSize, subBottomDp, subStylePreset, subWeight, subOffsetX)
                            .entrySet()) {
                try {
                    MPVLib.setOptionString(subOpt.getKey(), subOpt.getValue());
                } catch (Throwable ignored) {
                }
            }
            lastAppliedSubSize = subSize;
            lastAppliedSubBottom = subBottomDp;
            lastAppliedSubPreset = subStylePreset;
            lastAppliedSubWeight = subWeight;
            lastAppliedSubOffsetX = subOffsetX;
            File mpvFontCfgDir = prepareMpvFontConfigDir(context);
            if (mpvFontCfgDir != null) {
                // libmpv defaults config=no, causing mp_init_paths() to wipe config-dir to "" so
                // subfont.ttf is never loaded. Enable config=yes (with load-scripts=no) BEFORE
                // config-dir so libass binds config-dir/subfont.ttf and sub-fonts-dir reliably.
                MPVLib.setOptionString("config", "yes");
                MPVLib.setOptionString("load-scripts", "no");
                MPVLib.setOptionString("config-dir", mpvFontCfgDir.getAbsolutePath());
                File mpvFontsSubDir = new File(mpvFontCfgDir, "fonts");
                if (mpvFontsSubDir.isDirectory()) {
                    MPVLib.setOptionString("sub-fonts-dir", mpvFontsSubDir.getAbsolutePath());
                }
                String subFont = lastPreparedSubFontFamily;
                if (subFont != null && !subFont.isEmpty()) {
                    MPVLib.setOptionString("sub-font", subFont);
                }
            }
            // Keep the final frame open on natural EOF so libmpv deterministically emits
            // eof-reached=true instead of tearing down to idle before Java's async END_FILE
            // handler runs (which previously raced eofReached back to false and misclassified
            // natural EOF as MPV_STREAM_INTERRUPTED, replaying the same episode from 00:00).
            MPVLib.setOptionString("keep-open", "yes");
            MPVLib.setOptionString("idle", "yes");
            MPVLib.setOptionString("ytdl", "no");
            MPVLib.setOptionString("force-window", "no");
            MPVLib.setOptionString("save-position-on-quit", "no");
            MPVLib.setOptionString("volume-max", "200");
            MPVLib.setOptionString("pause", "yes");
            aspectMode = VideoAspectPolicy.clampMode(prefs.getInt(Prefs.ASPECT, 0));
            VideoAspectPolicy.MpvProps initAspect = VideoAspectPolicy.mpvPropsForMode(aspectMode);
            MPVLib.setOptionString("keepaspect", initAspect.keepAspect);
            MPVLib.setOptionString("video-aspect-override", initAspect.videoAspectOverride);
            MPVLib.setOptionString("panscan", String.valueOf(initAspect.panscan));
            // Android gpu-context=android + opengl-es=yes renders into an sRGB EGL swapchain
            // (no EGL_EXT_gl_colorspace_bt2020_pq). Always disable target-colorspace-hint and
            // GLES compute-shader peak detection so libplacebo executes accurate Dolby Vision RPU
            // reshaping and HDR->SDR tone-mapping instead of outputting raw unmapped PQ/BT.2020.
            MPVLib.setOptionString(
                    "target-colorspace-hint", resolveTargetColorspaceHint(eglHdrPassthrough));
            MPVLib.setOptionString("hdr-compute-peak", resolveHdrComputePeak(is64Bit));
            if (hdrToneMappingActive) {
                MPVLib.setOptionString("target-prim", "bt.709");
                MPVLib.setOptionString("target-trc", "srgb");
                if (hdrBrightBoostActive) {
                    MPVLib.setOptionString("target-peak", "135");
                    MPVLib.setOptionString("tone-mapping-max-boost", "1.8");
                } else {
                    MPVLib.setOptionString("target-peak", "203");
                }
                MPVLib.setOptionString("tone-mapping", "bt.2390");
                MPVLib.setOptionString("gamut-mapping-mode", "auto");
            }
            brightToneMappingApplied = hdrToneMappingActive;
            if (anime4kActive && !anime4kShaderPath.isEmpty()) {
                MPVLib.setOptionString("glsl-shaders", anime4kShaderPath);
                appliedGlslShaders = anime4kShaderPath;
                MPVLib.setOptionString("scale", "bilinear");
                MPVLib.setOptionString("cscale", "bilinear");
                MPVLib.setOptionString("dscale", "mitchell");
            }
            // Always boot on video-sync=audio + interpolation=no while vo=null (no Surface yet).
            // Temporal interpolation engages strictly AFTER the Android Surface renders its first
            // real video frame, using the device's actual display refresh rate instead of hardcoded
            // 60Hz (prevents vo=null clock racing, 90/120Hz fast-forward, and spurious EOF loops).
            MPVLib.setOptionString("video-sync", "audio");
            MPVLib.setOptionString("interpolation", "no");
            if (motionInterpolationMode > INTERPOLATION_OFF) {
                String tscale = resolveInterpolationTscale(motionInterpolationMode);
                if (!tscale.isEmpty()) {
                    MPVLib.setOptionString("tscale", tscale);
                    lastAppliedTscale = tscale;
                }
            }
            motionInterpolationApplied = false;
            MPVLib.init();
            initialized = true;
            MPVLib.addObserver(observer);
            MPVLib.observeProperty("time-pos", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("demuxer-cache-time", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("duration", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("pause", MPVLib.MPV_FORMAT_FLAG);
            MPVLib.observeProperty("paused-for-cache", MPVLib.MPV_FORMAT_FLAG);
            MPVLib.observeProperty("eof-reached", MPVLib.MPV_FORMAT_FLAG);
            MPVLib.observeProperty("frame-drop-count", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("decoder-frame-drop-count", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("vo-delayed-frame-count", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("estimated-vf-fps", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("dwidth", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("dheight", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("video-codec", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("audio-codec-name", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("file-format", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("video-params/gamma", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("video-params/colormatrix", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("video-params/primaries", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("video-params/colorlevels", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("video-params/pixelformat", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("video-params/hw-pixelformat", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("video-params/sig-peak", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("video-params/w", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("video-params/h", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("video-bitrate", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("audio-bitrate", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("container-fps", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("avsync", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("audio-params/samplerate", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("audio-params/channel-count", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("audio-params/hr-channels", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("current-ao", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("current-vo", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("audio-out-params/format", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("audio-out-params/samplerate", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("audio-out-params/channel-count", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("audio-out-params/hr-channels", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("af", MPVLib.MPV_FORMAT_STRING);
            MPVLib.observeProperty("demuxer-cache-duration", MPVLib.MPV_FORMAT_DOUBLE);
            MPVLib.observeProperty("demuxer-cache-state/fw-bytes", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("demuxer-cache-state/total-bytes", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("cache-speed", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("file-size", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty(
                    "current-tracks/video/dolby-vision-profile", MPVLib.MPV_FORMAT_INT64);
            MPVLib.observeProperty("hwdec-current", MPVLib.MPV_FORMAT_STRING);
            // Do NOT observe "sub-text" as MPV_FORMAT_STRING: libmpv renders subtitles natively
            // on GPU, and prebuilt libplayer.so passes MPV_FORMAT_STRING property changes straight
            // to JNI NewStringUTF() without Modified-UTF-8 validation or ExceptionCheck(), so any
            // malformed UTF-8 or non-BMP subtitle cue can trigger an immediate ART SIGABRT.
        } catch (Throwable error) {
            releaseInternal();
            if (error instanceof RuntimeException) throw (RuntimeException) error;
            throw new IllegalStateException("MPV initialization failed", error);
        }
    }

    private static final String[] ANDROID_CJK_FONT_CANDIDATES = {
        "/system/fonts/NotoSansCJK-Regular.ttc",
        "/product/fonts/NotoSansCJK-Regular.ttc",
        "/system/fonts/NotoSerifCJK-Regular.ttc",
        "/system/fonts/NotoSansSC-Regular.otf",
        "/system/fonts/NotoSansHans-Regular.otf",
        "/system/fonts/DroidSansFallbackFull.ttf",
        "/system/fonts/DroidSansFallback.ttf",
        "/system/fonts/MiSansVF.ttf",
        "/system/fonts/MiSans-Regular.ttf",
        "/system/fonts/MiLanProVF.ttf",
        "/product/fonts/MiSansVF.ttf",
        "/product/fonts/MiSans-Regular.ttf",
        "/system/fonts/HarmonyOS_Sans_SC_Regular.ttf",
        "/system/fonts/HarmonyOS_Sans_SC.ttf",
        "/system/fonts/HwChinese-Regular.ttf",
        "/system/fonts/HonorsansCN-Regular.ttf",
        "/system/fonts/HonorSansCN-VF.ttf",
        "/product/fonts/HarmonyOS_Sans_SC_Regular.ttf",
        "/product/fonts/HonorSansCN-VF.ttf",
        "/system/fonts/OPPOSans-Regular.ttf",
        "/system/fonts/OPPOSans-Medium.ttf",
        "/system/fonts/OplusSans3-Regular.ttf",
        "/system/fonts/OnePlusSans3-Regular.ttf",
        "/product/fonts/OplusSans3-Regular.ttf",
        "/product/fonts/OPPOSans-Regular.ttf",
        "/system/fonts/vivoSansSCVF.ttf",
        "/system/fonts/VivoFont.ttf",
        "/product/fonts/vivoSansSCVF.ttf",
        "/system/fonts/SamsungOneChinese-Regular.ttf",
        "/system/fonts/SEC-CJK-Regular.ttc",
        "/system/fonts/FlymeSans-Regular.ttf"
    };

    private static final String[] ANDROID_FONT_SEARCH_DIRS = {
        "/system/fonts", "/product/fonts", "/system_ext/fonts"
    };

    private static volatile String lastPreparedSubFontFamily = "sans-serif";

    private static final long MIN_CJK_FONT_SCAN_BYTES = 1024L * 1024L;
    private static final java.util.regex.Pattern CJK_LOCALE_TOKEN_PATTERN =
            java.util.regex.Pattern.compile("(^|[-_.])(sc|cn|tc|hk|tw)(vf)?([-_.]|$)");

    static boolean isLikelyCjkFontFileName(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.trim().toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".ttc") || lower.endsWith(".ttf") || lower.endsWith(".otf"))) {
            return false;
        }
        if (lower.contains("emoji")
                || lower.contains("symbol")
                || lower.contains("math")
                || lower.contains("braille")
                || lower.contains("clock")
                || lower.contains("number")
                || lower.contains("mono")
                || lower.contains("roboto")
                || lower.contains("carrois")
                || lower.contains("gothicsc")
                || lower.contains("smallcaps")
                || lower.equals("droidsans.ttf")
                || lower.equals("droidsans-bold.ttf")
                || lower.contains("droidserif")
                || lower.contains("color")) {
            return false;
        }
        return lower.contains("cjk")
                || lower.contains("hans")
                || lower.contains("hant")
                || lower.contains("chinese")
                || lower.contains("notosanssc")
                || lower.contains("notoserifsc")
                || lower.contains("misans")
                || lower.contains("milan")
                || lower.contains("harmonyos")
                || lower.contains("hwchinese")
                || lower.contains("honorsans")
                || lower.contains("opposans")
                || lower.contains("oplussans")
                || lower.contains("oneplussans")
                || lower.contains("vivosans")
                || lower.contains("vivofont")
                || lower.contains("flymesans")
                || lower.contains("sourcehan")
                || lower.contains("pingfang")
                || lower.contains("heiti")
                || lower.contains("songti")
                || lower.contains("fallback")
                || CJK_LOCALE_TOKEN_PATTERN.matcher(lower).find();
    }

    /**
     * Pure-JVM CJK font resolver checking pinned Android/OEM paths first, then dynamically scanning
     * {@code /system/fonts}, {@code /product/fonts}, and {@code /system_ext/fonts} without ever
     * falling back to Latin-only {@code Roboto-Regular.ttf} or Latin Small Caps fonts like {@code
     * CarroisGothicSC-Regular.ttf}.
     */
    static File findBestSystemCjkFont(File[] searchDirs, String[] explicitCandidates) {
        if (explicitCandidates != null) {
            for (String path : explicitCandidates) {
                if (path == null || path.isEmpty()) continue;
                File candidate = new File(path);
                if (candidate.isFile() && candidate.canRead() && candidate.length() > 0L) {
                    return candidate;
                }
            }
        }
        if (searchDirs == null) return null;
        File best = null;
        int bestScore = Integer.MIN_VALUE;
        for (File dir : searchDirs) {
            if (dir == null || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f == null
                        || !f.isFile()
                        || !f.canRead()
                        || f.length() < MIN_CJK_FONT_SCAN_BYTES) {
                    continue;
                }
                String name = f.getName();
                if (!isLikelyCjkFontFileName(name)) continue;
                String lower = name.toLowerCase(Locale.ROOT);
                int score = 0;
                if (lower.contains("notosanscjk") || lower.contains("notosanssc")) score += 60;
                else if (lower.contains("cjk")
                        || lower.contains("hans")
                        || lower.contains("chinese")) score += 45;
                else if (lower.contains("harmonyos")
                        || lower.contains("misans")
                        || lower.contains("honorsans")
                        || lower.contains("opposans")
                        || lower.contains("oplussans")
                        || lower.contains("vivosans")) score += 40;
                else if (lower.contains("fallback")) score += 25;
                if (lower.contains("regular") || lower.contains("vf")) score += 20;
                if (lower.contains("bold") || lower.contains("thin") || lower.contains("light"))
                    score -= 10;
                if (lower.contains("serif")) score -= 8;
                if (f.length() >= 1024L * 1024L) score += 15;
                if (score > bestScore
                        || (score == bestScore && best != null && f.length() > best.length())) {
                    best = f;
                    bestScore = score;
                }
            }
        }
        if (best != null) {
            return best;
        }
        // Final fallback: on custom OEM ROMs whose Chinese system font uses an unfamiliar name,
        // pick the largest non-emoji/non-Roboto font >= 3 MB (Latin-only fonts are < 1 MB).
        File largestCjkCandidate = null;
        for (File dir : searchDirs) {
            if (dir == null || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f == null || !f.isFile() || !f.canRead() || f.length() < 3L * 1024L * 1024L) {
                    continue;
                }
                String lower = f.getName().toLowerCase(Locale.ROOT);
                if (!(lower.endsWith(".ttc") || lower.endsWith(".ttf") || lower.endsWith(".otf"))) {
                    continue;
                }
                if (lower.contains("emoji")
                        || lower.contains("color")
                        || lower.contains("symbol")
                        || lower.contains("roboto")) {
                    continue;
                }
                if (largestCjkCandidate == null || f.length() > largestCjkCandidate.length()) {
                    largestCjkCandidate = f;
                }
            }
        }
        return largestCjkCandidate;
    }

    static String resolveSubFontFamily(File fontFile) {
        if (fontFile == null) return "sans-serif";
        String lower = fontFile.getName().toLowerCase(Locale.ROOT);
        if (lower.contains("notosanscjk") || lower.contains("notosanshans")) {
            return "Noto Sans CJK SC";
        }
        if (lower.contains("notoserifcjk")) return "Noto Serif CJK SC";
        if (lower.contains("notosanssc")) return "Noto Sans SC";
        if (lower.contains("misans")) return "MiSans";
        if (lower.contains("milan")) return "MiLanPro";
        if (lower.contains("harmonyos")) return "HarmonyOS Sans SC";
        if (lower.contains("honorsans")) return "Honor Sans CN";
        if (lower.contains("opposans")) return "OPPOSans";
        if (lower.contains("oplussans")) return "OplusSans 3.0";
        if (lower.contains("oneplussans")) return "OnePlus Sans 3.0";
        if (lower.contains("vivosans") || lower.contains("vivofont")) return "vivo Sans";
        if (lower.contains("droidsansfallback")) return "Droid Sans Fallback";
        return "sans-serif";
    }

    /**
     * Prepares a lightweight {@code config-dir} + {@code sub-fonts-dir} backed by symlinks to the
     * device's CJK system font so {@code libmpv}/{@code libass} (compiled without fontconfig on
     * Android) always has full Chinese/Latin glyph coverage for external SRT/ASS/VTT subtitles
     * without copying 30+ MB font files or scanning all of {@code /system/fonts}.
     */
    private static File prepareMpvFontConfigDir(Context context) {
        if (context == null) return null;
        try {
            File cfgDir = new File(context.getCacheDir(), "mpv_font_cfg");
            File fontsDir = new File(cfgDir, "fonts");
            if (!fontsDir.isDirectory() && !fontsDir.mkdirs() && !fontsDir.isDirectory()) {
                return null;
            }
            File[] searchDirs = new File[ANDROID_FONT_SEARCH_DIRS.length];
            for (int i = 0; i < ANDROID_FONT_SEARCH_DIRS.length; i++) {
                searchDirs[i] = new File(ANDROID_FONT_SEARCH_DIRS[i]);
            }
            File cjkFont = findBestSystemCjkFont(searchDirs, ANDROID_CJK_FONT_CANDIDATES);
            if (cjkFont == null) return null;
            lastPreparedSubFontFamily = resolveSubFontFamily(cjkFont);
            // Prune stale font links left behind by older app versions or ROM updates.
            File[] existingFontLinks = fontsDir.listFiles();
            if (existingFontLinks != null) {
                for (File oldLink : existingFontLinks) {
                    if (oldLink != null && !cjkFont.getName().equals(oldLink.getName())) {
                        oldLink.delete();
                    }
                }
            }
            boolean subfontLinked = ensureSymlink(cjkFont, new File(cfgDir, "subfont.ttf"));
            boolean fontDirLinked = ensureSymlink(cjkFont, new File(fontsDir, cjkFont.getName()));
            return (subfontLinked || fontDirLinked) ? cfgDir : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean ensureSymlink(File target, File link) {
        if (target == null || link == null) return false;
        try {
            String targetPath = target.getAbsolutePath();
            String linkPath = link.getAbsolutePath();
            try {
                if (targetPath.equals(android.system.Os.readlink(linkPath)) && link.isFile()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            // Unconditionally unlink before creating symlink so dangling symlinks (for which
            // File.exists() returns false on POSIX) never trigger permanent EEXIST failures.
            // noinspection ResultOfMethodCallIgnored
            link.delete();
            android.system.Os.symlink(targetPath, linkPath);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static File extractAnime4kShader(Context context) {
        return extractShaderAsset(context, ANIME4K_ASSET, "Anime4K_Upscale_CNN_x2_S.glsl", 1024L);
    }

    private static File extractDolbyVisionP5Shader(Context context) {
        return extractShaderAsset(context, DOVI_P5_SHADER_ASSET, DOVI_P5_SHADER_CACHE_NAME, 256L);
    }

    private static File extractDolbyVisionP5ForceIptShader(Context context) {
        return extractShaderAsset(
                context, DOVI_P5_FORCE_IPT_SHADER_ASSET, DOVI_P5_FORCE_IPT_SHADER_CACHE_NAME, 256L);
    }

    private static File extractDolbyVisionP5ForceIptSdrShader(Context context) {
        return extractShaderAsset(
                context,
                DOVI_P5_FORCE_IPT_SDR_SHADER_ASSET,
                DOVI_P5_FORCE_IPT_SDR_SHADER_CACHE_NAME,
                256L);
    }

    private static File extractSdrToHdrShader(Context context) {
        return extractShaderAsset(
                context, SDR_TO_HDR_SHADER_ASSET, SDR_TO_HDR_SHADER_CACHE_NAME, 256L);
    }

    private static File extractShaderAsset(
            Context context, String assetPath, String cacheFileName, long minBytes) {
        File dir = new File(context.getCacheDir(), "shaders");
        if (!dir.exists() && !dir.mkdirs()) return null;
        File out = new File(dir, cacheFileName);
        if (out.isFile() && out.length() >= minBytes) return out;
        try (InputStream in = context.getAssets().open(assetPath);
                FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) fos.write(buf, 0, n);
            }
            return out;
        } catch (Exception error) {
            AppLog.w("MpvPlayer", "failed to extract shader asset " + assetPath, error);
            return null;
        }
    }

    private void refreshOutput() {
        if (released || !initialized || !prepared) return;
        // These fields are filled by observeProperty. Synchronous JNI reads during reconfig
        // can wait on the decoder/render thread and stall gestures and animation.
        evaluateDolbyVisionDecodePipeline();
        int w = width, h = height;
        if (sizeListener == null
                || w <= 0
                || h <= 0
                || (w == deliveredWidth && h == deliveredHeight)) return;
        deliveredWidth = w;
        deliveredHeight = h;
        sizeListener.onVideoSizeChanged(this, w, h);
    }

    private void handleFileLoaded() {
        if (released || !initialized) return;
        prepared = true;
        if (prepareStarted > 0 && firstFrameMs < 0) {
            firstFrameMs = SystemClock.elapsedRealtime() - prepareStarted;
        }
        interpolationHealthGuard.resetForNewLoad(
                SystemClock.elapsedRealtime(), Math.max(0.0, positionSec));
        if (surfaceFrameCount.get() >= 2 && hasValidAttachedSurface()) {
            surfaceFirstFrameReady = true;
        }
        boolean switchedSdr = false;
        if (!sdrTrackCheckedOnLoad) {
            sdrTrackCheckedOnLoad = true;
            switchedSdr = maybePreferSdrSiblingVideoTrackOnLoad();
        }
        refreshOutput();
        if (!switchedSdr
                && (pendingDoviDecoderReopen || doviSwSwitched)
                && isMediaCodecHwdec(hwdecCurrent)) {
            pendingDoviDecoderReopen = false;
            forceReopenSoftwareDecoderForDolbyVision();
        } else {
            pendingDoviDecoderReopen = false;
        }
        if (pendingDoviKeyframeResync) {
            pendingDoviKeyframeResync = false;
            if (!switchedSdr) {
                try {
                    MPVLib.command(new String[] {"seek", "0", "absolute+keyframes"});
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            if (lastSurfaceWidth > 0 && lastSurfaceHeight > 0) {
                MPVLib.setPropertyString(
                        "android-surface-size", lastSurfaceWidth + "x" + lastSurfaceHeight);
            }
            applyMpvAspectLocked(aspectMode);
            if (Math.abs(speed - 1.0f) > 0.01f) {
                MPVLib.setPropertyDouble("speed", (double) speed);
            }
            MPVLib.setPropertyString("loop-file", repeatOne ? "inf" : "no");
            JSONObject extra = options.optJSONObject("extra");
            String extraAudio = extra == null ? "" : extra.optString("audio");
            if (Cms.isHttp(extraAudio)) {
                MPVLib.command(new String[] {"audio-add", extraAudio, "select"});
            }
            JSONArray subtitles = options.optJSONArray("subtitles");
            if (subtitles != null) {
                int preferredSubIdx = -1;
                int firstValidSubIdx = -1;
                for (int i = 0; i < subtitles.length(); i++) {
                    JSONObject sub = subtitles.optJSONObject(i);
                    if (sub == null || sub.optString("url", "").trim().isEmpty()) continue;
                    if (firstValidSubIdx < 0) firstValidSubIdx = i;
                    String sid = sub.optString("id", "").trim();
                    if (sid.startsWith("marco_ext_sub_") || sid.startsWith("marco_ai_sub_")) {
                        preferredSubIdx = i;
                    }
                }
                if (preferredSubIdx < 0) preferredSubIdx = firstValidSubIdx;
                for (int i = 0; i < subtitles.length(); i++) {
                    JSONObject sub = subtitles.optJSONObject(i);
                    if (sub == null) continue;
                    String subUrl = sub.optString("url", "").trim();
                    if (!subUrl.isEmpty()) {
                        try {
                            String mpvSubTarget = resolveMpvLoadTarget(subUrl);
                            String flag = i == preferredSubIdx ? "select" : "auto";
                            String subName = sub.optString("name", "").trim();
                            if (subName.isEmpty()) {
                                MPVLib.command(new String[] {"sub-add", mpvSubTarget, flag});
                            } else {
                                MPVLib.command(
                                        new String[] {"sub-add", mpvSubTarget, flag, subName});
                            }
                        } catch (Throwable subErr) {
                            AppLog.w("MpvPlayer", "sub-add failed for " + subUrl, subErr);
                        }
                    }
                }
            }
            applyMpvSubtitlePropsLocked();
            if (wantPlay) {
                MPVLib.setPropertyBoolean("pause", Boolean.FALSE);
                scheduleFreezeWatchdog();
                if (isMotionInterpolationWanted()) {
                    main.removeCallbacks(deferredInterpolationEnableTask);
                    main.postDelayed(deferredInterpolationEnableTask, 180L);
                }
            }
        } catch (Exception error) {
            AppLog.w("MpvPlayer", "post-load setup failed", error);
        }
        if (preparedListener != null) {
            preparedListener.onPrepared(MpvPlayer.this);
        }
        if (audioTracksChangedListener != null) {
            audioTracksChangedListener.onAudioTracksChanged();
        }
        if (textTracksChangedListener != null) {
            textTracksChangedListener.onTextTracksChanged();
        }
    }

    /**
     * Classifies an MPV end-of-file event when {@code dev.jdtech.mpv.MPVLib} does not forward
     * {@code mpv_event_end_file.reason} over JNI. Treats explicit {@code eof-reached=true} or a
     * playback position within the final tail window of a known finite duration as natural
     * completion rather than a recoverable mid-stream interruption (which would otherwise restart
     * the same episode from 00:00).
     */
    static boolean isNaturalEndOfFile(
            boolean eofFlagObserved, double positionSec, double durationSec) {
        if (eofFlagObserved) return true;
        if (durationSec > 0.0 && positionSec > 0.0) {
            double remaining = durationSec - positionSec;
            if (remaining <= 3.5 || (durationSec >= 10.0 && positionSec >= durationSec * 0.992)) {
                return true;
            }
        }
        return false;
    }

    private void handleEofReached(long gen) {
        if (released || !prepared || repeatOne || gen != loadGeneration || completionDispatched) {
            return;
        }
        if (interpolationHealthGuard.shouldInterceptSpuriousEof(
                SystemClock.elapsedRealtime(),
                motionInterpolationApplied,
                positionSec,
                durationSec,
                speed)) {
            tripInterpolationCircuitBreaker(
                    interpolationHealthGuard.getTripReason(), positionSec, durationSec);
            return;
        }
        completionDispatched = true;
        pausedForCache = false;
        notifyBufferingChanged(false);
        pendingDoviKeyframeResync = false;
        pendingSeek.set(null);
        main.removeCallbacks(freezeWatchdogTick);
        freezeWatchdog.resetStallWindow();
        if (completionListener != null) {
            completionListener.onCompletion(MpvPlayer.this);
        }
    }

    private void handleEndFile(
            long snapGen, boolean snapEof, double snapPosSec, double snapDurSec) {
        if (released || snapGen != loadGeneration) return;
        if (prepared
                && snapEof
                && interpolationHealthGuard.shouldInterceptSpuriousEof(
                        SystemClock.elapsedRealtime(),
                        motionInterpolationApplied,
                        snapPosSec,
                        snapDurSec,
                        speed)) {
            tripInterpolationCircuitBreaker(
                    interpolationHealthGuard.getTripReason(), snapPosSec, snapDurSec);
            return;
        }
        loadfileDispatched = false;
        pausedForCache = false;
        notifyBufferingChanged(false);
        pendingDoviKeyframeResync = false;
        pendingSeek.set(null);
        autoSwitchedToSdrSibling = false;
        main.removeCallbacks(freezeWatchdogTick);
        freezeWatchdog.resetStallWindow();
        if (completionDispatched) return;
        if (prepared) {
            if (isNaturalEndOfFile(snapEof, snapPosSec, snapDurSec)) {
                completionDispatched = true;
                if (completionListener != null) {
                    completionListener.onCompletion(MpvPlayer.this);
                }
            } else if (errorListener != null) {
                lastError = "MPV_STREAM_INTERRUPTED";
                errorListener.onError(MpvPlayer.this, -1, 0);
            }
            return;
        }
        if ("mediacodec".equalsIgnoreCase(hwdecCurrent) && !videoCodec.isEmpty()) {
            String updated =
                    addUnsafeCodec(prefs.getString(Prefs.MPV_UNSAFE_DIRECT_CODECS, ""), videoCodec);
            prefs.edit().putString(Prefs.MPV_UNSAFE_DIRECT_CODECS, updated).apply();
        }
        lastError = "MPV_LOAD_FAILED";
        if (errorListener != null) {
            errorListener.onError(MpvPlayer.this, -1, 0);
        }
    }

    @Override
    public void setAudioAttributes(AudioAttributes attributes) {
        // Audio routing and focus are handled through AudioManager in start()/release().
    }

    @Override
    public void bindSubtitles(final SubtitleOverlayView view, final SubtitleListener textCallback) {
        // libmpv renders styled ASS/SRT/PGS subtitles natively on its GPU output.
        if (view != null) {
            view.setLiveOverrideText(null);
            view.setCues(Collections.emptyList());
        }
        setSubtitleListener(textCallback);
    }

    @Override
    public void setDataSource(Context unused, Uri uri, Map<String, String> requestHeaders) {
        onMain(
                () -> {
                    checkState();
                    mediaUri = uri;
                    headers = Collections.unmodifiableMap(new LinkedHashMap<>(requestHeaders));
                    return null;
                });
    }

    private boolean hasValidAttachedSurface() {
        return surfaceAttached && attachedSurface != null && attachedSurface.isValid();
    }

    /**
     * Safely switches or recycles libmpv's Android EGL video output by disconnecting the old VO and
     * detaching the {@code ANativeWindow} before re-attaching, preventing {@code
     * native_window_api_connect (-22 EINVAL)} / {@code EGL_BAD_SURFACE} native aborts on
     * Mali/Adreno drivers.
     */
    private boolean rebindAttachedSurfaceVo(String targetVo, int w, int h) {
        if (released || !initialized || !hasValidAttachedSurface()) {
            return false;
        }
        Surface targetSurface = attachedSurface;
        try {
            surfaceFirstFrameReady = false;
            surfaceFrameCount.set(0L);
            suspendMotionInterpolationForSurfaceDetach();
            MPVLib.setPropertyString("vo", "null");
            MPVLib.detachSurface();
            surfaceAttached = false;
            nativeSurfaceGlobalRefHeld = false;
            if (released || !initialized || targetSurface == null || !targetSurface.isValid()) {
                attachedSurface = null;
                return false;
            }
            MPVLib.attachSurface(targetSurface);
            nativeSurfaceGlobalRefHeld = true;
            attachedSurface = targetSurface;
            surfaceAttached = true;
            if (w > 0 && h > 0) {
                MPVLib.setPropertyString("android-surface-size", w + "x" + h);
            }
            syncDolbyVisionFallbackShader();
            MPVLib.setPropertyString("vo", targetVo);
            applyMpvAspectLocked(aspectMode);
            return true;
        } catch (Throwable error) {
            AppLog.w("MpvPlayer", "rebindAttachedSurfaceVo failed vo=" + targetVo, error);
            if (!"gpu".equalsIgnoreCase(targetVo)
                    && !released
                    && initialized
                    && hasValidAttachedSurface()) {
                try {
                    configuredVo = "gpu";
                    syncDolbyVisionFallbackShader();
                    MPVLib.setPropertyString("vo", "gpu");
                    applyMpvAspectLocked(aspectMode);
                    return true;
                } catch (Throwable ignored) {
                }
            }
            return false;
        }
    }

    @Override
    public void setSurface(Surface surface) {
        onMain(
                () -> {
                    if (released || !initialized) return null;
                    if (surface != null && surface.isValid()) {
                        if (surfaceAttached && attachedSurface == surface) {
                            return null;
                        }
                        surfaceFrameCount.set(0L);
                        surfaceFirstFrameReady = false;
                        suspendMotionInterpolationForSurfaceDetach();
                        freezeWatchdog.resetStallWindow();
                        if (surfaceAttached || nativeSurfaceGlobalRefHeld) {
                            try {
                                MPVLib.setPropertyString("vo", "null");
                            } catch (Throwable ignored) {
                            }
                            try {
                                MPVLib.detachSurface();
                            } catch (Throwable ignored) {
                            }
                            surfaceAttached = false;
                            nativeSurfaceGlobalRefHeld = false;
                            attachedSurface = null;
                        }
                        if (!surface.isValid()) return null;
                        try {
                            MPVLib.attachSurface(surface);
                            nativeSurfaceGlobalRefHeld = true;
                            attachedSurface = surface;
                            surfaceAttached = true;
                            if (lastSurfaceWidth > 0 && lastSurfaceHeight > 0) {
                                MPVLib.setPropertyString(
                                        "android-surface-size",
                                        lastSurfaceWidth + "x" + lastSurfaceHeight);
                            }
                            if (surface.isValid()) {
                                syncDolbyVisionFallbackShader();
                                MPVLib.setPropertyString("vo", configuredVo);
                            }
                            Runnable pendingLoad = deferredLoadTask;
                            if (pendingLoad != null) {
                                deferredLoadTask = null;
                                pendingLoad.run();
                            }
                        } catch (Throwable error) {
                            AppLog.w("MpvPlayer", "setSurface attach failed", error);
                            if (nativeSurfaceGlobalRefHeld) {
                                try {
                                    MPVLib.setPropertyString("vo", "null");
                                } catch (Throwable ignored) {
                                }
                                try {
                                    MPVLib.detachSurface();
                                } catch (Throwable ignored) {
                                }
                                nativeSurfaceGlobalRefHeld = false;
                            }
                            surfaceAttached = false;
                            attachedSurface = null;
                        }
                    } else if (surfaceAttached || nativeSurfaceGlobalRefHeld) {
                        surfaceFirstFrameReady = false;
                        suspendMotionInterpolationForSurfaceDetach();
                        freezeWatchdog.resetStallWindow();
                        try {
                            MPVLib.setPropertyString("vo", "null");
                        } catch (Throwable ignored) {
                        }
                        try {
                            MPVLib.detachSurface();
                        } catch (Throwable ignored) {
                        }
                        surfaceAttached = false;
                        nativeSurfaceGlobalRefHeld = false;
                        attachedSurface = null;
                    }
                    return null;
                });
    }

    void armSurfaceReattachOnResize() {
        onMain(
                () -> {
                    surfaceReattachWindowUntilMs = android.os.SystemClock.uptimeMillis() + 2500L;
                    return null;
                });
    }

    @Override
    public void setSurfaceSize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        onMain(
                () -> {
                    int prevW = lastSurfaceWidth;
                    int prevH = lastSurfaceHeight;
                    boolean same = prevW == width && prevH == height;
                    boolean inReattachWindow =
                            surfaceReattachWindowUntilMs > 0L
                                    && android.os.SystemClock.uptimeMillis()
                                            <= surfaceReattachWindowUntilMs;
                    if (same && !inReattachWindow) {
                        return null;
                    }
                    lastSurfaceWidth = width;
                    lastSurfaceHeight = height;
                    if (!released && initialized) {
                        if (inReattachWindow && hasValidAttachedSurface()) {
                            // Consume the handoff reattach token once so ordinary rotation /
                            // resize events never tear down EGL/MediaCodec mid-playback.
                            surfaceReattachWindowUntilMs = 0L;
                            rebindAttachedSurfaceVo(configuredVo, width, height);
                        } else {
                            try {
                                MPVLib.setPropertyString(
                                        "android-surface-size", width + "x" + height);
                                applyMpvAspectLocked(aspectMode);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                    return null;
                });
    }

    @Override
    public void setAspectMode(int mode) {
        final int clamped = VideoAspectPolicy.clampMode(mode);
        onMain(
                () -> {
                    aspectMode = clamped;
                    applyMpvAspectLocked(clamped);
                    return null;
                });
    }

    private void applyMpvAspectLocked(int mode) {
        if (released || !initialized) return;
        try {
            VideoAspectPolicy.MpvProps props = VideoAspectPolicy.mpvPropsForMode(mode);
            MPVLib.setPropertyString("keepaspect", props.keepAspect);
            MPVLib.setPropertyString("video-aspect-override", props.videoAspectOverride);
            MPVLib.setPropertyDouble("panscan", props.panscan);
        } catch (Throwable error) {
            AppLog.w("MpvPlayer", "applyMpvAspectLocked failed mode=" + mode, error);
        }
    }

    @Override
    public void setOnPreparedListener(OnPreparedListener listener) {
        onMain(
                () -> {
                    preparedListener = listener;
                    return null;
                });
    }

    @Override
    public void setOnCompletionListener(OnCompletionListener listener) {
        onMain(
                () -> {
                    completionListener = listener;
                    return null;
                });
    }

    @Override
    public void setOnVideoSizeChangedListener(OnVideoSizeChangedListener listener) {
        onMain(
                () -> {
                    deliveredWidth = deliveredHeight = 0;
                    sizeListener = listener;
                    if (listener != null && prepared) outputRefresh.request();
                    return null;
                });
    }

    @Override
    public void setOnErrorListener(OnErrorListener listener) {
        onMain(
                () -> {
                    errorListener = listener;
                    return null;
                });
    }

    @Override
    public void setOnHdrChangedListener(OnHdrChangedListener listener) {
        onMain(
                () -> {
                    hdrChangedListener = listener;
                    if (listener != null && isHdrVideo()) {
                        listener.onHdrChanged(true);
                    }
                    return null;
                });
    }

    @Override
    public void setOnTextTracksChangedListener(OnTextTracksChangedListener listener) {
        onMain(
                () -> {
                    textTracksChangedListener = listener;
                    return null;
                });
    }

    @Override
    public void setOnAudioTracksChangedListener(OnAudioTracksChangedListener listener) {
        onMain(
                () -> {
                    audioTracksChangedListener = listener;
                    return null;
                });
    }

    private void notifyHdrChanged(boolean hdrFlag) {
        final OnHdrChangedListener listener = hdrChangedListener;
        if (listener != null) {
            main.post(
                    () -> {
                        if (!released && listener == hdrChangedListener && hdrFlag == isHdrVideo())
                            listener.onHdrChanged(hdrFlag);
                    });
        }
    }

    private final Set<Integer> autoSkippedHdrTrackIds = new LinkedHashSet<>();

    private static final java.util.regex.Pattern RFC6381_CICP_HDR_CODEC =
            java.util.regex.Pattern.compile(
                    "(?i).*(?:av01\\.[0-9a-z]+\\.[0-9a-z]+\\.10\\.[01]\\.[0-9]+\\.09\\.(?:16|18)\\.|vp09\\.02\\.[0-9]+\\.10\\.[0-9]+\\.09\\.(?:16|18)\\.).*");

    static boolean looksExplicitHdrTrackDescriptor(String title, String codec) {
        String merged =
                ((title == null ? "" : title) + " " + (codec == null ? "" : codec))
                        .toLowerCase(Locale.ROOT);
        if (merged.contains("dovi")
                || merged.contains("dolby")
                || merged.contains("杜比")
                || merged.contains("dvhe")
                || merged.contains("dvh1")
                || merged.contains("dav1.")
                || merged.contains("dva1.")
                || merged.contains("dvav.")
                || merged.contains("hdr")
                || merged.contains("真彩")
                || merged.contains("pq")
                || merged.contains("hlg")
                || merged.contains("bt2020")
                || merged.contains("hev1.2.")
                || merged.contains("hvc1.2.")
                || merged.contains("hev1.02.")
                || merged.contains("hvc1.02.")
                || merged.contains("hev1.5.")
                || merged.contains("hvc1.5.")
                || merged.contains("hev1.05.")
                || merged.contains("hvc1.05.")
                || merged.contains("hev1.8.")
                || merged.contains("hvc1.8.")
                || merged.contains("hev1.08.")
                || merged.contains("hvc1.08.")) {
            return true;
        }
        return RFC6381_CICP_HDR_CODEC.matcher(merged).matches();
    }

    static boolean isExplicitHdrTrackObject(JSONObject t) {
        if (t == null) return false;
        if (t.optInt("dolby-vision-profile", 0) > 0) return true;
        return looksExplicitHdrTrackDescriptor(t.optString("title", ""), t.optString("codec", ""));
    }

    static boolean isExplicitDolbyVisionTrackObject(JSONObject t) {
        if (t == null) return false;
        if (t.optInt("dolby-vision-profile", 0) > 0) return true;
        String merged =
                (t.optString("title", "") + " " + t.optString("codec", ""))
                        .toLowerCase(Locale.ROOT);
        if (merged.contains("dovi")
                || merged.contains("dolby vision")
                || merged.contains("dolby-vision")
                || merged.contains("dolby_vision")
                || merged.contains("杜比视界")
                || merged.contains("dvhe")
                || merged.contains("dvh1")
                || merged.contains("dav1.")
                || merged.contains("dva1.")
                || merged.contains("dvav.")
                || merged.contains("hev1.5.")
                || merged.contains("hvc1.5.")
                || merged.contains("hev1.05.")
                || merged.contains("hvc1.05.")
                || merged.contains("hev1.8.")
                || merged.contains("hvc1.8.")
                || merged.contains("hev1.08.")
                || merged.contains("hvc1.08.")) {
            return true;
        }
        return false;
    }

    static boolean is10BitCodecProfileTrack(JSONObject t) {
        if (t == null) return false;
        String profile = t.optString("codec-profile", "").trim().toLowerCase(Locale.ROOT);
        if (profile.isEmpty()) return false;
        String codec = t.optString("codec", "").trim().toLowerCase(Locale.ROOT);
        if (profile.contains("main 10")
                || profile.contains("high 10")
                || profile.contains("10-bit")
                || profile.contains("10bit")) {
            return true;
        }
        return "vp9".equals(codec) && (profile.equals("profile 2") || profile.equals("profile 3"));
    }

    static boolean isStillImageTrackCodec(String codec) {
        if (codec == null || codec.trim().isEmpty()) return false;
        String c = codec.trim().toLowerCase(Locale.ROOT);
        return c.equals("mjpeg")
                || c.equals("png")
                || c.equals("apng")
                || c.equals("webp")
                || c.equals("bmp")
                || c.equals("gif")
                || c.equals("tiff")
                || c.equals("jpeg")
                || c.equals("jpg")
                || c.equals("jpeg2000")
                || c.equals("jpegls");
    }

    static boolean isAdaptiveMultiTrackFormat(
            String observedFileFormat, String declaredMime, String uriText) {
        String ff =
                observedFileFormat == null
                        ? ""
                        : observedFileFormat.trim().toLowerCase(Locale.ROOT);
        if (ff.contains("dash") || ff.contains("hls")) return true;
        String mime = declaredMime == null ? "" : declaredMime.trim().toLowerCase(Locale.ROOT);
        if (mime.contains("dash") || mime.contains("mpegurl")) return true;
        if (!ff.isEmpty()) return false;
        String u = uriText == null ? "" : uriText.trim().toLowerCase(Locale.ROOT);
        int q = u.indexOf('?');
        String pathOnly = q >= 0 ? u.substring(0, q) : u;
        return pathOnly.endsWith(".mpd") || pathOnly.endsWith(".m3u8");
    }

    /**
     * On an 8-bit SDR Android {@code TextureView} ({@code outputsHdrSurface() == false}), when a
     * multi-Representation DASH manifest (such as Bilibili {@code fnval=4048} offering {@code
     * qn=126} DV / {@code qn=125} HDR alongside native {@code qn=120} 4K SDR / {@code qn=116}
     * 1080P60 SDR) auto-selects an HDR/BT.2020 video track, chooses the highest-quality non-HDR
     * sibling track (&gt;= 1080p when current track is &gt;= 1080p) so native studio-graded BT.709
     * SDR colors play directly without HDR-&gt;SDR compression loss. Returns {@code -1} when no
     * suitable SDR sibling exists (single-track files or HDR-only streams).
     */
    static int choosePreferredSdrVideoTrackId(
            List<JSONObject> videoTracks,
            boolean activeStreamIsHdrOrBt2020,
            Set<Integer> alreadySkippedIds) {
        if (videoTracks == null || videoTracks.size() < 2) return -1;
        int selectedId = -1;
        int selectedH = 0;
        boolean selectedMarkedHdr = false;
        boolean selected10BitProfile = false;
        for (JSONObject t : videoTracks) {
            if (t == null || !t.optBoolean("selected", false)) continue;
            selectedId = t.optInt("id", -1);
            selectedH = t.optInt("demux-h", 0);
            selectedMarkedHdr = isExplicitHdrTrackObject(t);
            selected10BitProfile = is10BitCodecProfileTrack(t);
            break;
        }
        if (selectedId <= 0) {
            return -1;
        }
        int minAcceptableHeight = selectedH >= 1080 ? 1080 : Math.max(0, selectedH);
        boolean hasAcceptable8BitSdrSibling = false;
        for (JSONObject t : videoTracks) {
            if (t == null) continue;
            int id = t.optInt("id", -1);
            if (id <= 0 || id == selectedId) continue;
            if (alreadySkippedIds != null && alreadySkippedIds.contains(id)) continue;
            if (t.optBoolean("image", false) || t.optBoolean("albumart", false)) continue;
            String candCodec = t.optString("codec", "");
            if (isStillImageTrackCodec(candCodec)) continue;
            if (isExplicitHdrTrackObject(t) || is10BitCodecProfileTrack(t)) continue;
            int h = Math.max(0, t.optInt("demux-h", 0));
            if (minAcceptableHeight > 0 && h > 0 && h < minAcceptableHeight) continue;
            hasAcceptable8BitSdrSibling = true;
            break;
        }
        if (!activeStreamIsHdrOrBt2020
                && !selectedMarkedHdr
                && !(selected10BitProfile && hasAcceptable8BitSdrSibling)) {
            return -1;
        }
        int bestId = -1;
        long bestScore = -1L;
        for (JSONObject t : videoTracks) {
            if (t == null) continue;
            int id = t.optInt("id", -1);
            if (id <= 0 || id == selectedId) continue;
            if (alreadySkippedIds != null && alreadySkippedIds.contains(id)) continue;
            if (t.optBoolean("image", false) || t.optBoolean("albumart", false)) continue;
            String candCodec = t.optString("codec", "");
            if (isStillImageTrackCodec(candCodec)) continue;
            if (isExplicitHdrTrackObject(t)) {
                continue;
            }
            if (hasAcceptable8BitSdrSibling && is10BitCodecProfileTrack(t)) {
                continue;
            }
            int w = Math.max(0, t.optInt("demux-w", 0));
            int h = Math.max(0, t.optInt("demux-h", 0));
            if (minAcceptableHeight > 0 && h > 0 && h < minAcceptableHeight) {
                continue;
            }
            int fps = Math.max(0, (int) Math.round(t.optDouble("demux-fps", 0.0)));
            int br = Math.max(0, t.optInt("demux-bitrate", t.optInt("hls-bitrate", 0)));
            long score =
                    ((long) h * 1_000_000_000L)
                            + ((long) w * 100_000L)
                            + (fps * 1_000L)
                            + (br / 1000);
            if (score > bestScore) {
                bestScore = score;
                bestId = id;
            }
        }
        return bestId;
    }

    private boolean isWideGamutBt2020() {
        String prim = videoPrimaries == null ? "" : videoPrimaries.trim().toLowerCase(Locale.ROOT);
        String cm =
                videoColorMatrix == null ? "" : videoColorMatrix.trim().toLowerCase(Locale.ROOT);
        return prim.contains("bt.2020") || cm.contains("bt.2020");
    }

    private void applyBrightSdrToneMappingProperties() {
        if (brightToneMappingApplied) return;
        brightToneMappingApplied = true;
        try {
            MPVLib.setPropertyString("target-colorspace-hint", "no");
            MPVLib.setPropertyString("hdr-compute-peak", "no");
            MPVLib.setPropertyString("target-prim", "bt.709");
            MPVLib.setPropertyString("target-trc", "srgb");
            if (hdrBrightBoostActive) {
                MPVLib.setPropertyString("target-peak", "135");
                MPVLib.setPropertyString("tone-mapping-max-boost", "1.8");
            } else {
                MPVLib.setPropertyString("target-peak", "203");
            }
            MPVLib.setPropertyString("tone-mapping", "bt.2390");
            MPVLib.setPropertyString("gamut-mapping-mode", "auto");
        } catch (Throwable ignored) {
        }
    }

    static boolean lineExplicitlyIndicatesStandardSdr(String epAndLineMeta) {
        if (epAndLineMeta == null || epAndLineMeta.isEmpty()) return false;
        String low = epAndLineMeta.toLowerCase(Locale.ROOT);
        if (low.contains("dovi")
                || low.contains("dolby")
                || low.contains("杜比")
                || low.contains("臻彩")
                || low.contains("dv")) {
            return false;
        }
        return low.contains("1080p")
                || low.contains("720p")
                || low.contains("480p")
                || low.contains("sdr")
                || low.contains("m3u8")
                || low.contains("标清");
    }

    private boolean shouldEngageTranscodedDoviSdrFix() {
        if (dolbyVisionProfile > 0
                || isDolbyVisionColorMatrix(videoColorMatrix)
                || isHdrVideo()) {
            return false;
        }
        if (manualVideoDoviTranscodeFix
                || (options != null && options.optBoolean("_forceDoviTranscodeFix"))) {
            return true;
        }
        if (!autoDolbyTranscodeFixActive || options == null) return false;
        String epOnly = options.optString("_episodeName", "").trim();
        String lineMeta =
                (options.optString("_lineName", "") + " " + options.optString("_lineRawName", ""))
                        .trim();
        String directMeta = (epOnly + " " + lineMeta).trim();
        if (lineExplicitlyIndicatesStandardSdr(directMeta)) {
            return false;
        }
        String epMeta =
                (epOnly
                                + " "
                                + options.optString("_videoTitle", "")
                                + " "
                                + options.optString("_videoRemarks", ""))
                        .trim();
        return MoviePlayer.looksLikeTranscodedDolbyVisionColorRisk(
                epMeta, lineMeta, activeVideoMimeType());
    }

    boolean isTranscodedDoviSdrFixActive() {
        return shouldEngageTranscodedDoviSdrFix();
    }

    void setHdrBrightBoost(final boolean enabled) {
        onMain(
                () -> {
                    hdrBrightBoostActive = enabled;
                    if (!released && initialized && hdrToneMappingActive) {
                        brightToneMappingApplied = false;
                        applyBrightSdrToneMappingProperties();
                    }
                    return null;
                });
    }

    void setSdrToHdrEnabled(final boolean enabled) {
        onMain(
                () -> {
                    sdrToHdrActive = enabled;
                    if (!released && initialized) {
                        if (enabled && sdrToHdrShaderPath.isEmpty()) {
                            File f = extractSdrToHdrShader(context);
                            sdrToHdrShaderPath = f != null && f.isFile() ? f.getAbsolutePath() : "";
                        }
                        evaluateDolbyVisionDecodePipeline();
                    }
                    return null;
                });
    }

    void setManualVideoDoviTranscodeFix(final boolean enabled) {
        onMain(
                () -> {
                    manualVideoDoviTranscodeFix = enabled;
                    if (options != null) {
                        try {
                            if (enabled) options.put("_forceDoviTranscodeFix", true);
                            else options.remove("_forceDoviTranscodeFix");
                        } catch (Exception ignored) {
                        }
                    }
                    if (!released && initialized) {
                        evaluateDolbyVisionDecodePipeline();
                    }
                    return null;
                });
    }

    private boolean isAdaptiveMultiTrackManifest() {
        String declaredMime = options != null ? MediaOptions.mime(options) : "";
        String uriStr = mediaUri != null ? mediaUri.toString() : "";
        return isAdaptiveMultiTrackFormat(fileFormat, declaredMime, uriStr);
    }

    /**
     * Evaluates adaptive DASH/HLS multi-track manifests ONCE at {@code MPV_EVENT_FILE_LOADED}
     * (while paused at {@code t = 0} on normal {@code main.post}, never inside {@code
     * VIDEO_RECONFIG} / {@code postAtFrontOfQueue}) to switch from an auto-selected HDR/DV track to
     * a native &gt;=1080p SDR sibling track and flush cleanly to the {@code t = 0} IDR keyframe.
     */
    static boolean shouldForceDoviSoftware(JSONObject mediaOptions, boolean sdrSiblingSelected) {
        return !sdrSiblingSelected
                && mediaOptions != null
                && mediaOptions.optBoolean(PlaybackController.MEDIA_KEY_FORCE_MPV_SOFTWARE_DOVI);
    }

    private boolean isEffectiveForcedDoviSw() {
        return shouldForceDoviSoftware(options, autoSwitchedToSdrSibling);
    }

    private void resetToneMappingPropertiesIfDisabled() {
        if (hdrToneMappingActive || !brightToneMappingApplied) return;
        brightToneMappingApplied = false;
        try {
            MPVLib.setPropertyString("target-prim", "auto");
            MPVLib.setPropertyString("target-trc", "auto");
            MPVLib.setPropertyString("target-peak", "auto");
            MPVLib.setPropertyString("tone-mapping", "auto");
            MPVLib.setPropertyString("gamut-mapping-mode", "auto");
        } catch (Throwable ignored) {
        }
    }

    private void restoreDefaultPipelineAfterDoviExit() {
        if (isEffectiveForcedDoviSw()) return;
        resetToneMappingPropertiesIfDisabled();
        if (!doviSwSwitched
                && !"no".equalsIgnoreCase(configuredHwdec)
                && !"mediacodec-copy".equalsIgnoreCase(configuredHwdec)
                && !"gpu-next".equalsIgnoreCase(configuredVo)) {
            return;
        }
        doviSwSwitched = false;
        int decoderMode = prefs.getInt(Prefs.DECODER_MODE, 0);
        String unsafeCsv = prefs.getString(Prefs.MPV_UNSAFE_DIRECT_CODECS, "");
        boolean needsShaderCopy =
                anime4kActive || sdrToHdrActive || shouldEngageTranscodedDoviSdrFix();
        String sdrHwdec =
                selectInitialHwdecMode(
                        decoderMode,
                        needsShaderCopy,
                        hdrToneMappingActive,
                        false,
                        unsafeCsv,
                        "",
                        isMotionInterpolationWanted());
        if (!sdrHwdec.equalsIgnoreCase(configuredHwdec)) {
            configuredHwdec = sdrHwdec;
            MPVLib.setPropertyString("hwdec-codecs", "all");
            MPVLib.setPropertyString("hwdec", configuredHwdec);
        }
        String baseSdrVo = selectInitialVo(hdrToneMappingActive, anime4kActive, false);
        String sdrVo =
                resolveEffectiveVoForPipeline(
                        isCurrentDeviceUnsafeGpuNextMali(),
                        voFallbackForcedToGpu,
                        isBundledLibplaceboSyncLeakVulnerable(),
                        false,
                        "gpu-next".equals(baseSdrVo),
                        hdrToneMappingActive,
                        false);
        if (!sdrVo.equalsIgnoreCase(configuredVo)) {
            configuredVo = sdrVo;
            syncDolbyVisionFallbackShader();
            if (hasValidAttachedSurface()) {
                rebindAttachedSurfaceVo(configuredVo, lastSurfaceWidth, lastSurfaceHeight);
            }
        } else {
            syncDolbyVisionFallbackShader();
        }
    }

    private boolean maybePreferSdrSiblingVideoTrackOnLoad() {
        if (released
                || !initialized
                || manualVideoTrackIndex >= 0
                || outputsHdrSurface()
                || !isAdaptiveMultiTrackManifest()) {
            return false;
        }
        List<JSONObject> vTracks = mpvTracks(C.TRACK_TYPE_VIDEO);
        if (vTracks.size() < 2) return false;
        int currentId = -1;
        for (JSONObject t : vTracks) {
            if (t != null && t.optBoolean("selected", false)) {
                currentId = t.optInt("id", -1);
                break;
            }
        }
        boolean activeHdrOrWide = isHdrVideo() || isWideGamutBt2020();
        int preferredSdrId =
                choosePreferredSdrVideoTrackId(vTracks, activeHdrOrWide, autoSkippedHdrTrackIds);
        if (preferredSdrId <= 0 || preferredSdrId == currentId) {
            return false;
        }
        if (currentId > 0) {
            autoSkippedHdrTrackIds.add(currentId);
        }
        try {
            boolean wasHdr = isHdrVideo();
            autoSwitchedToSdrSibling = true;
            pendingDoviKeyframeResync = false;
            videoGamma = "";
            videoPrimaries = "";
            videoColorMatrix = "";
            videoColorLevels = "";
            videoPixelFormat = "";
            dolbyVisionProfile = -1;
            restoreDefaultPipelineAfterDoviExit();
            MPVLib.setPropertyInt("vid", preferredSdrId);
            MPVLib.command(new String[] {"seek", "0", "absolute+keyframes"});
            if (wasHdr) {
                notifyHdrChanged(false);
            }
            AppLog.i(
                    "MpvPlayer",
                    "Adaptive manifest on SDR surface: switched from HDR/BT.2020 vid="
                            + currentId
                            + " to native SDR sibling vid="
                            + preferredSdrId);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void evaluateDolbyVisionDecodePipeline() {
        if (released || !initialized) return;
        // Strictly inspect cached observeProperty volatile fields ONLY — never issue synchronous
        // MPVLib.getProperty* / mpvTracks() JNI reads here (prevents main <-> mpv_core deadlock
        // during VIDEO_RECONFIG and avoids starving UI touch events on postAtFrontOfQueue).
        if (!prepared
                && !sdrTrackCheckedOnLoad
                && !outputsHdrSurface()
                && isAdaptiveMultiTrackManifest()) {
            // Defer DV software/gpu-next promotion on adaptive DASH/HLS manifests until
            // handleFileLoaded() runs maybePreferSdrSiblingVideoTrackOnLoad(), avoiding a
            // gpu -> gpu-next -> gpu bounce or locking a switched 4K SDR sibling onto hwdec=no.
            return;
        }
        boolean forcedDoviSw = isEffectiveForcedDoviSw();
        String activeHw =
                (hwdecCurrent != null && !hwdecCurrent.isEmpty()) ? hwdecCurrent : configuredHwdec;
        if (requiresSoftwareDecodeForDolbyVision(
                dolbyVisionProfile,
                videoColorMatrix,
                videoPrimaries,
                videoGamma,
                videoColorLevels,
                videoPixelFormat,
                activeHw,
                forcedDoviSw)) {
            ensureDolbyVisionPipeline();
        } else {
            boolean colorMetaReady =
                    (videoColorMatrix != null && !videoColorMatrix.trim().isEmpty())
                            || (videoGamma != null && !videoGamma.trim().isEmpty());
            if (doviSwSwitched
                    && colorMetaReady
                    && dolbyVisionProfile <= 0
                    && !isDolbyVisionColorMatrix(videoColorMatrix)) {
                doviSwSwitched = false;
            }
            boolean stillNeedsGpuNext =
                    !voFallbackForcedToGpu
                            && requiresGpuNextForDolbyVision(
                                    dolbyVisionProfile,
                                    videoColorMatrix,
                                    videoGamma,
                                    forcedDoviSw,
                                    doviSwSwitched);
            if ("gpu-next".equalsIgnoreCase(configuredVo)
                    && isBundledLibplaceboSyncLeakVulnerable()
                    && !stillNeedsGpuNext) {
                configuredVo = "gpu";
                syncDolbyVisionFallbackShader();
                if (hasValidAttachedSurface()) {
                    rebindAttachedSurfaceVo("gpu", lastSurfaceWidth, lastSurfaceHeight);
                }
            }
            if (hdrToneMappingActive && isHdrVideo()) {
                applyBrightSdrToneMappingProperties();
                boolean needHwdecCopy =
                        motionInterpolationMode <= INTERPOLATION_OFF
                                && !"no".equalsIgnoreCase(configuredHwdec)
                                && !"mediacodec-copy".equalsIgnoreCase(configuredHwdec);
                String desiredHdrVo =
                        resolveEffectiveVoForPipeline(
                                isCurrentDeviceUnsafeGpuNextMali(),
                                voFallbackForcedToGpu,
                                isBundledLibplaceboSyncLeakVulnerable(),
                                false,
                                anime4kActive,
                                hdrToneMappingActive,
                                true);
                boolean needGpuNext =
                        "gpu-next".equalsIgnoreCase(desiredHdrVo)
                                && !"gpu-next".equalsIgnoreCase(configuredVo);
                if (needHwdecCopy || needGpuNext) {
                    // Always promote HDR10/HLG streams off opaque zero-copy hwdec=mediacodec onto
                    // hwdec=mediacodec-copy so mpv performs single-pass BT.2390 tone-mapping on raw
                    // YUV planes instead of letting Adreno/Mali samplerExternalOES double-map
                    // PQ/BT.2020 textures into crushed dark output, while keeping vo=gpu on
                    // libplacebo v7.349.0 to prevent per-frame OpenGL ES sync_file FD leaks.
                    boolean mayBeOpaqueMediaCodec =
                            "mediacodec".equalsIgnoreCase(hwdecCurrent)
                                    || (hwdecCurrent.isEmpty() && (prepared || loadfileDispatched));
                    boolean hwdecChanged = false;
                    if (needHwdecCopy) {
                        configuredHwdec = "mediacodec-copy";
                        hwdecChanged = true;
                        try {
                            MPVLib.setPropertyString("hwdec", "mediacodec-copy");
                        } catch (Throwable ignored) {
                        }
                    }
                    if (needGpuNext) {
                        configuredVo = "gpu-next";
                        if (hasValidAttachedSurface()) {
                            rebindAttachedSurfaceVo(
                                    "gpu-next", lastSurfaceWidth, lastSurfaceHeight);
                        }
                    }
                    if (hwdecChanged && mayBeOpaqueMediaCodec) {
                        if (prepared) {
                            pendingDoviKeyframeResync = false;
                            PendingSeek ps = pendingSeek.get();
                            long nowMs = SystemClock.elapsedRealtime();
                            double pTarget = ps != null ? ps.targetSec : -1.0;
                            long pIssued = ps != null ? ps.issuedAtMs : 0L;
                            boolean usePending = isFreshPendingSeek(pTarget, pIssued, nowMs);
                            double resyncSec =
                                    resolveResyncTargetSec(positionSec, pTarget, pIssued, nowMs);
                            String seekMode = usePending ? "absolute" : "absolute+keyframes";
                            try {
                                MPVLib.command(
                                        new String[] {
                                            "seek",
                                            String.format(Locale.ROOT, "%.3f", resyncSec),
                                            seekMode
                                        });
                            } catch (Throwable ignored) {
                            }
                        } else if (loadfileDispatched) {
                            pendingDoviKeyframeResync = true;
                        }
                    }
                }
            } else if ((shouldEngageTranscodedDoviSdrFix() || sdrToHdrActive)
                    && motionInterpolationMode <= INTERPOLATION_OFF
                    && !"no".equalsIgnoreCase(configuredHwdec)
                    && !"mediacodec-copy".equalsIgnoreCase(configuredHwdec)) {
                boolean mayBeOpaque =
                        "mediacodec".equalsIgnoreCase(hwdecCurrent)
                                || (hwdecCurrent.isEmpty() && (prepared || loadfileDispatched));
                configuredHwdec = "mediacodec-copy";
                try {
                    MPVLib.setPropertyString("hwdec", "mediacodec-copy");
                } catch (Throwable ignored) {
                }
                if (mayBeOpaque) {
                    if (prepared) {
                        double resyncSec = Math.max(0.0, positionSec);
                        try {
                            MPVLib.command(
                                    new String[] {
                                        "seek",
                                        String.format(Locale.ROOT, "%.3f", resyncSec),
                                        "absolute+keyframes"
                                    });
                        } catch (Throwable ignored) {
                        }
                    } else if (loadfileDispatched) {
                        pendingDoviKeyframeResync = true;
                    }
                }
            }
        }
        syncDolbyVisionFallbackShader();
    }

    private void scheduleFreezeWatchdog() {
        main.removeCallbacks(freezeWatchdogTick);
        if (!released && initialized && prepared && !paused) {
            main.postDelayed(freezeWatchdogTick, 2000L);
        }
    }

    @Override
    public boolean isBuffering() {
        return pausedForCache;
    }

    String currentHwdecForFreezeRetry() {
        if (hwdecCurrent != null && !hwdecCurrent.trim().isEmpty()) {
            return hwdecCurrent.trim();
        }
        return configuredHwdec != null ? configuredHwdec : "mediacodec,mediacodec-copy";
    }

    @Override
    public void onSurfaceFramePresented() {
        long frames = surfaceFrameCount.incrementAndGet();
        if (!surfaceFirstFrameReady
                && frames >= 2L
                && prepared
                && !paused
                && hasValidAttachedSurface()) {
            surfaceFirstFrameReady = true;
            if (isMotionInterpolationWanted() && !motionInterpolationApplied) {
                main.removeCallbacks(deferredInterpolationEnableTask);
                main.postDelayed(deferredInterpolationEnableTask, 120L);
            }
        }
    }

    @Override
    public void onSurfaceVisibilityChanged(boolean visible) {
        surfaceVisible = visible;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            freezeWatchdog.resetStallWindow();
        } else {
            main.post(freezeWatchdog::resetStallWindow);
        }
    }

    private void resyncVideoPipelineAfterVoRecovery() {
        if (released || !initialized || !prepared || positionSec < 0.0) return;
        if (durationSec <= 0.0 || (options != null && options.optBoolean("live", false))) return;
        try {
            MPVLib.command(
                    new String[] {
                        "seek",
                        String.format(Locale.ROOT, "%.3f", Math.max(0.0, positionSec)),
                        "absolute+keyframes"
                    });
        } catch (Throwable ignored) {
        }
    }

    private boolean evaluateVideoFreezeWatchdog() {
        if (released || !initialized || !prepared) return false;
        boolean forcedDoviSw =
                isEffectiveForcedDoviSw() || doviSwSwitched || dolbyVisionProfile > 0;
        long presented = surfaceFrameCount.get();
        long totalDrops = Math.max(0L, displayDrops) + Math.max(0L, decoderDrops);
        boolean hasVideoTrack = width > 0 && height > 0 && !isStillImageTrackCodec(videoCodec);
        int action =
                freezeWatchdog.evaluate(
                        SystemClock.elapsedRealtime(),
                        !paused,
                        hasValidAttachedSurface() && surfaceVisible,
                        eofReached,
                        positionSec,
                        estimatedVfFps,
                        estimatedVfFpsKnown,
                        voDelayedFrames,
                        "gpu-next".equalsIgnoreCase(configuredVo),
                        forcedDoviSw,
                        presented > 0L,
                        presented,
                        totalDrops,
                        pausedForCache,
                        hasVideoTrack,
                        speed);
        if (action == VideoFreezeWatchdog.ACTION_NONE) return true;
        if (motionInterpolationApplied) {
            tripInterpolationCircuitBreaker(
                    "VIDEO_FREEZE_UNDER_INTERPOLATION", positionSec, durationSec);
            freezeWatchdog.reset();
            return true;
        }
        if ("mediacodec".equalsIgnoreCase(hwdecCurrent)) {
            // A stalled opaque zero-copy MediaCodec pipeline can block inside native_window /
            // dequeueOutputBuffer if vo=null is called synchronously on the UI thread. Blacklist
            // the codec for future sessions (so subsequent plays start on mediacodec-copy) and
            // escalate immediately without blocking the Main Looper.
            if (!videoCodec.isEmpty()) {
                String updated =
                        addUnsafeCodec(
                                prefs.getString(Prefs.MPV_UNSAFE_DIRECT_CODECS, ""), videoCodec);
                prefs.edit().putString(Prefs.MPV_UNSAFE_DIRECT_CODECS, updated).apply();
            }
            AppLog.w(
                    "MpvPlayer",
                    "Detected opaque mediacodec freeze (codec="
                            + videoCodec
                            + ", fps="
                            + estimatedVfFps
                            + ", frames="
                            + presented
                            + ", drops="
                            + totalDrops
                            + "); blacklisting direct hwdec and escalating without UI block");
            main.removeCallbacks(freezeWatchdogTick);
            lastError = "MPV_VIDEO_FREEZE_DETECTED";
            if (errorListener != null) {
                errorListener.onError(MpvPlayer.this, -2, 0);
            }
            return false;
        }
        if (action == VideoFreezeWatchdog.ACTION_FALLBACK_VO_GPU) {
            AppLog.w(
                    "MpvPlayer",
                    "Detected video freeze on vo=gpu-next (fps="
                            + estimatedVfFps
                            + ", delayed="
                            + voDelayedFrames
                            + ", frames="
                            + presented
                            + ", drops="
                            + totalDrops
                            + "); falling back to vo=gpu + keyframe resync");
            voFallbackForcedToGpu = true;
            configuredVo = "gpu";
            syncDolbyVisionFallbackShader();
            if (rebindAttachedSurfaceVo("gpu", lastSurfaceWidth, lastSurfaceHeight)) {
                resyncVideoPipelineAfterVoRecovery();
            }
            return true;
        }
        if (action == VideoFreezeWatchdog.ACTION_RECYCLE_VO) {
            AppLog.w(
                    "MpvPlayer",
                    "Detected video freeze on vo="
                            + configuredVo
                            + " (fps="
                            + estimatedVfFps
                            + ", delayed="
                            + voDelayedFrames
                            + ", frames="
                            + presented
                            + ", drops="
                            + totalDrops
                            + "); recycling video output + keyframe resync");
            if (rebindAttachedSurfaceVo(configuredVo, lastSurfaceWidth, lastSurfaceHeight)) {
                resyncVideoPipelineAfterVoRecovery();
            }
            return true;
        }
        if (action == VideoFreezeWatchdog.ACTION_ESCALATE_ERROR) {
            AppLog.w(
                    "MpvPlayer",
                    "MPV video remained frozen after VO recovery; escalating for engine fallback");
            main.removeCallbacks(freezeWatchdogTick);
            lastError = "MPV_VIDEO_FREEZE_DETECTED";
            if (errorListener != null) {
                errorListener.onError(MpvPlayer.this, -2, 0);
            }
            return false;
        }
        return true;
    }

    private void maybeDispatchFdLeakProbe() {
        if (released || !initialized || !prepared || paused) return;
        long nowMs = SystemClock.elapsedRealtime();
        if (lastFdProbeDispatchMs > 0L && (nowMs - lastFdProbeDispatchMs) < FD_PROBE_INTERVAL_MS) {
            return;
        }
        if (!fdProbeInFlight.compareAndSet(false, true)) return;
        lastFdProbeDispatchMs = nowMs;
        final long sessionGen = fdProbeGeneration;
        try {
            FD_PROBE_EXECUTOR.execute(
                    () -> {
                        int openFds = -1;
                        try {
                            openFds = sampleCurrentProcessOpenFdCount();
                        } catch (Throwable ignored) {
                        } finally {
                            fdProbeInFlight.set(false);
                        }
                        if (openFds < 0 || released) return;
                        final int sampled = openFds;
                        main.post(() -> handleFdLeakSampleOnMain(sessionGen, sampled));
                    });
        } catch (Throwable ignored) {
            fdProbeInFlight.set(false);
        }
    }

    private void handleFdLeakSampleOnMain(long sessionGen, int openFds) {
        if (released || !initialized || !prepared || paused || sessionGen != fdProbeGeneration) {
            return;
        }
        lastSampledOpenFds = openFds;
        boolean usingGpuNext =
                "gpu-next".equalsIgnoreCase(configuredVo) || "gpu-next".equalsIgnoreCase(currentVo);
        boolean requiresDv5GpuNext =
                requiresGpuNextForDolbyVision(
                        dolbyVisionProfile,
                        videoColorMatrix,
                        videoGamma,
                        isEffectiveForcedDoviSw(),
                        doviSwSwitched);
        int action =
                fdLeakWatchdog.evaluate(
                        SystemClock.elapsedRealtime(),
                        !paused,
                        openFds,
                        usingGpuNext,
                        requiresDv5GpuNext);
        if (action == FdLeakWatchdog.ACTION_NONE) return;
        if (action == FdLeakWatchdog.ACTION_RECYCLE_VO_GPU_NEXT) {
            if (!hasValidAttachedSurface()) {
                fdLeakWatchdog.cancelPendingRecycleVerification();
                return;
            }
            AppLog.w(
                    "MpvPlayer",
                    "Detected open FD growth on DV5 vo=gpu-next (openFds="
                            + openFds
                            + ", baseline="
                            + fdLeakWatchdog.baselineFds()
                            + "); recycling EGL VO context to reclaim sync_file FDs");
            freezeWatchdog.resetStallWindow();
            if (!rebindAttachedSurfaceVo("gpu-next", lastSurfaceWidth, lastSurfaceHeight)) {
                fdLeakWatchdog.cancelPendingRecycleVerification();
            }
            return;
        }
        if (action == FdLeakWatchdog.ACTION_DOWNGRADE_VO_GPU) {
            AppLog.w(
                    "MpvPlayer",
                    "Detected sustained open FD leak on vo=gpu-next (openFds="
                            + openFds
                            + ", baseline="
                            + fdLeakWatchdog.baselineFds()
                            + "); forcing vo=gpu to prevent 32768 FD SIGSEGV");
            voFallbackForcedToGpu = true;
            if (!requiresDv5GpuNext) {
                processObservedGpuNextFdLeak = true;
            }
            configuredVo = "gpu";
            syncDolbyVisionFallbackShader();
            freezeWatchdog.resetStallWindow();
            if (hasValidAttachedSurface()) {
                if (rebindAttachedSurfaceVo("gpu", lastSurfaceWidth, lastSurfaceHeight)) {
                    resyncVideoPipelineAfterVoRecovery();
                }
            }
            return;
        }
        if (action == FdLeakWatchdog.ACTION_ESCALATE_ENGINE) {
            AppLog.w(
                    "MpvPlayer",
                    "Open FDs remained critically high on MPV (openFds="
                            + openFds
                            + ", vo="
                            + configuredVo
                            + ", dv5="
                            + requiresDv5GpuNext
                            + "); escalating before 32768 FD exhaustion crash");
            if (!requiresDv5GpuNext && (usingGpuNext || fdLeakWatchdog.hasDowngradedToGpu())) {
                voFallbackForcedToGpu = true;
                processObservedGpuNextFdLeak = true;
            }
            main.removeCallbacks(freezeWatchdogTick);
            lastError = "MPV_FD_LEAK_DETECTED";
            if (errorListener != null) {
                errorListener.onError(MpvPlayer.this, ERROR_WHAT_FD_LEAK, 0);
            }
        }
    }

    private void syncDolbyVisionFallbackShader() {
        if (released || !initialized) return;
        String activeHw =
                (hwdecCurrent != null && !hwdecCurrent.isEmpty()) ? hwdecCurrent : configuredHwdec;
        int shaderMode =
                resolveDolbyVisionP5ShaderMode(
                        dolbyVisionProfile, videoColorMatrix, videoGamma, activeHw, configuredVo);
        String chosenDoviShader = "";
        if (shaderMode == DOVI_SHADER_FORCE_IPT) {
            chosenDoviShader =
                    resolveForceIptShaderPath(
                            videoGamma, doviP5ForceIptShaderPath, doviP5ForceIptSdrShaderPath);
        } else if (shaderMode != DOVI_SHADER_NONE && !doviP5ShaderPath.isEmpty()) {
            chosenDoviShader = doviP5ShaderPath;
        } else if (shouldEngageTranscodedDoviSdrFix()
                && !"mediacodec".equalsIgnoreCase(activeHw == null ? "" : activeHw.trim())) {
            chosenDoviShader =
                    !doviP5ForceIptSdrShaderPath.isEmpty()
                            ? doviP5ForceIptSdrShaderPath
                            : doviP5ForceIptShaderPath;
        }
        boolean wantDoviShader = !chosenDoviShader.isEmpty();
        String chosenSdrToHdr =
                (sdrToHdrActive
                                && !wantDoviShader
                                && !isHdrVideo()
                                && !"mediacodec"
                                        .equalsIgnoreCase(activeHw == null ? "" : activeHw.trim()))
                        ? sdrToHdrShaderPath
                        : "";
        String desired =
                buildGlslShaderList(
                        chosenDoviShader,
                        chosenSdrToHdr,
                        anime4kActive ? anime4kShaderPath : "");
        if (desired.equals(appliedGlslShaders) && wantDoviShader == doviP5ShaderActive) {
            return;
        }
        try {
            MPVLib.setPropertyString("glsl-shaders", desired);
            appliedGlslShaders = desired;
            if (wantDoviShader != doviP5ShaderActive) {
                doviP5ShaderActive = wantDoviShader;
                AppLog.i(
                        "MpvPlayer",
                        wantDoviShader
                                ? "DV5 IPT-PQ-C2 GPU shader engaged (mode="
                                        + shaderMode
                                        + ", vo="
                                        + configuredVo
                                        + ", cm="
                                        + videoColorMatrix
                                        + ", gamma="
                                        + videoGamma
                                        + ", hwdec="
                                        + activeHw
                                        + ")"
                                : "DV5 IPT-PQ-C2 GPU shader disengaged (profile="
                                        + dolbyVisionProfile
                                        + ", cm="
                                        + videoColorMatrix
                                        + ")");
            }
        } catch (Throwable error) {
            AppLog.w("MpvPlayer", "failed to update glsl-shaders for DV5 fallback", error);
        }
    }

    private void forceReopenSoftwareDecoderForDolbyVision() {
        if (released || !initialized) return;
        try {
            boolean hadSurface = hasValidAttachedSurface();
            if (hadSurface) {
                MPVLib.setPropertyString("vo", "null");
            }
            MPVLib.setPropertyString("hwdec-codecs", "");
            MPVLib.setPropertyString("hwdec", "no");
            MPVLib.setPropertyString("vid", "no");
            MPVLib.setPropertyString("vid", "auto");
            hwdecCurrent = "no";
            syncDolbyVisionFallbackShader();
            if (hadSurface) {
                rebindAttachedSurfaceVo(configuredVo, lastSurfaceWidth, lastSurfaceHeight);
            }
        } catch (Throwable error) {
            AppLog.w("MpvPlayer", "forceReopenSoftwareDecoderForDolbyVision failed", error);
        }
    }

    private void ensureDolbyVisionPipeline() {
        if (released || !initialized) return;
        try {
            boolean wasMediaCodecActive = isMediaCodecHwdec(hwdecCurrent);
            boolean switchedNow = false;
            boolean wantGpuNext =
                    !voFallbackForcedToGpu
                            && requiresGpuNextForDolbyVision(
                                    dolbyVisionProfile,
                                    videoColorMatrix,
                                    videoGamma,
                                    isEffectiveForcedDoviSw(),
                                    doviSwSwitched);
            if (!doviSwSwitched || !"no".equalsIgnoreCase(configuredHwdec) || wasMediaCodecActive) {
                String prevHwdec = configuredHwdec;
                doviSwSwitched = true;
                switchedNow = wasMediaCodecActive || !"no".equalsIgnoreCase(prevHwdec);
                configuredHwdec = "no";
                MPVLib.setPropertyString("hwdec-codecs", "");
                MPVLib.setPropertyString("hwdec", "no");
                applyBrightSdrToneMappingProperties();
                wantGpuNext =
                        !voFallbackForcedToGpu
                                && requiresGpuNextForDolbyVision(
                                        dolbyVisionProfile,
                                        videoColorMatrix,
                                        videoGamma,
                                        isEffectiveForcedDoviSw(),
                                        doviSwSwitched);
                String targetVo = wantGpuNext ? "gpu-next" : "gpu";
                if (wasMediaCodecActive) {
                    if (prepared) {
                        configuredVo = targetVo;
                        forceReopenSoftwareDecoderForDolbyVision();
                    } else {
                        pendingDoviDecoderReopen = true;
                    }
                }
                AppLog.i(
                        "MpvPlayer",
                        "Dolby Vision detected (profile="
                                + dolbyVisionProfile
                                + ", cm="
                                + videoColorMatrix
                                + ", prim="
                                + videoPrimaries
                                + ", levels="
                                + videoColorLevels
                                + "); using hwdec=no + vo="
                                + targetVo);
            }
            if (wantGpuNext && !"gpu-next".equalsIgnoreCase(configuredVo)) {
                configuredVo = "gpu-next";
                if (hasValidAttachedSurface()) {
                    rebindAttachedSurfaceVo("gpu-next", lastSurfaceWidth, lastSurfaceHeight);
                } else {
                    syncDolbyVisionFallbackShader();
                }
            } else if (!wantGpuNext && "gpu-next".equalsIgnoreCase(configuredVo)) {
                configuredVo = "gpu";
                if (hasValidAttachedSurface()) {
                    rebindAttachedSurfaceVo("gpu", lastSurfaceWidth, lastSurfaceHeight);
                } else {
                    syncDolbyVisionFallbackShader();
                }
            } else {
                syncDolbyVisionFallbackShader();
            }
            // If we switched away from MediaCodec mid-stream, flush to the nearest IDR keyframe so
            // software HEVC never starts mid-GOP on a Y=128 gray P-frame. When loadfile is still
            // in flight (!prepared), defer the seek to handleFileLoaded() so pre-prepared track
            // setup is never interrupted while still guaranteeing a t=0 IDR flush once loaded.
            if (switchedNow) {
                if (prepared) {
                    pendingDoviKeyframeResync = false;
                    PendingSeek ps = pendingSeek.get();
                    long nowMs = SystemClock.elapsedRealtime();
                    double pTarget = ps != null ? ps.targetSec : -1.0;
                    long pIssued = ps != null ? ps.issuedAtMs : 0L;
                    boolean usePending = isFreshPendingSeek(pTarget, pIssued, nowMs);
                    double resyncSec = resolveResyncTargetSec(positionSec, pTarget, pIssued, nowMs);
                    String seekMode = usePending ? "absolute" : "absolute+keyframes";
                    MPVLib.command(
                            new String[] {
                                "seek", String.format(Locale.ROOT, "%.3f", resyncSec), seekMode
                            });
                } else if (loadfileDispatched) {
                    pendingDoviKeyframeResync = true;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean isHdrVideo() {
        return !released
                && (dolbyVisionProfile > 0
                        || isHdrGammaOrCodec(videoGamma, videoCodec, videoColorMatrix));
    }

    @Override
    public boolean outputsHdrSurface() {
        return supportsAndroidEglHdrPassthrough();
    }

    @Override
    public String activeVideoMimeType() {
        if (released) return "";
        if (dolbyVisionProfile > 0) return "video/dolby-vision";
        return normalizeVideoMime(videoCodec, videoColorMatrix);
    }

    @Override
    public void setSubtitleListener(SubtitleListener listener) {
        onMain(
                () -> {
                    subtitleListener = listener;
                    return null;
                });
    }

    @Override
    public void setCuesListener(CueListener listener) {}

    @Override
    public void setOptions(JSONObject metadata) {
        onMain(
                () -> {
                    checkState();
                    options = new JSONObject(metadata.toString());
                    autoSwitchedToSdrSibling = false;
                    JSONObject drm = options.optJSONObject("drm");
                    String scheme =
                            drm == null
                                    ? options.optString("drmScheme")
                                    : drm.optString("scheme", drm.optString("type"));
                    if (!scheme.isEmpty()) {
                        throw new IllegalArgumentException("此 DRM 来源请使用 Media3 播放器");
                    }
                    boolean deferAdaptiveSdr =
                            !outputsHdrSurface() && isAdaptiveMultiTrackManifest();
                    if (!deferAdaptiveSdr && isEffectiveForcedDoviSw()) {
                        ensureDolbyVisionPipeline();
                    }
                    return null;
                });
    }

    @Override
    public void prepareAsync() {
        onMain(
                () -> {
                    checkState();
                    if (mediaUri == null) throw new IllegalStateException("No media item");
                    prepared = false;
                    pausedForCache = false;
                    notifyBufferingChanged(false);
                    surfaceFrameCount.set(0L);
                    surfaceFirstFrameReady = false;
                    main.removeCallbacks(deferredInterpolationEnableTask);
                    suspendMotionInterpolationForSurfaceDetach();
                    interpolationHealthGuard.resetForNewLoad(SystemClock.elapsedRealtime(), 0.0);
                    loadGeneration++;
                    eofReached = false;
                    eofObservedForLoad = false;
                    completionDispatched = false;
                    activeAppAiTrackSid = -1;
                    activeAppAiTrackUri = "";
                    cacheEndMs = 0;
                    positionSec = 0;
                    durationSec = 0;
                    firstFrameMs = -1;
                    displayDrops = decoderDrops = -1;
                    voDelayedFrames = 0;
                    estimatedVfFps = -1.0;
                    estimatedVfFpsKnown = false;
                    voFallbackForcedToGpu =
                            isCurrentDeviceUnsafeGpuNextMali() || processObservedGpuNextFdLeak;
                    freezeWatchdog.reset();
                    fdLeakWatchdog.reset();
                    fdProbeGeneration++;
                    lastFdProbeDispatchMs = 0L;
                    lastSampledOpenFds = -1;
                    main.removeCallbacks(freezeWatchdogTick);
                    deliveredWidth = deliveredHeight = 0;
                    videoCodec = "";
                    audioCodec = "";
                    fileFormat = "";
                    hwdecCurrent = "";
                    videoGamma = "";
                    dolbyVisionProfile = -1;
                    videoColorMatrix = "";
                    videoPrimaries = "";
                    videoColorLevels = "";
                    videoPixelFormat = "";
                    videoHwPixelFormat = "";
                    videoSigPeak = -1.0;
                    sourceVideoWidth = 0;
                    sourceVideoHeight = 0;
                    videoBitrateBps = -1.0;
                    audioBitrateBps = -1.0;
                    containerFps = -1.0;
                    avsyncSec = Double.NaN;
                    audioSampleRate = -1;
                    audioChannels = -1;
                    audioHrChannels = "";
                    currentAo = "";
                    currentVo = "";
                    audioOutFormat = "";
                    audioOutSampleRate = -1;
                    audioOutChannels = -1;
                    audioOutHrChannels = "";
                    audioFilters = "";
                    demuxerCacheDurationSec = -1.0;
                    demuxerCacheFwBytes = -1L;
                    demuxerCacheTotalBytes = -1L;
                    cacheSpeedBps = -1L;
                    mpvFileSizeBytes = -1L;
                    doviSwSwitched = false;
                    resetToneMappingPropertiesIfDisabled();
                    sdrTrackCheckedOnLoad = false;
                    loadfileDispatched = false;
                    pendingDoviKeyframeResync = false;
                    pendingDoviDecoderReopen = false;
                    pendingSeek.set(null);
                    autoSwitchedToSdrSibling = false;
                    doviP5ShaderActive = false;
                    autoSkippedHdrTrackIds.clear();
                    manualVideoTrackIndex = -1;
                    SharedPreferences mobileSp = context.getSharedPreferences(Prefs.MOBILE_FILE, 0);
                    boolean nextHdrBoost = mobileSp.getBoolean(Prefs.HDR_BRIGHT_BOOST, true);
                    if (nextHdrBoost != hdrBrightBoostActive) {
                        hdrBrightBoostActive = nextHdrBoost;
                        brightToneMappingApplied = false;
                    }
                    sdrToHdrActive = mobileSp.getBoolean(Prefs.SDR_TO_HDR_ENABLED, false);
                    autoDolbyTranscodeFixActive =
                            mobileSp.getBoolean(Prefs.DOLBY_TRANSCODE_COLOR_FIX, true);
                    String optSite = options != null ? options.optString("_siteKey", "") : "";
                    String optVid = options != null ? options.optString("_videoKey", "") : "";
                    manualVideoDoviTranscodeFix =
                            (options != null && options.optBoolean("_forceDoviTranscodeFix"))
                                    || isVideoForceDoviTranscodeFix(optSite, optVid);
                    if (sdrToHdrActive && sdrToHdrShaderPath.isEmpty()) {
                        File sdrHdrFile = extractSdrToHdrShader(context);
                        sdrToHdrShaderPath =
                                sdrHdrFile != null && sdrHdrFile.isFile()
                                        ? sdrHdrFile.getAbsolutePath()
                                        : "";
                    }
                    boolean adaptiveSdrCandidate =
                            !outputsHdrSurface() && isAdaptiveMultiTrackManifest();
                    boolean forceDovi = !adaptiveSdrCandidate && isEffectiveForcedDoviSw();
                    String siteHint =
                            options != null
                                    ? (options.optString("_siteKey", "")
                                            + " "
                                            + options.optString("_siteName", "")
                                            + " "
                                            + options.optString("_siteApi", ""))
                                    : "";
                    String lineHint =
                            options != null
                                    ? (options.optString("_lineName", "")
                                            + " "
                                            + options.optString("_lineRawName", ""))
                                    : "";
                    boolean preflightHdr =
                            !adaptiveSdrCandidate
                                    && hdrToneMappingActive
                                    && isLikelyHdrPreflight(
                                            mediaUri.toString(),
                                            options != null
                                                    ? options.optString("_episodeName", "")
                                                    : "",
                                            lineHint,
                                            siteHint,
                                            options != null
                                                    ? options.optString("_videoTitle", "")
                                                    : "");
                    boolean forceHdrOrDovi = forceDovi || preflightHdr;
                    int decoderMode = prefs.getInt(Prefs.DECODER_MODE, 0);
                    String unsafeCsv = prefs.getString(Prefs.MPV_UNSAFE_DIRECT_CODECS, "");
                    boolean freezeRetry =
                            options != null
                                    && options.optBoolean(
                                            PlaybackController.MEDIA_KEY_MPV_FREEZE_RETRY);
                    String freezeFromHwdec =
                            options != null
                                    ? options.optString(
                                            PlaybackController.MEDIA_KEY_MPV_FREEZE_FROM_HWDEC, "")
                                    : "";
                    String desiredInitialHwdec =
                            resolveRetryHwdecAfterFreeze(
                                    selectInitialHwdecMode(
                                            decoderMode,
                                            anime4kActive
                                                    || sdrToHdrActive
                                                    || manualVideoDoviTranscodeFix,
                                            hdrToneMappingActive,
                                            forceHdrOrDovi,
                                            unsafeCsv,
                                            "",
                                            isMotionInterpolationWanted()),
                                    freezeRetry,
                                    freezeFromHwdec);
                    boolean fdRetry =
                            options != null
                                    && options.optBoolean(
                                            PlaybackController.MEDIA_KEY_MPV_FD_RETRY);
                    if (freezeRetry || fdRetry) {
                        voFallbackForcedToGpu = true;
                    }
                    if (!desiredInitialHwdec.equalsIgnoreCase(configuredHwdec)) {
                        configuredHwdec = desiredInitialHwdec;
                        try {
                            MPVLib.setPropertyString(
                                    "hwdec-codecs",
                                    "no".equalsIgnoreCase(configuredHwdec) ? "" : "all");
                            MPVLib.setPropertyString("hwdec", configuredHwdec);
                        } catch (Throwable ignored) {
                        }
                    } else if (!"no".equalsIgnoreCase(configuredHwdec)) {
                        try {
                            MPVLib.setPropertyString("hwdec-codecs", "all");
                        } catch (Throwable ignored) {
                        }
                    }
                    String baselineShaders =
                            buildGlslShaderList(
                                    manualVideoDoviTranscodeFix ? doviP5ForceIptSdrShaderPath : "",
                                    (!manualVideoDoviTranscodeFix
                                                    && sdrToHdrActive
                                                    && !forceHdrOrDovi)
                                            ? sdrToHdrShaderPath
                                            : "",
                                    anime4kActive ? anime4kShaderPath : "");
                    if (!baselineShaders.equals(appliedGlslShaders)) {
                        MPVLib.setPropertyString("glsl-shaders", baselineShaders);
                        appliedGlslShaders = baselineShaders;
                    }
                    String desiredInitialVo =
                            resolveEffectiveVoForPipeline(
                                    isCurrentDeviceUnsafeGpuNextMali(),
                                    voFallbackForcedToGpu,
                                    isBundledLibplaceboSyncLeakVulnerable(),
                                    forceDovi,
                                    anime4kActive,
                                    hdrToneMappingActive,
                                    forceHdrOrDovi);
                    if (!desiredInitialVo.equalsIgnoreCase(configuredVo)) {
                        configuredVo = desiredInitialVo;
                        if (hasValidAttachedSurface()) {
                            rebindAttachedSurfaceVo(
                                    configuredVo, lastSurfaceWidth, lastSurfaceHeight);
                        }
                    }
                    prepareStarted = SystemClock.elapsedRealtime();
                    if (forceDovi) {
                        ensureDolbyVisionPipeline();
                    }

                    String userAgent = defaultUserAgent(context);
                    String referer = "";
                    MPVLib.setPropertyString("http-header-fields", "");
                    JSONObject preExtra = options != null ? options.optJSONObject("extra") : null;
                    String preExtraAudio = preExtra == null ? "" : preExtra.optString("audio", "");
                    Map<String, String> mergedHeaders = new LinkedHashMap<>(headers);
                    MoviePlayer.applyDefaultOriginHeaders(mediaUri.toString(), mergedHeaders);
                    if (Cms.isHttp(preExtraAudio)) {
                        MoviePlayer.applyDefaultOriginHeaders(preExtraAudio, mergedHeaders);
                    }
                    String headerHost =
                            ProxyAddress.isLoopbackHost(mediaUri.getHost())
                                            && Cms.isHttp(preExtraAudio)
                                    ? Uri.parse(preExtraAudio).getHost()
                                    : mediaUri.getHost();
                    Map<String, String> effectiveHeaders =
                            ProxyAddress.sanitizeLoopbackHeaders(headerHost, mergedHeaders);
                    for (Map.Entry<String, String> entry : effectiveHeaders.entrySet()) {
                        String key = entry.getKey();
                        String value = entry.getValue();
                        if (key == null || value == null || value.isEmpty()) continue;
                        if (key.equalsIgnoreCase("User-Agent")) {
                            userAgent = value;
                        } else if (key.equalsIgnoreCase("Referer")) {
                            referer = value;
                        } else if (!key.equalsIgnoreCase("Host")) {
                            MPVLib.command(
                                    new String[] {
                                        "change-list",
                                        "http-header-fields",
                                        "append",
                                        key + ": " + value
                                    });
                        }
                    }
                    MPVLib.setPropertyString("user-agent", userAgent);
                    MPVLib.setPropertyString("referrer", referer);
                    boolean isLocal = shouldDisableMpvCachePause(mediaUri.toString());
                    boolean is64Bit = is64BitProcess();
                    try {
                        // Keep async demuxer thread active (cache=yes) for both local and remote
                        // media so Android FUSE I/O never stalls playback, while turning off
                        // cache-pause and using compact bounded buffers for local cached files.
                        MPVLib.setPropertyString("cache", "yes");
                        MPVLib.setPropertyString("cache-pause", isLocal ? "no" : "yes");
                        MPVLib.setPropertyString(
                                "demuxer-max-bytes",
                                String.valueOf(
                                        isLocal
                                                ? resolveLocalDemuxerBufferBytes(is64Bit)
                                                : remoteMaxBufferBytes));
                        MPVLib.setPropertyString(
                                "demuxer-max-back-bytes",
                                String.valueOf(
                                        isLocal
                                                ? resolveLocalDemuxerBackBytes(is64Bit)
                                                : remoteBackBufferBytes));
                        MPVLib.setPropertyString(
                                "demuxer-readahead-secs",
                                String.valueOf(
                                        isLocal
                                                ? resolveLocalDemuxerReadaheadSecs(is64Bit)
                                                : remoteBufferSeconds));
                    } catch (Throwable ignored) {
                    }
                    final String loadTarget = resolveMpvLoadTarget(mediaUri);
                    final String lavfDemuxerOpts = resolveLavfDemuxerOptions(mediaUri);
                    final long loadSerial = ++deferredLoadSerial;
                    deferredLoadTask = null;
                    final Runnable runLoad =
                            () -> {
                                if (released || !initialized || loadSerial != deferredLoadSerial) {
                                    return;
                                }
                                try {
                                    MPVLib.setPropertyString("demuxer-lavf-o", lavfDemuxerOpts);
                                    MPVLib.setPropertyBoolean("pause", Boolean.TRUE);
                                    loadfileDispatched = true;
                                    MPVLib.command(
                                            new String[] {"loadfile", loadTarget, "replace"});
                                } catch (RuntimeException error) {
                                    AppLog.w("MpvPlayer", "prepareAsync loadfile failed", error);
                                    main.post(
                                            () -> {
                                                if (!released && errorListener != null) {
                                                    lastError = "MPV_LOAD_FAILED";
                                                    errorListener.onError(MpvPlayer.this, -1, 0);
                                                }
                                            });
                                }
                            };
                    if (hasValidAttachedSurface()) {
                        runLoad.run();
                    } else {
                        // Wait briefly for TextureView.SurfaceTexture to attach and activate vo
                        // BEFORE loadfile so direct MediaCodec hwdec never initializes headless.
                        deferredLoadTask = runLoad;
                        main.postDelayed(
                                () -> {
                                    if (released
                                            || !initialized
                                            || loadSerial != deferredLoadSerial) {
                                        return;
                                    }
                                    Runnable pending = deferredLoadTask;
                                    if (pending != null) {
                                        deferredLoadTask = null;
                                        pending.run();
                                    }
                                },
                                SURFACE_WAIT_FOR_LOAD_MS);
                    }
                    return null;
                });
    }

    @Override
    public void start() {
        onMain(
                () -> {
                    checkState();
                    wantPlay = true;
                    if (audio != null && !focusHeld) {
                        focusHeld =
                                audio.requestAudioFocus(
                                                focusChange,
                                                AudioManager.STREAM_MUSIC,
                                                AudioManager.AUDIOFOCUS_GAIN)
                                        == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
                    }
                    MPVLib.setPropertyBoolean("pause", Boolean.FALSE);
                    paused = false;
                    interpolationHealthGuard.resetClockWindow(
                            SystemClock.elapsedRealtime(), Math.max(0.0, positionSec));
                    if (prepared) {
                        scheduleFreezeWatchdog();
                        if (isMotionInterpolationWanted()) {
                            main.removeCallbacks(deferredInterpolationEnableTask);
                            main.postDelayed(deferredInterpolationEnableTask, 150L);
                        }
                    }
                    return null;
                });
    }

    @Override
    public void pause() {
        onMain(
                () -> {
                    wantPlay = false;
                    main.removeCallbacks(freezeWatchdogTick);
                    main.removeCallbacks(deferredInterpolationEnableTask);
                    freezeWatchdog.resetStallWindow();
                    interpolationHealthGuard.resetClockWindow(
                            SystemClock.elapsedRealtime(), Math.max(0.0, positionSec));
                    if (!released && initialized) {
                        MPVLib.setPropertyBoolean("pause", Boolean.TRUE);
                        paused = true;
                    }
                    return null;
                });
    }

    @Override
    public void seekTo(int ms) {
        onMain(
                () -> {
                    cacheEndMs = 0;
                    eofReached = false;
                    eofObservedForLoad = false;
                    completionDispatched = false;
                    freezeWatchdog.resetStallWindow();
                    checkState();
                    double seconds = Math.max(0, ms) / 1000.0;
                    interpolationHealthGuard.markSeek(SystemClock.elapsedRealtime(), seconds);
                    pendingSeek.set(new PendingSeek(seconds, SystemClock.elapsedRealtime()));
                    MPVLib.command(
                            new String[] {
                                "seek", String.format(Locale.ROOT, "%.3f", seconds), "absolute"
                            });
                    // Do NOT optimistically overwrite positionSec before libmpv confirms time-pos,
                    // so failed or stalled seeks never leak an unreached target into WatchHistory.
                    return null;
                });
    }

    @Override
    public void seekToFast(int ms) {
        onMain(
                () -> {
                    cacheEndMs = 0;
                    eofReached = false;
                    eofObservedForLoad = false;
                    completionDispatched = false;
                    freezeWatchdog.resetStallWindow();
                    checkState();
                    double seconds = Math.max(0, ms) / 1000.0;
                    interpolationHealthGuard.markSeek(SystemClock.elapsedRealtime(), seconds);
                    pendingSeek.set(new PendingSeek(seconds, SystemClock.elapsedRealtime()));
                    MPVLib.command(
                            new String[] {
                                "seek",
                                String.format(Locale.ROOT, "%.3f", seconds),
                                "absolute+keyframes"
                            });
                    return null;
                });
    }

    @Override
    public boolean isPlaying() {
        return !released && prepared && !paused;
    }

    @Override
    public int getBufferedPosition() {
        return released || !prepared ? 0 : cacheEndMs;
    }

    @Override
    public int getCurrentPosition() {
        return released
                ? 0
                : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, Math.round(positionSec * 1000.0)));
    }

    @Override
    public int getDuration() {
        return released
                ? 0
                : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, Math.round(durationSec * 1000.0)));
    }

    @Override
    public int getVideoWidth() {
        return released ? 0 : width;
    }

    @Override
    public int getVideoHeight() {
        return released ? 0 : height;
    }

    @Override
    public int getAudioSessionId() {
        return 0;
    }

    public void applyLoudnessBoost(int boostDb) {
        onMain(
                () -> {
                    if (!released && initialized) {
                        int clamped = Math.max(0, Math.min(15, boostDb));
                        MPVLib.setPropertyInt("volume", Math.min(200, 100 + clamped * 6));
                    }
                    return null;
                });
    }

    @Override
    public long getFirstFrameMs() {
        return firstFrameMs > 0 ? firstFrameMs : -1L;
    }

    @Override
    public String getLastError() {
        return lastError;
    }

    @Override
    public String getFailureMessage(int code) {
        return "MPV 引擎未能播放当前流。可切换 Media3 或刷新线路重试。";
    }

    @Override
    public String videoResolution() {
        if (released || width <= 0 || height <= 0) return "分辨率未知";
        int longEdge = Math.max(width, height);
        String tier =
                longEdge >= 3800
                        ? "4K "
                        : longEdge >= 2500
                                ? "2K "
                                : longEdge >= 1900 ? "1080P " : longEdge >= 1200 ? "720P " : "";
        StringBuilder sb = new StringBuilder();
        sb.append(tier).append(width).append(" × ").append(height);
        if (!videoCodec.isEmpty()) sb.append(" · ").append(videoCodec.toUpperCase(Locale.ROOT));
        if (!audioCodec.isEmpty()) sb.append(" · ").append(audioCodec.toUpperCase(Locale.ROOT));
        sb.append(" · MPV");
        if (anime4kActive) sb.append(" Anime4K");
        if (motionInterpolationApplied) sb.append(" 60帧插帧");
        return sb.toString();
    }

    @Override
    public String activeEngineShortLabel() {
        return "MPV";
    }

    @Override
    public List<String> mediaBadges() {
        if (released) return Collections.emptyList();
        String effectiveColorMatrix = dolbyVisionProfile > 0 ? "dolbyvision" : videoColorMatrix;
        return buildMediaBadges(
                width,
                height,
                videoCodec,
                audioCodec,
                videoGamma,
                effectiveColorMatrix,
                hwdecCurrent,
                anime4kActive);
    }

    @Override
    public JSONObject decoderDiagnostics() {
        JSONObject info = new JSONObject();
        try {
            info.put("engine", "mpv");
            info.put("playing", prepared && !paused && !released);
            info.put("playback_speed", speed);
            info.put("position_ms", (long) Math.max(0.0, positionSec * 1000.0));
            info.put("duration_ms", (long) Math.max(0.0, durationSec * 1000.0));
            info.put("vo", currentVo.isEmpty() ? configuredVo : currentVo);
            info.put("hwdec", hwdecCurrent.isEmpty() ? configuredHwdec : hwdecCurrent);
            info.put("video_decoder", hwdecCurrent.isEmpty() ? configuredHwdec : hwdecCurrent);
            info.put("audio_decoder", audioCodec);
            info.put("video_mime", videoCodec);
            info.put("file_format", fileFormat);
            info.put("media_uri", mediaUri != null ? mediaUri.toString() : "");
            info.put("video_colormatrix", videoColorMatrix);
            info.put("color_space", videoPrimaries);
            info.put("color_transfer", videoGamma);
            info.put("color_range", videoColorLevels);
            info.put("pixel_format", videoPixelFormat);
            info.put("hw_pixel_format", videoHwPixelFormat);
            if (videoSigPeak > 0.0) info.put("sig_peak", videoSigPeak);
            if (displayDrops >= 0) info.put("vo_dropped_frames", displayDrops);
            if (decoderDrops >= 0) info.put("decoder_dropped_frames", decoderDrops);
            if (voDelayedFrames > 0) info.put("vo_delayed_frames", voDelayedFrames);
            if (estimatedVfFpsKnown && estimatedVfFps > 0.0) info.put("live_fps", estimatedVfFps);
            if (containerFps > 0.0) info.put("frame_rate", containerFps);
            if (videoBitrateBps > 0.0) info.put("video_bitrate", (long) videoBitrateBps);
            if (audioBitrateBps > 0.0) info.put("audio_bitrate", (long) audioBitrateBps);
            if (!Double.isNaN(avsyncSec)) info.put("avsync_ms", avsyncSec * 1000.0);
            info.put("dolby_vision_profile", dolbyVisionProfile);
            info.put("dovi_p5_fallback_shader", doviP5ShaderActive);
            info.put(
                    "target_colorspace_hint",
                    resolveTargetColorspaceHint(supportsAndroidEglHdrPassthrough()));
            info.put("audio_mime", audioCodec);
            if (audioSampleRate > 0) info.put("sample_rate", audioSampleRate);
            if (audioChannels > 0) info.put("channels", audioChannels);
            if (!audioHrChannels.isEmpty()) info.put("audio_hr_channels", audioHrChannels);
            if (!currentAo.isEmpty()) info.put("audio_ao", currentAo);
            if (!audioOutFormat.isEmpty()) info.put("audio_out_format", audioOutFormat);
            if (audioOutSampleRate > 0) info.put("audio_out_sample_rate", audioOutSampleRate);
            if (audioOutChannels > 0) info.put("audio_out_channels", audioOutChannels);
            if (!audioOutHrChannels.isEmpty())
                info.put("audio_out_hr_channels", audioOutHrChannels);
            if (!audioFilters.isEmpty()) info.put("audio_filters", audioFilters);
            if (demuxerCacheDurationSec >= 0.0) {
                info.put("buffered_ms", (long) (demuxerCacheDurationSec * 1000.0));
            } else if (cacheEndMs > 0) {
                long remain = cacheEndMs - (long) Math.max(0.0, positionSec * 1000.0);
                if (remain >= 0L) info.put("buffered_ms", remain);
            }
            if (demuxerCacheFwBytes >= 0L) info.put("buffer_allocated_bytes", demuxerCacheFwBytes);
            if (demuxerCacheTotalBytes >= 0L)
                info.put("buffer_total_bytes", demuxerCacheTotalBytes);
            if (cacheSpeedBps >= 0L) info.put("cache_speed_bps", cacheSpeedBps);
            if (mpvFileSizeBytes > 0L) info.put("file_size_bytes", mpvFileSizeBytes);
            info.put("width", sourceVideoWidth > 0 ? sourceVideoWidth : width);
            info.put("height", sourceVideoHeight > 0 ? sourceVideoHeight : height);
            info.put("display_width", width);
            info.put("display_height", height);
            info.put("anime4k", anime4kActive);
            info.put("motion_interpolation_mode", motionInterpolationMode);
            info.put("motion_interpolation_active", motionInterpolationApplied);
            info.put("hdr_tone_mapping", hdrToneMappingActive);
            info.put("first_frame_ms", firstFrameMs);
            info.put("libplacebo_sync_guard", isBundledLibplaceboSyncLeakVulnerable());
            if (lastSampledOpenFds >= 0) {
                info.put("open_fds", lastSampledOpenFds);
            }
        } catch (Exception ignored) {
        }
        return info;
    }

    @Override
    public String playbackInfo() {
        StringBuilder sb = new StringBuilder("MPV (");
        sb.append(configuredVo).append(")\n视频：");
        sb.append(videoCodec.isEmpty() ? "尚未识别" : videoCodec)
                .append(" · ")
                .append(hwdecCurrent.isEmpty() ? configuredHwdec : hwdecCurrent)
                .append("\n音频：")
                .append(audioCodec.isEmpty() ? "尚未识别" : audioCodec)
                .append("\n")
                .append(width)
                .append(" × ")
                .append(height);
        if (hdrToneMappingActive) {
            sb.append(
                    "gpu-next".equalsIgnoreCase(configuredVo)
                            ? "\nHDR 映射：libplacebo BT.2390 色调映射"
                            : "\nHDR 映射：GPU BT.2390 色调映射");
        }
        if (anime4kActive) sb.append("\n超分滤镜：Anime4K CNN x2");
        if (motionInterpolationMode > INTERPOLATION_OFF) {
            sb.append("\n视频插帧：")
                    .append(Prefs.motionInterpolationShortLabel(motionInterpolationMode))
                    .append(
                            interpolationHealthGuard.isCircuitBroken()
                                    ? "（时钟异常已自动回退常规同步）"
                                    : (motionInterpolationApplied
                                            ? String.format(
                                                    Locale.ROOT,
                                                    "（生效中 · %.0fHz）",
                                                    lastAppliedDisplayRefreshHz > 0
                                                            ? lastAppliedDisplayRefreshHz
                                                            : 60.0)
                                            : "（当前帧率/倍速自动旁路省电）"));
        }
        if (!lastError.isEmpty()) sb.append("\n").append(lastError);
        return sb.toString();
    }

    private volatile int activeAppAiTrackSid = -1;
    private volatile String activeAppAiTrackUri = "";

    static boolean isAppGeneratedAiMpvTrack(JSONObject track, int activeAiSid, String activeAiUri) {
        if (track == null || !track.optBoolean("external", false)) return false;
        int id = track.optInt("id", -1);
        if (activeAiSid > 0 && id == activeAiSid) return true;
        String extFile = track.optString("external-filename", "").trim();
        return activeAiUri != null && !activeAiUri.isEmpty() && activeAiUri.equals(extFile);
    }

    @Override
    public boolean isAppGeneratedAiSubtitleTrack(int trackIndex) {
        if (trackIndex < 0) return false;
        final int sid = activeAppAiTrackSid;
        final String uriStr = activeAppAiTrackUri;
        if (sid <= 0 && (uriStr == null || uriStr.isEmpty())) return false;
        return onMain(
                () -> {
                    List<JSONObject> tracks = mpvTracks(C.TRACK_TYPE_TEXT);
                    if (trackIndex >= tracks.size()) return false;
                    return isAppGeneratedAiMpvTrack(tracks.get(trackIndex), sid, uriStr);
                });
    }

    /**
     * Pure-JVM deduplication planner for libmpv external subtitle upsert: emits {@code sub-remove}
     * ONLY for prior external matching/app-AI tracks (never removing embedded source tracks that
     * merely carry an "AI " title prefix) followed by a single {@code sub-add ... select} command
     * so progressive updates and cache hits never duplicate subtitle tracks or trigger reload.
     */
    static List<String[]> planExternalSubtitleUpsertCommands(
            List<JSONObject> existingSubTracks, String targetUri, String trackName) {
        return planExternalSubtitleUpsertCommands(
                existingSubTracks,
                targetUri,
                trackName,
                -1,
                "",
                AiSubtitleTranslator.AI_TRACK_NAME.equals(
                        trackName == null ? "" : trackName.trim()));
    }

    static List<String[]> planExternalSubtitleUpsertCommands(
            List<JSONObject> existingSubTracks,
            String targetUri,
            String trackName,
            int priorAiSid,
            String priorAiUri,
            boolean appGeneratedAi) {
        List<String[]> cmds = new ArrayList<>();
        if (targetUri == null || targetUri.trim().isEmpty()) return cmds;
        String safeUri = targetUri.trim();
        String safeName =
                trackName == null || trackName.trim().isEmpty() ? "外挂字幕" : trackName.trim();
        if (existingSubTracks != null) {
            for (JSONObject t : existingSubTracks) {
                if (t == null) continue;
                int id = t.optInt("id", -1);
                if (id <= 0) continue;
                boolean external = t.optBoolean("external", false);
                if (!external) continue;
                String extFile = t.optString("external-filename", "").trim();
                boolean sameFile =
                        !extFile.isEmpty()
                                && (extFile.equals(safeUri)
                                        || sameSubtitleTargetPath(extFile, safeUri));
                // Strictly replace ONLY the exact same file URI OR a track confirmed to be our
                // prior app-generated AI track (by recorded SID/URI). Never remove same-named
                // source external tracks or user-imported tracks.
                boolean priorAppAi =
                        appGeneratedAi && isAppGeneratedAiMpvTrack(t, priorAiSid, priorAiUri);
                if (sameFile || priorAppAi) {
                    cmds.add(new String[] {"sub-remove", Integer.toString(id)});
                }
            }
        }
        cmds.add(new String[] {"sub-add", safeUri, "select", safeName});
        return cmds;
    }

    @Override
    public void addExternalSubtitle(Uri subtitle, String name, String mime) {
        upsertExternalSubtitle(subtitle, name, mime, true, null);
    }

    @Override
    public boolean upsertAiGeneratedSubtitle(
            Uri subtitle, String name, String mime, boolean reloadMediaSource, Runnable onMounted) {
        return upsertExternalSubtitleInternal(subtitle, name, mime, onMounted, true);
    }

    @Override
    public boolean upsertExternalSubtitle(
            Uri subtitle, String name, String mime, boolean reloadMediaSource, Runnable onMounted) {
        AiSubtitleTranslator.cancelActiveTranslation();
        return upsertExternalSubtitleInternal(subtitle, name, mime, onMounted, false);
    }

    private static boolean sameSubtitleTargetPath(String a, String b) {
        if (a == null || b == null) return false;
        String ca = resolveMpvLoadTarget(a).trim();
        String cb = resolveMpvLoadTarget(b).trim();
        if (ca.isEmpty() || cb.isEmpty()) return false;
        if (ca.equals(cb)) return true;
        if (ca.startsWith("/") && cb.startsWith("/")) {
            try {
                return new File(ca).getCanonicalPath().equals(new File(cb).getCanonicalPath());
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private boolean upsertExternalSubtitleInternal(
            Uri subtitle, String name, String mime, Runnable onMounted, boolean appGeneratedAi) {
        return onMain(
                () -> {
                    checkState();
                    if (subtitle == null) return false;
                    String rawUriStr = subtitle.toString();
                    String mpvTarget = resolveMpvLoadTarget(rawUriStr);
                    List<String[]> cmds =
                            planExternalSubtitleUpsertCommands(
                                    mpvTracks(C.TRACK_TYPE_TEXT),
                                    mpvTarget,
                                    name,
                                    activeAppAiTrackSid,
                                    activeAppAiTrackUri,
                                    appGeneratedAi);
                    for (String[] cmd : cmds) {
                        MPVLib.command(cmd);
                    }
                    try {
                        MPVLib.setPropertyString("sub-visibility", "yes");
                    } catch (Throwable ignored) {
                    }
                    List<JSONObject> after = mpvTracks(C.TRACK_TYPE_TEXT);
                    int matchedSid = -1;
                    boolean matchedSelected = false;
                    for (int i = after.size() - 1; i >= 0; i--) {
                        JSONObject t = after.get(i);
                        if (t == null || !t.optBoolean("external", false)) continue;
                        String ext = t.optString("external-filename", "").trim();
                        if (sameSubtitleTargetPath(ext, mpvTarget)
                                || sameSubtitleTargetPath(ext, rawUriStr)) {
                            matchedSid = t.optInt("id", -1);
                            matchedSelected = t.optBoolean("selected", false);
                            break;
                        }
                    }
                    if (matchedSid <= 0) {
                        if (!appGeneratedAi) {
                            throw new IllegalStateException("MPV 未能加载该字幕文件，请检查字幕格式或切换 Media3 播放器。");
                        }
                        return false;
                    }
                    if (!matchedSelected) {
                        try {
                            MPVLib.setPropertyInt("sid", matchedSid);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (appGeneratedAi) {
                        activeAppAiTrackUri = mpvTarget;
                        activeAppAiTrackSid = matchedSid;
                    }
                    try {
                        String trackId =
                                (appGeneratedAi ? "marco_ai_sub_" : "marco_ext_sub_") + matchedSid;
                        MoviePlayer.upsertSubtitleTrackJson(
                                options,
                                rawUriStr,
                                name == null || name.trim().isEmpty() ? "外挂字幕" : name.trim(),
                                mime == null ? "" : mime,
                                trackId);
                    } catch (Throwable ignored) {
                    }
                    if (textTracksChangedListener != null) {
                        textTracksChangedListener.onTextTracksChanged();
                    }
                    if (onMounted != null) onMounted.run();
                    return true;
                });
    }

    private String lastAppliedFramedrop = "vo";
    private String lastAppliedLavcFramedrop = "default";
    private String lastAppliedSkipLoopFilter = "default";

    private void syncHighFpsSpeedTuning() {
        if (released || !initialized) return;
        String activeHw =
                (hwdecCurrent != null && !hwdecCurrent.isEmpty()) ? hwdecCurrent : configuredHwdec;
        HighFpsSpeedTuning tuning = resolveHighFpsSpeedTuning(speed, containerFps, activeHw);
        try {
            if (!tuning.framedrop.equals(lastAppliedFramedrop)) {
                MPVLib.setPropertyString("framedrop", tuning.framedrop);
                lastAppliedFramedrop = tuning.framedrop;
            }
            if (!tuning.lavcFramedrop.equals(lastAppliedLavcFramedrop)) {
                MPVLib.setPropertyString("vd-lavc-framedrop", tuning.lavcFramedrop);
                lastAppliedLavcFramedrop = tuning.lavcFramedrop;
            }
            if (!tuning.skipLoopFilter.equals(lastAppliedSkipLoopFilter)) {
                MPVLib.setPropertyString("vd-lavc-skiploopfilter", tuning.skipLoopFilter);
                lastAppliedSkipLoopFilter = tuning.skipLoopFilter;
            }
        } catch (Throwable ignored) {
        }
        syncMotionInterpolationRuntime();
    }

    private boolean isMotionInterpolationWanted() {
        return motionInterpolationMode > INTERPOLATION_OFF
                && !interpolationHealthGuard.isCircuitBroken();
    }

    private void clearDisplayFpsOverrideLocked() {
        lastAppliedDisplayRefreshHz = 0.0;
        try {
            MPVLib.setPropertyDouble("display-fps-override", 0.0);
        } catch (Throwable ignored) {
        }
        try {
            MPVLib.setPropertyDouble("override-display-fps", 0.0);
        } catch (Throwable ignored) {
        }
    }

    private void applyDynamicDisplayFpsOverrideLocked(double displayHz) {
        if (Math.abs(displayHz - lastAppliedDisplayRefreshHz) < 0.25) return;
        boolean applied = false;
        try {
            MPVLib.setPropertyDouble("display-fps-override", displayHz);
            applied = true;
        } catch (Throwable ignored) {
        }
        if (!applied) {
            try {
                MPVLib.setPropertyDouble("override-display-fps", displayHz);
                applied = true;
            } catch (Throwable ignored) {
            }
        }
        if (applied) {
            lastAppliedDisplayRefreshHz = displayHz;
        }
    }

    private void suspendMotionInterpolationForSurfaceDetach() {
        main.removeCallbacks(deferredInterpolationEnableTask);
        if (!released && initialized && motionInterpolationApplied) {
            try {
                MPVLib.setPropertyString("interpolation", "no");
                MPVLib.setPropertyString("video-sync", "audio");
                clearDisplayFpsOverrideLocked();
            } catch (Throwable ignored) {
            }
        }
        motionInterpolationApplied = false;
        interpolationHealthGuard.markInterpolationState(
                false, SystemClock.elapsedRealtime(), Math.max(0.0, positionSec));
    }

    private void checkInterpolationHealthOnMain(double observedPosSec) {
        if (released || !initialized || !motionInterpolationApplied) return;
        boolean tripped =
                interpolationHealthGuard.evaluateTick(
                        SystemClock.elapsedRealtime(),
                        motionInterpolationApplied,
                        prepared && !paused,
                        pausedForCache,
                        observedPosSec,
                        durationSec,
                        speed,
                        avsyncSec);
        if (tripped) {
            tripInterpolationCircuitBreaker(
                    interpolationHealthGuard.getTripReason(), observedPosSec, durationSec);
        }
    }

    private void tripInterpolationCircuitBreaker(
            String reason, double observedPosSec, double observedDurSec) {
        if (released || !initialized) return;
        interpolationHealthGuard.trip(reason);
        main.removeCallbacks(deferredInterpolationEnableTask);
        motionInterpolationApplied = false;
        eofReached = false;
        eofObservedForLoad = false;
        completionDispatched = false;
        try {
            MPVLib.setPropertyString("interpolation", "no");
            MPVLib.setPropertyString("video-sync", "audio");
            clearDisplayFpsOverrideLocked();
        } catch (Throwable ignored) {
        }
        double safePos =
                interpolationHealthGuard.getSafeFallbackPositionSec(observedPosSec, observedDurSec);
        AppLog.w(
                "MpvPlayer",
                "Interpolation circuit breaker tripped ("
                        + reason
                        + "); fell back to video-sync=audio at "
                        + String.format(Locale.ROOT, "%.2fs", safePos));
        boolean isLive = options != null && options.optBoolean("live", false);
        if (prepared && !isLive && observedDurSec > 4.0) {
            try {
                MPVLib.command(
                        new String[] {
                            "seek",
                            String.format(Locale.ROOT, "%.3f", safePos),
                            "absolute+keyframes"
                        });
                if (wantPlay) {
                    MPVLib.setPropertyBoolean("pause", Boolean.FALSE);
                    paused = false;
                    scheduleFreezeWatchdog();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void forceReopenSoftwareDecoderForInterpolation() {
        if (released || !initialized) return;
        try {
            if (motionInterpolationApplied) {
                MPVLib.setPropertyString("interpolation", "no");
                MPVLib.setPropertyString("video-sync", "audio");
                clearDisplayFpsOverrideLocked();
                motionInterpolationApplied = false;
            }
            main.removeCallbacks(deferredInterpolationEnableTask);
            surfaceFirstFrameReady = false;
            surfaceFrameCount.set(0L);
            freezeWatchdog.resetStallWindow();
            Integer prevVid = null;
            try {
                prevVid = MPVLib.getPropertyInt("vid");
            } catch (Throwable ignored) {
            }
            String restoreVid = (prevVid != null && prevVid > 0) ? String.valueOf(prevVid) : "auto";
            boolean hadSurface = hasValidAttachedSurface();
            if (hadSurface) {
                MPVLib.setPropertyString("vo", "null");
            }
            configuredHwdec = "no";
            MPVLib.setPropertyString("hwdec-codecs", "");
            MPVLib.setPropertyString("hwdec", "no");
            MPVLib.setPropertyString("vid", "no");
            MPVLib.setPropertyString("vid", restoreVid);
            hwdecCurrent = "no";
            if (hadSurface) {
                rebindAttachedSurfaceVo(configuredVo, lastSurfaceWidth, lastSurfaceHeight);
            }
            boolean isLive = options != null && options.optBoolean("live", false);
            if (prepared && !isLive && positionSec >= 0.0) {
                double seekTarget = Math.max(0.0, positionSec);
                interpolationHealthGuard.markSeek(SystemClock.elapsedRealtime(), seekTarget);
                MPVLib.command(
                        new String[] {
                            "seek", String.format(Locale.ROOT, "%.3f", seekTarget), "absolute"
                        });
            }
            if (prepared && !paused && hasValidAttachedSurface() && isMotionInterpolationWanted()) {
                main.removeCallbacks(deferredInterpolationEnableTask);
                main.postDelayed(deferredInterpolationEnableTask, 220L);
            }
        } catch (Throwable error) {
            AppLog.w("MpvPlayer", "forceReopenSoftwareDecoderForInterpolation failed", error);
        }
    }

    private void syncMotionInterpolationRuntime() {
        if (released || !initialized) return;
        String activeHw =
                (hwdecCurrent != null && !hwdecCurrent.isEmpty()) ? hwdecCurrent : configuredHwdec;
        boolean mediaCodecHwdec = isMediaCodecHwdec(activeHw);
        boolean zeroCopyHwdec = isZeroCopyMediaCodecHwdec(activeHw);

        // Enforce clean FFmpeg software decode ("no") via full vid reopen whenever interpolation is
        // requested so libmpv never hits Android AMediaCodec ByteBuffer stride/P010 chroma
        // corruption ("花屏") or mid-GOP missing-reference macroblocks.
        if (isMotionInterpolationWanted()
                && shouldActivateTemporalInterpolation(motionInterpolationMode, speed, containerFps)
                && (mediaCodecHwdec || !"no".equalsIgnoreCase(configuredHwdec))) {
            forceReopenSoftwareDecoderForInterpolation();
            return;
        }

        boolean surfaceReady =
                (surfaceFirstFrameReady || surfaceFrameCount.get() >= 1L || positionSec >= 0.08)
                        && hasValidAttachedSurface()
                        && prepared
                        && !paused;
        boolean wantActive =
                shouldActivateTemporalInterpolation(
                        motionInterpolationMode,
                        speed,
                        containerFps,
                        surfaceReady,
                        interpolationHealthGuard.isCircuitBroken(),
                        zeroCopyHwdec || mediaCodecHwdec);
        String tscale = resolveInterpolationTscale(motionInterpolationMode);
        double targetRefreshHz =
                wantActive
                        ? resolveTargetDisplayRefreshHz(
                                DecoderRenderersFactory.resolveDisplayRefreshHz(context))
                        : 0.0;
        if (wantActive == motionInterpolationApplied
                && (!wantActive
                        || (tscale.equals(lastAppliedTscale)
                                && Math.abs(targetRefreshHz - lastAppliedDisplayRefreshHz)
                                        < 0.25))) {
            return;
        }
        try {
            if (wantActive) {
                applyDynamicDisplayFpsOverrideLocked(targetRefreshHz);
                MPVLib.setPropertyString("tscale-clamp", "1.0");
                MPVLib.setPropertyString("tscale-antiring", "1.0");
                if (!tscale.isEmpty() && !tscale.equals(lastAppliedTscale)) {
                    MPVLib.setPropertyString("tscale", tscale);
                    lastAppliedTscale = tscale;
                }
                MPVLib.setPropertyString("video-sync", "display-resample");
                MPVLib.setPropertyString("interpolation", "yes");
                motionInterpolationApplied = true;
                interpolationHealthGuard.markInterpolationState(
                        true, SystemClock.elapsedRealtime(), Math.max(0.0, positionSec));
            } else if (motionInterpolationApplied) {
                MPVLib.setPropertyString("interpolation", "no");
                MPVLib.setPropertyString("video-sync", "audio");
                clearDisplayFpsOverrideLocked();
                motionInterpolationApplied = false;
                interpolationHealthGuard.markInterpolationState(
                        false, SystemClock.elapsedRealtime(), Math.max(0.0, positionSec));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean isMotionInterpolationActive() {
        return motionInterpolationApplied;
    }

    @Override
    public int activeMotionInterpolationMode() {
        return motionInterpolationMode;
    }

    public void setMotionInterpolationMode(final int nextMode) {
        onMain(
                () -> {
                    int clamped = Prefs.clampMotionInterpolationMode(nextMode);
                    boolean turningOff =
                            motionInterpolationMode > INTERPOLATION_OFF
                                    && clamped == INTERPOLATION_OFF;
                    motionInterpolationMode = clamped;
                    if (motionInterpolationMode > INTERPOLATION_OFF) {
                        interpolationHealthGuard.resetForNewLoad(
                                SystemClock.elapsedRealtime(), Math.max(0.0, positionSec));
                    }
                    if (!released && initialized) {
                        syncMotionInterpolationRuntime();
                        if (turningOff
                                && !doviSwSwitched
                                && !isEffectiveForcedDoviSw()
                                && dolbyVisionProfile <= 0
                                && !isDolbyVisionColorMatrix(videoColorMatrix)) {
                            int decoderMode = prefs.getInt(Prefs.DECODER_MODE, 0);
                            if (decoderMode != 2) {
                                String unsafeCsv =
                                        prefs.getString(Prefs.MPV_UNSAFE_DIRECT_CODECS, "");
                                boolean needsShaderCopy =
                                        anime4kActive
                                                || sdrToHdrActive
                                                || shouldEngageTranscodedDoviSdrFix();
                                configuredHwdec =
                                        selectInitialHwdecMode(
                                                decoderMode,
                                                needsShaderCopy,
                                                hdrToneMappingActive,
                                                isHdrVideo(),
                                                unsafeCsv,
                                                videoCodec,
                                                false);
                                try {
                                    MPVLib.setPropertyString("hwdec-codecs", "all");
                                    MPVLib.setPropertyString("hwdec", configuredHwdec);
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                    return null;
                });
    }

    @Override
    public void setSpeed(float value) {
        onMain(
                () -> {
                    checkState();
                    speed = Math.max(0.25f, Math.min(PlayerSpeedSliderMath.MAX_SPEED, value));
                    syncHighFpsSpeedTuning();
                    MPVLib.setPropertyDouble("speed", (double) speed);
                    return null;
                });
    }

    @Override
    public float getSpeed() {
        return speed;
    }

    @Override
    public void setRepeatOne(boolean repeat) {
        onMain(
                () -> {
                    checkState();
                    repeatOne = repeat;
                    MPVLib.setPropertyString("loop-file", repeat ? "inf" : "no");
                    return null;
                });
    }

    private String mpvTrackType(int type) {
        if (type == C.TRACK_TYPE_VIDEO) return "video";
        if (type == C.TRACK_TYPE_AUDIO) return "audio";
        if (type == C.TRACK_TYPE_TEXT) return "sub";
        return "";
    }

    private List<JSONObject> mpvTracks(int type) {
        List<JSONObject> out = new ArrayList<>();
        String target = mpvTrackType(type);
        if (target.isEmpty() || released || !initialized) return out;
        Integer count = MPVLib.getPropertyInt("track-list/count");
        if (count == null) return out;
        for (int n = 0; n < count; n++) {
            String path = "track-list/" + n + "/";
            if (!target.equals(MPVLib.getPropertyString(path + "type"))) continue;
            if (type == C.TRACK_TYPE_VIDEO
                    && Boolean.TRUE.equals(MPVLib.getPropertyBoolean(path + "albumart"))) continue;
            Integer id = MPVLib.getPropertyInt(path + "id");
            if (id == null) continue;
            JSONObject item = new JSONObject();
            try {
                item.put("id", id);
                item.put("type", target);
                for (String key :
                        new String[] {
                            "title", "codec", "codec-profile", "lang", "external-filename"
                        }) item.put(key, MPVLib.getPropertyString(path + key));
                for (String key : new String[] {"selected", "external", "image", "albumart"})
                    item.put(key, MPVLib.getPropertyBoolean(path + key));
                for (String key :
                        new String[] {
                            "src-id",
                            "demux-w",
                            "demux-h",
                            "demux-bitrate",
                            "hls-bitrate",
                            "demux-channel-count",
                            "dolby-vision-profile"
                        }) item.put(key, MPVLib.getPropertyInt(path + key));
                item.put("demux-fps", MPVLib.getPropertyDouble(path + "demux-fps"));
                out.add(item);
            } catch (org.json.JSONException ignored) {
            }
        }
        return out;
    }

    @Override
    public void applySubtitleStyle(
            int size, int bottomDp, int stylePreset, int weight, int offsetX) {
        int nextSize = Prefs.clampSubtitleSize(size);
        int nextBottom = Prefs.clampSubtitleBottom(bottomDp);
        int nextPreset = Prefs.clampSubtitleStyle(stylePreset);
        int nextWeight = Prefs.clampSubtitleWeight(weight);
        int nextOffsetX = Prefs.clampSubtitleOffsetX(offsetX);
        if (nextSize == lastAppliedSubSize
                && nextBottom == lastAppliedSubBottom
                && nextPreset == lastAppliedSubPreset
                && nextWeight == lastAppliedSubWeight
                && nextOffsetX == lastAppliedSubOffsetX) {
            return;
        }
        this.subSize = nextSize;
        this.subBottomDp = nextBottom;
        this.subStylePreset = nextPreset;
        this.subWeight = nextWeight;
        this.subOffsetX = nextOffsetX;
        onMain(
                () -> {
                    applyMpvSubtitlePropsLocked();
                    return null;
                });
    }

    @Override
    public boolean isCurrentSubtitleImageBased() {
        return onMain(
                () -> {
                    if (released || !initialized) return false;
                    for (JSONObject t : mpvTracks(C.TRACK_TYPE_TEXT)) {
                        if (!t.optBoolean("selected", false)) continue;
                        if (t.optBoolean("image", false)) return true;
                        String codec = t.optString("codec", "").toLowerCase(Locale.ROOT);
                        if (codec.contains("pgs")
                                || codec.contains("hdmv")
                                || codec.contains("dvd_subtitle")
                                || codec.contains("vobsub")
                                || codec.contains("dvb_subtitle")
                                || codec.contains("xsub")) {
                            return true;
                        }
                    }
                    return false;
                });
    }

    @Override
    public List<VideoTrackOption> listVideoTracks() {
        return onMain(
                () -> {
                    List<VideoTrackOption> out = new ArrayList<>();
                    List<JSONObject> tracks = mpvTracks(C.TRACK_TYPE_VIDEO);
                    for (int i = 0; i < tracks.size(); i++) {
                        JSONObject t = tracks.get(i);
                        int w = t.optInt("demux-w", 0);
                        int h = t.optInt("demux-h", 0);
                        int bitrate = t.optInt("demux-bitrate", t.optInt("hls-bitrate", 0));
                        float fps = (float) t.optDouble("demux-fps", 0.0);
                        String codec = t.optString("codec", "").trim().toUpperCase(Locale.ROOT);
                        boolean selected = t.optBoolean("selected", false);
                        String title = t.optString("title", "").trim();
                        out.add(
                                new VideoTrackOption(
                                        i, w, h, bitrate, fps, codec, false, selected, title));
                    }
                    return out;
                });
    }

    private volatile int manualVideoTrackIndex = -1;

    @Override
    public int selectedVideoTrackIndex() {
        List<VideoTrackOption> tracks = listVideoTracks();
        for (int i = 0; i < tracks.size(); i++) {
            if (tracks.get(i).selected) return tracks.get(i).index;
        }
        return -1;
    }

    @Override
    public boolean isAutoVideoTrackPolicy() {
        return manualVideoTrackIndex < 0;
    }

    @Override
    public int manualVideoTrackIndex() {
        return manualVideoTrackIndex;
    }

    @Override
    public String activeDecodedResolution() {
        return !released && width > 0 && height > 0 ? (width + "×" + height) : "";
    }

    @Override
    public List<String> trackLabels(int type) {
        if (type == C.TRACK_TYPE_VIDEO) {
            List<VideoTrackOption> tracks = listVideoTracks();
            List<String> labels = new ArrayList<>(tracks.size());
            for (int i = 0; i < tracks.size(); i++) {
                VideoTrackOption opt = tracks.get(i);
                labels.add((opt.selected ? "✓ " : "") + opt.formatLabel());
            }
            return labels;
        }
        return onMain(
                () -> {
                    List<String> labels = new ArrayList<>();
                    List<JSONObject> tracks = mpvTracks(type);
                    Map<Integer, String> isoPidLangs =
                            BlurayIsoProxy.pidLanguagesForLocalUrl(
                                    mediaUri != null ? mediaUri.toString() : "");
                    if (isoPidLangs.isEmpty() && options != null) {
                        isoPidLangs =
                                BlurayIsoProxy.pidLanguagesByLeaseId(
                                        options.optString("_blurayLeaseId", ""));
                    }
                    int embeddedTypeOrdinal = 0;
                    for (int i = 0; i < tracks.size(); i++) {
                        JSONObject t = tracks.get(i);
                        boolean external = t.optBoolean("external", false);
                        int ord = external ? -1 : embeddedTypeOrdinal++;
                        labels.add(formatMpvTrackLabel(t, i, ord, type, isoPidLangs));
                    }
                    return MoviePlayer.disambiguateDuplicateTrackLabels(labels);
                });
    }

    static String formatMpvTrackLabel(
            JSONObject t,
            int trackIndex,
            int embeddedOrdinal,
            int type,
            Map<Integer, String> isoPidLangs) {
        if (t == null) return "轨道 " + (trackIndex + 1);
        boolean selected = t.optBoolean("selected", false);
        String title = t.optString("title", "").trim();
        String lang = t.optString("lang", "").trim();
        String codec = t.optString("codec", "").trim();
        boolean external = t.optBoolean("external", false);

        if (MoviePlayer.readableLanguage(lang).isEmpty()
                && !external
                && isoPidLangs != null
                && !isoPidLangs.isEmpty()) {
            int srcId = t.optInt("src-id", -1);
            if (srcId > 0) {
                String mapped = isoPidLangs.get(srcId);
                if (mapped == null) mapped = isoPidLangs.get(srcId & 0x1FFF);
                if (mapped != null) lang = mapped;
            }
            if (MoviePlayer.readableLanguage(lang).isEmpty() && embeddedOrdinal >= 0) {
                int matchOrd = 0;
                for (Map.Entry<Integer, String> e : isoPidLangs.entrySet()) {
                    int pid = e.getKey() == null ? -1 : e.getKey();
                    boolean sameCategory =
                            (type == C.TRACK_TYPE_TEXT
                                            && ((pid >= 0x1200 && pid < 0x1400)
                                                    || (pid >= 0x1800 && pid < 0x1900)))
                                    || (type == C.TRACK_TYPE_AUDIO
                                            && ((pid >= 0x1100 && pid < 0x1200)
                                                    || (pid >= 0x1A00 && pid < 0x1B00)));
                    if (sameCategory) {
                        if (matchOrd == embeddedOrdinal) {
                            lang = e.getValue();
                            break;
                        }
                        matchOrd++;
                    }
                }
            }
        }

        String langName = MoviePlayer.readableLanguage(lang);
        String label;
        if (!title.isEmpty() && !langName.isEmpty()) {
            String titleBucket = SubtitlePreferenceStore.detectLangBucket(title);
            String langBucket = SubtitlePreferenceStore.detectLangBucket(langName);
            label =
                    (!titleBucket.isEmpty() && titleBucket.equals(langBucket))
                            ? title
                            : (title + " · " + langName);
        } else if (!title.isEmpty()) {
            label = title;
        } else if (!langName.isEmpty()) {
            label = langName;
        } else {
            label = "轨道 " + (trackIndex + 1);
        }
        int ch = t.optInt("demux-channel-count", 0);
        if (ch > 0) label += " · " + ch + " 声道";
        String prettyCodec = formatMpvCodecBadge(codec, type, t.optBoolean("image", false));
        if (!prettyCodec.isEmpty() && !label.contains(prettyCodec)) {
            label += " · " + prettyCodec;
        }
        return (selected ? "✓ " : "") + label;
    }

    private static String formatMpvCodecBadge(String rawCodec, int type, boolean imageFlag) {
        if (rawCodec == null || rawCodec.trim().isEmpty()) {
            return (type == C.TRACK_TYPE_TEXT && imageFlag) ? "图形字幕" : "";
        }
        String c = rawCodec.trim().toLowerCase(Locale.ROOT);
        if (type == C.TRACK_TYPE_TEXT) {
            if (c.contains("pgs") || c.contains("hdmv_pgs")) return "PGS 图形";
            if (c.contains("text_subtitle") || c.contains("textst")) return "TextST";
            if (c.contains("dvd_subtitle") || c.contains("vobsub")) return "DVD 图形";
            if (c.contains("dvb_subtitle")) return "DVB 图形";
            if (c.equals("subrip") || c.equals("srt")) return "SRT";
            if (c.equals("ass") || c.equals("ssa")) return "ASS";
            if (c.equals("webvtt") || c.equals("vtt")) return "VTT";
            if (c.equals("mov_text") || c.equals("tx3g")) return "内封文字";
        }
        return rawCodec.trim().toUpperCase(Locale.ROOT);
    }

    @Override
    public void selectTrack(int type, int index) {
        onMain(
                () -> {
                    checkState();
                    String prop =
                            type == C.TRACK_TYPE_VIDEO
                                    ? "vid"
                                    : type == C.TRACK_TYPE_AUDIO
                                            ? "aid"
                                            : type == C.TRACK_TYPE_TEXT ? "sid" : "";
                    if (prop.isEmpty()) return null;
                    if (index == -2) {
                        if (type == C.TRACK_TYPE_VIDEO) {
                            manualVideoTrackIndex = -1;
                            autoSwitchedToSdrSibling = false;
                            if (doviSwSwitched || "gpu-next".equalsIgnoreCase(configuredVo)) {
                                restoreDefaultPipelineAfterDoviExit();
                            }
                        }
                        MPVLib.setPropertyString(prop, "no");
                    } else if (index < 0) {
                        if (type == C.TRACK_TYPE_VIDEO) {
                            manualVideoTrackIndex = -1;
                            autoSwitchedToSdrSibling = false;
                            if (doviSwSwitched || "gpu-next".equalsIgnoreCase(configuredVo)) {
                                restoreDefaultPipelineAfterDoviExit();
                            }
                        }
                        MPVLib.setPropertyString(prop, "auto");
                        if (type == C.TRACK_TYPE_VIDEO) {
                            colorRefresh.request();
                        }
                    } else {
                        List<JSONObject> tracks = mpvTracks(type);
                        if (index < tracks.size()) {
                            JSONObject chosen = tracks.get(index);
                            int id = chosen.optInt("id", index + 1);
                            if (type == C.TRACK_TYPE_VIDEO) {
                                manualVideoTrackIndex = index;
                                boolean chosenIsHdr =
                                        isExplicitHdrTrackObject(chosen)
                                                || is10BitCodecProfileTrack(chosen);
                                boolean chosenExplicitDovi =
                                        isExplicitDolbyVisionTrackObject(chosen);
                                boolean anyOtherExplicitDovi = false;
                                if (!chosenExplicitDovi && tracks.size() >= 2) {
                                    for (int ti = 0; ti < tracks.size(); ti++) {
                                        if (ti != index
                                                && isExplicitDolbyVisionTrackObject(
                                                        tracks.get(ti))) {
                                            anyOtherExplicitDovi = true;
                                            break;
                                        }
                                    }
                                }
                                boolean nonDoviSibling =
                                        tracks.size() >= 2
                                                && (!chosenIsHdr
                                                        || (!chosenExplicitDovi
                                                                && anyOtherExplicitDovi));
                                boolean wasHdr = isHdrVideo();
                                autoSwitchedToSdrSibling = nonDoviSibling;
                                pendingDoviKeyframeResync = false;
                                videoGamma = "";
                                videoPrimaries = "";
                                videoColorMatrix = "";
                                videoColorLevels = "";
                                videoPixelFormat = "";
                                dolbyVisionProfile = -1;
                                if (chosenExplicitDovi
                                        || (!nonDoviSibling && isEffectiveForcedDoviSw())) {
                                    doviSwSwitched = true;
                                    configuredHwdec = "no";
                                    MPVLib.setPropertyString("hwdec", "no");
                                    applyBrightSdrToneMappingProperties();
                                    int chosenDvProfile = chosen.optInt("dolby-vision-profile", -1);
                                    String chosenCodecLower =
                                            chosen.optString("codec", "").toLowerCase(Locale.ROOT);
                                    boolean chosenIsProfile7Or8 =
                                            chosenDvProfile == 7
                                                    || chosenDvProfile == 8
                                                    || chosenCodecLower.contains(".7.")
                                                    || chosenCodecLower.contains(".07.")
                                                    || chosenCodecLower.contains(".8.")
                                                    || chosenCodecLower.contains(".08.");
                                    boolean needDoviGpuNext =
                                            !chosenIsProfile7Or8
                                                    && (chosenDvProfile == 5
                                                            || chosenDvProfile <= 0);
                                    String doviTrackVo =
                                            resolveEffectiveVoForPipeline(
                                                    isCurrentDeviceUnsafeGpuNextMali(),
                                                    voFallbackForcedToGpu,
                                                    isBundledLibplaceboSyncLeakVulnerable(),
                                                    needDoviGpuNext,
                                                    anime4kActive,
                                                    hdrToneMappingActive,
                                                    true);
                                    if (!doviTrackVo.equalsIgnoreCase(configuredVo)) {
                                        configuredVo = doviTrackVo;
                                        syncDolbyVisionFallbackShader();
                                        if (hasValidAttachedSurface()) {
                                            rebindAttachedSurfaceVo(
                                                    configuredVo,
                                                    lastSurfaceWidth,
                                                    lastSurfaceHeight);
                                        }
                                    } else {
                                        syncDolbyVisionFallbackShader();
                                    }
                                } else if (chosenIsHdr && hdrToneMappingActive) {
                                    doviSwSwitched = false;
                                    int decoderMode = prefs.getInt(Prefs.DECODER_MODE, 0);
                                    String hdrHwdec =
                                            (decoderMode == 2
                                                            || motionInterpolationMode
                                                                    > INTERPOLATION_OFF)
                                                    ? "no"
                                                    : "mediacodec-copy";
                                    if (!hdrHwdec.equalsIgnoreCase(configuredHwdec)) {
                                        configuredHwdec = hdrHwdec;
                                        MPVLib.setPropertyString("hwdec", configuredHwdec);
                                    }
                                    applyBrightSdrToneMappingProperties();
                                    String hdrTrackVo =
                                            resolveEffectiveVoForPipeline(
                                                    isCurrentDeviceUnsafeGpuNextMali(),
                                                    voFallbackForcedToGpu,
                                                    isBundledLibplaceboSyncLeakVulnerable(),
                                                    false,
                                                    anime4kActive,
                                                    hdrToneMappingActive,
                                                    true);
                                    if (!hdrTrackVo.equalsIgnoreCase(configuredVo)) {
                                        configuredVo = hdrTrackVo;
                                        syncDolbyVisionFallbackShader();
                                        if (hasValidAttachedSurface()) {
                                            rebindAttachedSurfaceVo(
                                                    configuredVo,
                                                    lastSurfaceWidth,
                                                    lastSurfaceHeight);
                                        }
                                    } else {
                                        syncDolbyVisionFallbackShader();
                                    }
                                } else if (nonDoviSibling) {
                                    restoreDefaultPipelineAfterDoviExit();
                                }
                                MPVLib.setPropertyInt(prop, id);
                                if (wasHdr && !chosenIsHdr) {
                                    notifyHdrChanged(false);
                                }
                                colorRefresh.request();
                            } else {
                                if (type == C.TRACK_TYPE_TEXT) {
                                    try {
                                        MPVLib.setPropertyString("sub-visibility", "yes");
                                    } catch (Throwable ignored) {
                                    }
                                }
                                MPVLib.setPropertyInt(prop, id);
                            }
                        }
                    }
                    return null;
                });
    }

    @Override
    public void release() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            releaseInternal();
        } else {
            main.post(this::releaseInternal);
        }
    }

    /**
     * Detaches observers and ANativeWindow on the UI thread immediately (&lt; 1ms), then offloads
     * blocking FFmpeg demuxer {@code stop} + {@code MPVLib.destroy()} ({@code pthread_join}) onto
     * {@link #MPV_TEARDOWN_EXECUTOR} serialized by {@link #MPV_NATIVE_LOCK}. Only invokes {@code
     * destroy()} when {@code init()} succeeded to avoid Bionic SIGABRT on unstarted pthread.
     */
    private void releaseInternal() {
        if (released) return;
        released = true;
        prepared = false;
        boolean destroyNative = false;
        if (initialized) {
            initialized = false;
            destroyNative = true;
            try {
                MPVLib.removeObserver(observer);
            } catch (Throwable ignored) {
            }
            try {
                MPVLib.setPropertyBoolean("pause", Boolean.TRUE);
            } catch (Throwable ignored) {
            }
            try {
                MPVLib.setPropertyString("mute", "yes");
            } catch (Throwable ignored) {
            }
            if (surfaceAttached || nativeSurfaceGlobalRefHeld) {
                surfaceAttached = nativeSurfaceGlobalRefHeld = false;
                attachedSurface = null;
                try {
                    MPVLib.setPropertyString("vo", "null");
                } catch (Throwable ignored) {
                }
                try {
                    MPVLib.detachSurface();
                } catch (Throwable ignored) {
                }
            }
        }
        if (nativeCreated) {
            nativeCreated = false;
            if (destroyNative) {
                MPV_TEARDOWN_EXECUTOR.execute(
                        () -> {
                            synchronized (MPV_NATIVE_LOCK) {
                                try {
                                    MPVLib.command(new String[] {"stop"});
                                } catch (Throwable ignored) {
                                }
                                try {
                                    MPVLib.destroy();
                                } catch (Throwable ignored) {
                                }
                            }
                        });
            } else {
                available = Boolean.FALSE;
            }
        }
        fdProbeGeneration++;
        fdLeakWatchdog.reset();
        main.removeCallbacks(freezeWatchdogTick);
        main.removeCallbacks(deferredInterpolationEnableTask);
        if (audio != null && focusHeld) {
            audio.abandonAudioFocus(focusChange);
            focusHeld = false;
        }
        loadfileDispatched = pendingDoviKeyframeResync = autoSwitchedToSdrSibling = false;
        deferredLoadTask = null;
        deferredLoadSerial++;
        pendingSeek.set(null);
        if (activeInstance == this) activeInstance = null;
    }

    private void checkState() {
        if (released || !initialized) throw new IllegalStateException("MPV player released");
    }

    private <T> T onMain(Callable<T> work) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return work.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        FutureTask<T> task = new FutureTask<>(work);
        if (!main.post(task)) throw new IllegalStateException("Main looper unavailable");
        try {
            return task.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MPV call interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IllegalStateException(cause);
        } catch (java.util.concurrent.TimeoutException e) {
            task.cancel(false);
            throw new IllegalStateException("MPV UI thread timed out", e);
        }
    }
}
