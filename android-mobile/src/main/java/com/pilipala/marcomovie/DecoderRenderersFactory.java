package com.pilipala.marcomovie;

import android.content.Context;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecInfo.VideoCapabilities;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.text.TextOutput;
import androidx.media3.exoplayer.text.TextRenderer;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Keep audio extensions available even when hardware-only video is requested. */
final class DecoderRenderersFactory extends DefaultRenderersFactory {
    private static final Pattern DV_CODEC_PROFILE_PATTERN =
            Pattern.compile("(?:dvhe|dvh1|dvav|dva1|dav1)\\.0?(\\d+)", Pattern.CASE_INSENSITIVE);

    private final Context appContext;
    private final int mode;
    private final boolean displaySupportsDolbyVision;
    private final float displayRefreshHz;

    DecoderRenderersFactory(Context context, int decoderMode) {
        super(context);
        DecoderSupport.configure();
        appContext = context.getApplicationContext();
        mode = decoderMode;
        displaySupportsDolbyVision = hasDisplayDolbyVisionSupport(appContext);
        displayRefreshHz = resolveDisplayRefreshHz(appContext);
        setEnableDecoderFallback(true);
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                forceEnableMediaCodecAsynchronousQueueing();
            } catch (Throwable ignored) {
            }
        }
        setExtensionRendererMode(
                (mode == 2
                                || mode == 3
                                || context.getSharedPreferences(Prefs.FILE, 0)
                                        .getBoolean(Prefs.SOFTWARE_AUDIO, false))
                        ? EXTENSION_RENDERER_MODE_PREFER
                        : EXTENSION_RENDERER_MODE_ON);
    }

    static boolean isSoftwareCodec(MediaCodecInfo info) {
        if (info == null) return false;
        if (info.softwareOnly) return true;
        String lower = info.name == null ? "" : info.name.toLowerCase(Locale.ROOT);
        return lower.startsWith("omx.google.")
                || lower.startsWith("c2.android.")
                || lower.contains("ffmpeg")
                || lower.contains("libvpx")
                || lower.contains("dav1d");
    }

    static float resolveDisplayRefreshHz(Context context) {
        if (context == null) return 60f;
        try {
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager)
                            context.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                android.view.Display display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
                if (display != null) {
                    float hz = display.getRefreshRate();
                    if (!Float.isNaN(hz) && hz >= 30f && hz <= 240f) {
                        return hz;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 60f;
    }

    /**
     * Pure-JVM MediaCodec operating-rate policy for smooth high-FPS accelerated playback:
     * <ul>
     *   <li>Software decoders return {@code -1f} (unset) so vendor DVFS hints never stall SW decode.
     *   <li>HLS/TS high-FPS streams that omit container {@code frameRate} still request a proactive
     *       {@code 60f * speed} hardware clock boost when {@code speed > 1.05x}.
     *   <li>Clamps extreme rates (e.g. 120fps * 3x = 360fps) to the decoder's safe upper ceiling
     *       (capped at 240fps) so MediaTek/Qualcomm/Kirin drivers never reject or throttle.
     * </ul>
     */
    static float resolveCodecOperatingRate(
            float targetPlaybackSpeed,
            float formatFrameRate,
            float maxSupportedFps,
            boolean softwareCodec) {
        if (softwareCodec) return -1f;
        float speed =
                (Float.isNaN(targetPlaybackSpeed) || targetPlaybackSpeed <= 0f)
                        ? 1f
                        : targetPlaybackSpeed;
        float baseFps;
        if (!Float.isNaN(formatFrameRate) && formatFrameRate > 1f) {
            baseFps = formatFrameRate;
        } else if (speed > 1.05f) {
            baseFps = 60f;
        } else {
            return -1f;
        }
        float desired = baseFps * Math.max(1f, speed);
        if (speed > 1.05f) {
            desired *= 1.05f;
        }
        float ceiling = 240f;
        if (!Float.isNaN(maxSupportedFps) && maxSupportedFps > 1f) {
            ceiling = Math.min(240f, Math.max(60f, maxSupportedFps));
        }
        return Math.min(desired, ceiling);
    }

    /**
     * Pure-JVM high-FPS accelerated frame-thinning predicate: skips redundant intermediate decoded
     * output buffers when {@code sourceFps * speed} exceeds the physical display refresh ceiling
     * (e.g. 60fps @ 2x = 120fps on a 60Hz display, or 120fps @ 2x = 240fps on 120Hz), preventing
     * SurfaceFlinger BufferQueue saturation and decoder backpressure stalls.
     */
    static boolean shouldThinHighFpsOutputFrame(
            float playbackSpeed,
            float sourceFps,
            float displayRefreshHz,
            long bufferPresentationTimeUs,
            long lastRenderedPtsUs,
            boolean isLastBuffer,
            boolean isDecodeOnlyBuffer) {
        if (isLastBuffer
                || isDecodeOnlyBuffer
                || Float.isNaN(playbackSpeed)
                || playbackSpeed <= 1.15f
                || lastRenderedPtsUs == C.TIME_UNSET
                || bufferPresentationTimeUs <= lastRenderedPtsUs) {
            return false;
        }
        float safeDisplayHz =
                (!Float.isNaN(displayRefreshHz)
                                && displayRefreshHz >= 30f
                                && displayRefreshHz <= 240f)
                        ? displayRefreshHz
                        : 60f;
        float safeSourceFps =
                (!Float.isNaN(sourceFps) && sourceFps >= 10f && sourceFps <= 240f)
                        ? sourceFps
                        : 30f;
        float effectiveFps = safeSourceFps * playbackSpeed;
        if (effectiveFps <= safeDisplayHz * 1.08f) {
            return false;
        }
        long minPtsStepUs = (long) ((1_000_000.0 * playbackSpeed) / safeDisplayHz * 0.85);
        long ptsDeltaUs = bufferPresentationTimeUs - lastRenderedPtsUs;
        return ptsDeltaUs < minPtsStepUs;
    }

    /**
     * Pure-JVM keyframe-drop threshold: widens Media3's default -500ms flush trigger to -1.25s
     * during high-FPS accelerated playback so transient decode bursts smoothly drop individual
     * output buffers instead of triggering repeated multi-second keyframe-flush freeze loops.
     */
    static long resolveKeyframeDropThresholdUs(float playbackSpeed, float sourceFps) {
        if (!Float.isNaN(playbackSpeed) && playbackSpeed > 1.15f) {
            return -1_250_000L;
        }
        return -500_000L;
    }

    private static boolean isDolbyVisionConfigRecord(byte[] buf) {
        // ISO/MKV dvcC / dvvC record starts with dv_version_major=1, dv_version_minor=0.
        // In contrast, hvcC byte[1] carries general_profile_idc (>=1 for Main/Main10).
        return buf != null && buf.length >= 4 && buf.length <= 64 && buf[0] == 1 && buf[1] == 0;
    }

    static int extractDolbyVisionProfile(Format format) {
        if (format == null) return -1;
        if (format.codecs != null && !format.codecs.isEmpty()) {
            Matcher m = DV_CODEC_PROFILE_PATTERN.matcher(format.codecs);
            if (m.find()) {
                try {
                    return Integer.parseInt(m.group(1));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (format.initializationData != null) {
            for (byte[] buf : format.initializationData) {
                if (isDolbyVisionConfigRecord(buf)) {
                    return (buf[2] & 0xFE) >> 1;
                }
            }
        }
        return MimeTypes.VIDEO_DOLBY_VISION.equals(format.sampleMimeType) ? 0 : -1;
    }

    static int extractDolbyVisionCompatibilityId(Format format) {
        if (format == null || format.initializationData == null) return -1;
        for (byte[] buf : format.initializationData) {
            if (isDolbyVisionConfigRecord(buf) && buf.length >= 5) {
                return (buf[4] & 0xF0) >> 4;
            }
        }
        return -1;
    }

    static boolean isDolbyVisionProfile5(Format format) {
        return extractDolbyVisionProfile(format) == 5;
    }

    private static Format ensureDolbyVisionMime(Format format) {
        if (format == null || MimeTypes.VIDEO_DOLBY_VISION.equals(format.sampleMimeType)) {
            return format;
        }
        return format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).build();
    }

    static boolean hasNativeDolbyVisionDecoder() {
        return hasNativeDolbyVisionDecoder(null);
    }

    static boolean hasNativeDolbyVisionDecoder(Format format) {
        try {
            Format dvFormat = format != null ? ensureDolbyVisionMime(format) : null;
            boolean requireProfile5 = dvFormat != null && isDolbyVisionProfile5(dvFormat);
            for (MediaCodecInfo info :
                    MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false)) {
                if (!info.hardwareAccelerated || isSoftwareCodec(info)) continue;
                if (!requireProfile5) return true;
                try {
                    if (info.isFormatSupported(dvFormat)) return true;
                } catch (Throwable ignored) {
                }
                // Check CodecProfileLevel for DolbyVisionProfileDvheStn (0x20 = Profile 5)
                android.media.MediaCodecInfo.CodecProfileLevel[] levels = info.getProfileLevels();
                if (levels == null || levels.length == 0) {
                    return true;
                }
                for (android.media.MediaCodecInfo.CodecProfileLevel pl : levels) {
                    if (pl != null && pl.profile == 0x20) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static boolean hasDisplayDolbyVisionSupport(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 24) return false;
        try {
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager)
                            context.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return false;
            android.view.Display display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (display == null) return false;
            android.view.Display.HdrCapabilities caps = display.getHdrCapabilities();
            if (caps == null) return false;
            int[] types = caps.getSupportedHdrTypes();
            if (types == null) return false;
            for (int type : types) {
                if (type == android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static ColorInfo normalizeBaseLayerColorInfo(
            ColorInfo existing, int dvProfile, int compatibilityId) {
        int defaultSpace = C.COLOR_SPACE_BT2020;
        int defaultTransfer = C.COLOR_TRANSFER_ST2084;
        if (dvProfile == 4 || compatibilityId == 2) {
            defaultSpace = C.COLOR_SPACE_BT709;
            defaultTransfer = C.COLOR_TRANSFER_SDR;
        } else if (compatibilityId == 4) {
            defaultSpace = C.COLOR_SPACE_BT2020;
            defaultTransfer = C.COLOR_TRANSFER_HLG;
        }
        if (existing == null) {
            return new ColorInfo.Builder()
                    .setColorSpace(defaultSpace)
                    .setColorRange(C.COLOR_RANGE_LIMITED)
                    .setColorTransfer(defaultTransfer)
                    .build();
        }
        boolean forceHdr10Base = dvProfile == 7 || (dvProfile == 8 && compatibilityId == 1);
        boolean forceHlgBase = dvProfile == 8 && compatibilityId == 4;
        boolean missingSpace =
                existing.colorSpace == Format.NO_VALUE
                        || ((forceHdr10Base || forceHlgBase)
                                && existing.colorSpace != C.COLOR_SPACE_BT2020);
        boolean missingTransfer =
                existing.colorTransfer == Format.NO_VALUE
                        || (forceHdr10Base && existing.colorTransfer != C.COLOR_TRANSFER_ST2084)
                        || (forceHlgBase && existing.colorTransfer != C.COLOR_TRANSFER_HLG);
        boolean missingRange = existing.colorRange == Format.NO_VALUE;
        if (!missingSpace && !missingTransfer && !missingRange) {
            return existing;
        }
        return existing.buildUpon()
                .setColorSpace(missingSpace ? defaultSpace : existing.colorSpace)
                .setColorRange(missingRange ? C.COLOR_RANGE_LIMITED : existing.colorRange)
                .setColorTransfer(missingTransfer ? defaultTransfer : existing.colorTransfer)
                .build();
    }

    static boolean hasConvertibleDolbyVisionMetadata(Format format) {
        if (format == null || isDolbyVisionProfile5(format)) {
            return false;
        }
        if (MimeTypes.VIDEO_DOLBY_VISION.equals(format.sampleMimeType)) {
            return true;
        }
        return extractDolbyVisionProfile(format) > 0;
    }

    static Format toBaseLayerFormat(Format format) {
        if (format == null) return null;
        // Dolby Vision Profile 5 uses proprietary IPT-PQ-C2 without an HEVC YCbCr base layer.
        // Converting it to video/hevc causes severe green/magenta color corruption on all TVs.
        if (isDolbyVisionProfile5(format)) {
            return ensureDolbyVisionMime(format);
        }
        if (!hasConvertibleDolbyVisionMetadata(format)) {
            return format;
        }
        String codecsLower = format.codecs == null ? "" : format.codecs.toLowerCase(Locale.ROOT);
        String altMime =
                codecsLower.startsWith("dav1")
                        ? MimeTypes.VIDEO_AV1
                        : (codecsLower.startsWith("dvav")
                                        || codecsLower.startsWith("dva1")
                                        || codecsLower.startsWith("avc"))
                                ? MimeTypes.VIDEO_H264
                                : MimeTypes.VIDEO_H265;
        List<byte[]> initData = format.initializationData;
        if (initData != null && !initData.isEmpty()) {
            List<byte[]> filtered = new ArrayList<>(initData.size());
            for (byte[] buf : initData) {
                if (!isDolbyVisionConfigRecord(buf)) {
                    filtered.add(buf);
                }
            }
            if (!filtered.isEmpty()) {
                initData = filtered;
            } else if (initData.size() > 1 && MimeTypes.VIDEO_H265.equals(altMime)) {
                initData = Collections.singletonList(initData.get(0));
            }
        }
        int dvProfile = extractDolbyVisionProfile(format);
        int compatId = extractDolbyVisionCompatibilityId(format);
        ColorInfo normalizedColor =
                normalizeBaseLayerColorInfo(format.colorInfo, dvProfile, compatId);
        return format.buildUpon()
                .setSampleMimeType(altMime)
                .setCodecs(null)
                .setColorInfo(normalizedColor)
                .setInitializationData(initData != null ? initData : Collections.emptyList())
                .build();
    }

    static Format fallbackVideoFormat(Format format) {
        if (format == null) return null;
        if (isDolbyVisionProfile5(format)) {
            return ensureDolbyVisionMime(format);
        }
        if (!hasConvertibleDolbyVisionMetadata(format)) {
            return format;
        }
        if (MimeTypes.VIDEO_DOLBY_VISION.equals(format.sampleMimeType)
                && hasNativeDolbyVisionDecoder(format)) {
            return format;
        }
        return toBaseLayerFormat(format);
    }

    static List<MediaCodecInfo> prioritizeHardwareDecoders(List<MediaCodecInfo> decoders) {
        if (decoders == null || decoders.size() <= 1) return decoders;
        List<MediaCodecInfo> hw = new ArrayList<>(decoders.size());
        List<MediaCodecInfo> sw = new ArrayList<>();
        for (MediaCodecInfo info : decoders) {
            if (isSoftwareCodec(info)) sw.add(info);
            else hw.add(info);
        }
        if (hw.isEmpty() || sw.isEmpty()) return decoders;
        hw.addAll(sw);
        return hw;
    }

    private static void appendUnique(List<MediaCodecInfo> target, List<MediaCodecInfo> additions) {
        if (additions == null) return;
        for (MediaCodecInfo info : additions) {
            if (info == null) continue;
            boolean exists = false;
            for (MediaCodecInfo c : target) {
                if (c.name.equals(info.name)) {
                    exists = true;
                    break;
                }
            }
            if (!exists) target.add(info);
        }
    }

    @Override
    protected void buildVideoRenderers(
            Context context,
            int extensionMode,
            MediaCodecSelector selector,
            boolean fallback,
            Handler handler,
            VideoRendererEventListener listener,
            long joiningMs,
            ArrayList<Renderer> out) {
        int effectiveMode =
                mode == 1
                        ? EXTENSION_RENDERER_MODE_OFF
                        : mode == 2 ? EXTENSION_RENDERER_MODE_PREFER : EXTENSION_RENDERER_MODE_ON;
        super.buildVideoRenderers(
                context, effectiveMode, selector, fallback, handler, listener, joiningMs, out);
        MediaCodecVideoRenderer doviFallbackRenderer =
                new MediaCodecVideoRenderer(
                        context,
                        getCodecAdapterFactory(),
                        selector,
                        joiningMs,
                        fallback,
                        handler,
                        listener,
                        MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY) {
                    private float activePlaybackSpeed = 1f;
                    private float activeSourceFps = Format.NO_VALUE;
                    private long lastRenderedPtsUs = C.TIME_UNSET;
                    private long lastObservedOutputPtsUs = C.TIME_UNSET;
                    private long lastKeyframeDropRealtimeMs = 0L;
                    private int consecutiveNormalKeyframeLateFrames = 0;
                    private boolean droppedOrSkippedInCall = false;

                    @Override
                    public void setPlaybackSpeed(
                            float currentPlaybackSpeed, float targetPlaybackSpeed)
                            throws ExoPlaybackException {
                        float nextSpeed =
                                targetPlaybackSpeed > 0f
                                        ? targetPlaybackSpeed
                                        : currentPlaybackSpeed;
                        if (nextSpeed > 0f && !Float.isNaN(nextSpeed)) {
                            activePlaybackSpeed = nextSpeed;
                        }
                        lastRenderedPtsUs = C.TIME_UNSET;
                        super.setPlaybackSpeed(currentPlaybackSpeed, targetPlaybackSpeed);
                    }

                    @Override
                    protected void onPositionReset(long positionUs, boolean joining)
                            throws ExoPlaybackException {
                        lastRenderedPtsUs = C.TIME_UNSET;
                        lastObservedOutputPtsUs = C.TIME_UNSET;
                        consecutiveNormalKeyframeLateFrames = 0;
                        super.onPositionReset(positionUs, joining);
                    }

                    @Override
                    protected void onOutputFormatChanged(Format format, MediaFormat mediaFormat) {
                        if (format != null && format.frameRate > 1f) {
                            activeSourceFps = format.frameRate;
                        } else if (mediaFormat != null
                                && mediaFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            try {
                                float mfFps = mediaFormat.getFloat(MediaFormat.KEY_FRAME_RATE);
                                if (mfFps > 1f) activeSourceFps = mfFps;
                            } catch (Throwable ignored) {
                                try {
                                    int mfFpsInt =
                                            mediaFormat.getInteger(MediaFormat.KEY_FRAME_RATE);
                                    if (mfFpsInt > 1) activeSourceFps = (float) mfFpsInt;
                                } catch (Throwable ignored2) {
                                }
                            }
                        }
                        super.onOutputFormatChanged(format, mediaFormat);
                    }

                    @Override
                    protected float getCodecOperatingRateV23(
                            float targetPlaybackSpeed, Format format, Format[] streamFormats) {
                        float maxFps = Format.NO_VALUE;
                        if (streamFormats != null) {
                            for (Format sf : streamFormats) {
                                if (sf != null && sf.frameRate > maxFps) {
                                    maxFps = sf.frameRate;
                                }
                            }
                        }
                        if (format != null && format.frameRate > maxFps) {
                            maxFps = format.frameRate;
                        }
                        if (maxFps <= 1f && activeSourceFps > 1f) {
                            maxFps = activeSourceFps;
                        }
                        MediaCodecInfo info = getCodecInfo();
                        boolean sw = info != null && isSoftwareCodec(info);
                        float supportedCeiling = Format.NO_VALUE;
                        if (!sw
                                && info != null
                                && info.capabilities != null
                                && format != null
                                && format.width > 0
                                && format.height > 0) {
                            try {
                                VideoCapabilities vc = info.capabilities.getVideoCapabilities();
                                if (vc != null) {
                                    android.util.Range<Double> fpsRange =
                                            vc.getSupportedFrameRatesFor(
                                                    format.width, format.height);
                                    if (fpsRange != null && fpsRange.getUpper() != null) {
                                        supportedCeiling = fpsRange.getUpper().floatValue();
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        float resolvedRate =
                                resolveCodecOperatingRate(
                                        targetPlaybackSpeed, maxFps, supportedCeiling, sw);
                        return resolvedRate > 0f ? resolvedRate : CODEC_OPERATING_RATE_UNSET;
                    }

                    @Override
                    protected boolean shouldDropOutputBuffer(
                            long earlyUs, long elapsedRealtimeUs, boolean isLastBuffer) {
                        if (!isLastBuffer && activePlaybackSpeed > 1.15f) {
                            long lateLimitUs =
                                    (activeSourceFps > 1f
                                                    && activeSourceFps * activePlaybackSpeed >= 75f)
                                            ? -20_000L
                                            : -38_000L;
                            if (earlyUs < lateLimitUs) {
                                return true;
                            }
                        }
                        return super.shouldDropOutputBuffer(
                                earlyUs, elapsedRealtimeUs, isLastBuffer);
                    }

                    @Override
                    protected boolean shouldDropBuffersToKeyframe(
                            long earlyUs, long elapsedRealtimeUs, boolean isLastBuffer) {
                        if (isLastBuffer) return false;
                        long thresholdUs =
                                resolveKeyframeDropThresholdUs(
                                        activePlaybackSpeed, activeSourceFps);
                        if (earlyUs >= thresholdUs) {
                            consecutiveNormalKeyframeLateFrames = 0;
                            return false;
                        }
                        long nowMs = SystemClock.elapsedRealtime();
                        if (activePlaybackSpeed > 1.15f) {
                            if (lastKeyframeDropRealtimeMs > 0L
                                    && (nowMs - lastKeyframeDropRealtimeMs) < 2_500L) {
                                return false;
                            }
                            lastKeyframeDropRealtimeMs = nowMs;
                            return true;
                        }
                        // At 1.0x normal speed, prevent a transient 500ms 4K decode spike from
                        // flushing an entire 5-10s GOP ("小卡一段然后跳过一段"): require sustained
                        // multi-frame lag or severe >2.2s deficit plus a 4s cooldown.
                        consecutiveNormalKeyframeLateFrames++;
                        if (earlyUs > -2_200_000L && consecutiveNormalKeyframeLateFrames < 4) {
                            return false;
                        }
                        if (lastKeyframeDropRealtimeMs > 0L
                                && (nowMs - lastKeyframeDropRealtimeMs) < 4_000L) {
                            return false;
                        }
                        consecutiveNormalKeyframeLateFrames = 0;
                        lastKeyframeDropRealtimeMs = nowMs;
                        return true;
                    }

                    @Override
                    protected void dropOutputBuffer(
                            MediaCodecAdapter codec, int index, long presentationTimeUs) {
                        droppedOrSkippedInCall = true;
                        super.dropOutputBuffer(codec, index, presentationTimeUs);
                    }

                    @Override
                    protected void skipOutputBuffer(
                            MediaCodecAdapter codec, int index, long presentationTimeUs) {
                        droppedOrSkippedInCall = true;
                        super.skipOutputBuffer(codec, index, presentationTimeUs);
                    }

                    @Override
                    protected boolean processOutputBuffer(
                            long positionUs,
                            long elapsedRealtimeUs,
                            MediaCodecAdapter codec,
                            ByteBuffer buffer,
                            int bufferIndex,
                            int bufferFlags,
                            int sampleCount,
                            long bufferPresentationTimeUs,
                            boolean isDecodeOnlyBuffer,
                            boolean isLastBuffer,
                            Format format)
                            throws ExoPlaybackException {
                        if (format != null && format.frameRate > 1f) {
                            activeSourceFps = format.frameRate;
                        } else if (activeSourceFps <= 1f
                                && !isDecodeOnlyBuffer
                                && bufferPresentationTimeUs != C.TIME_UNSET) {
                            if (lastObservedOutputPtsUs != C.TIME_UNSET) {
                                long deltaUs = bufferPresentationTimeUs - lastObservedOutputPtsUs;
                                if (deltaUs >= 8_000L && deltaUs <= 60_000L) {
                                    activeSourceFps = 1_000_000f / deltaUs;
                                }
                            }
                            lastObservedOutputPtsUs = bufferPresentationTimeUs;
                        }
                        if (shouldThinHighFpsOutputFrame(
                                activePlaybackSpeed,
                                activeSourceFps,
                                displayRefreshHz,
                                bufferPresentationTimeUs,
                                lastRenderedPtsUs,
                                isLastBuffer,
                                isDecodeOnlyBuffer)) {
                            skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs);
                            return true;
                        }
                        droppedOrSkippedInCall = false;
                        boolean processed =
                                super.processOutputBuffer(
                                        positionUs,
                                        elapsedRealtimeUs,
                                        codec,
                                        buffer,
                                        bufferIndex,
                                        bufferFlags,
                                        sampleCount,
                                        bufferPresentationTimeUs,
                                        isDecodeOnlyBuffer,
                                        isLastBuffer,
                                        format);
                        if (processed && !isDecodeOnlyBuffer && !droppedOrSkippedInCall) {
                            lastRenderedPtsUs = bufferPresentationTimeUs;
                        }
                        return processed;
                    }

                    @Override
                    protected int supportsFormat(
                            MediaCodecSelector mediaCodecSelector, Format format)
                            throws MediaCodecUtil.DecoderQueryException {
                        if (format != null && isDolbyVisionProfile5(format)) {
                            Format dvFormat = ensureDolbyVisionMime(format);
                            if (mode == 2 || !hasNativeDolbyVisionDecoder(dvFormat)) {
                                return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE);
                            }
                            return super.supportsFormat(mediaCodecSelector, dvFormat);
                        }
                        if (format != null
                                && MimeTypes.VIDEO_DOLBY_VISION.equals(format.sampleMimeType)) {
                            if (mode == 2
                                    || !displaySupportsDolbyVision
                                    || !hasNativeDolbyVisionDecoder(format)) {
                                return super.supportsFormat(
                                        mediaCodecSelector, toBaseLayerFormat(format));
                            }
                            int dvSupport = super.supportsFormat(mediaCodecSelector, format);
                            if ((dvSupport & 7) >= C.FORMAT_HANDLED) {
                                return dvSupport;
                            }
                            int baseSupport =
                                    super.supportsFormat(
                                            mediaCodecSelector, toBaseLayerFormat(format));
                            return (baseSupport & 7) > (dvSupport & 7) ? baseSupport : dvSupport;
                        }
                        return super.supportsFormat(mediaCodecSelector, format);
                    }

                    @Override
                    protected List<MediaCodecInfo> getDecoderInfos(
                            MediaCodecSelector mediaCodecSelector,
                            Format format,
                            boolean requiresSecureDecoder)
                            throws MediaCodecUtil.DecoderQueryException {
                        if (format != null && isDolbyVisionProfile5(format)) {
                            Format dvFormat = ensureDolbyVisionMime(format);
                            if (mode == 2 || !hasNativeDolbyVisionDecoder(dvFormat)) {
                                return Collections.emptyList();
                            }
                            List<MediaCodecInfo> dvOnly = new ArrayList<>();
                            for (MediaCodecInfo info :
                                    super.getDecoderInfos(
                                            mediaCodecSelector, dvFormat, requiresSecureDecoder)) {
                                if (MimeTypes.VIDEO_DOLBY_VISION.equals(info.mimeType)
                                        && !isSoftwareCodec(info)) {
                                    dvOnly.add(info);
                                }
                            }
                            return dvOnly;
                        }
                        if (format != null
                                && MimeTypes.VIDEO_DOLBY_VISION.equals(format.sampleMimeType)) {
                            List<MediaCodecInfo> combined = new ArrayList<>();
                            if (mode != 2
                                    && displaySupportsDolbyVision
                                    && hasNativeDolbyVisionDecoder(format)) {
                                try {
                                    for (MediaCodecInfo info :
                                            super.getDecoderInfos(
                                                    mediaCodecSelector,
                                                    format,
                                                    requiresSecureDecoder)) {
                                        if (MimeTypes.VIDEO_DOLBY_VISION.equals(info.mimeType)) {
                                            combined.add(info);
                                        }
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                            try {
                                appendUnique(
                                        combined,
                                        super.getDecoderInfos(
                                                mediaCodecSelector,
                                                toBaseLayerFormat(format),
                                                requiresSecureDecoder));
                            } catch (Throwable ignored) {
                            }
                            if (!combined.isEmpty()) {
                                return mode == 2 ? combined : prioritizeHardwareDecoders(combined);
                            }
                        }
                        Format resolvedFormat = fallbackVideoFormat(format);
                        List<MediaCodecInfo> decoders =
                                new ArrayList<>(
                                        super.getDecoderInfos(
                                                mediaCodecSelector,
                                                resolvedFormat,
                                                requiresSecureDecoder));
                        if (mode != 2
                                && resolvedFormat != null
                                && resolvedFormat.codecs != null
                                && (MimeTypes.VIDEO_H265.equals(resolvedFormat.sampleMimeType)
                                        || MimeTypes.VIDEO_H264.equals(
                                                resolvedFormat.sampleMimeType))) {
                            // Ensure hardware decoders omitted due to conservative vendor XML
                            // Main10/level declarations are still attempted ahead of c2.android.*
                            try {
                                Format relaxed = resolvedFormat.buildUpon().setCodecs(null).build();
                                appendUnique(
                                        decoders,
                                        super.getDecoderInfos(
                                                mediaCodecSelector,
                                                relaxed,
                                                requiresSecureDecoder));
                            } catch (Throwable ignored) {
                            }
                        }
                        return mode == 2 ? decoders : prioritizeHardwareDecoders(decoders);
                    }

                    @Override
                    protected DecoderReuseEvaluation canReuseCodec(
                            MediaCodecInfo codecInfo, Format oldFormat, Format newFormat) {
                        DecoderReuseEvaluation eval =
                                super.canReuseCodec(codecInfo, oldFormat, newFormat);
                        if (eval.result == DecoderReuseEvaluation.REUSE_RESULT_NO
                                && (eval.discardReasons
                                                & ~DecoderReuseEvaluation
                                                        .DISCARD_REASON_VIDEO_COLOR_INFO_CHANGED)
                                        == 0
                                && oldFormat.colorInfo != null
                                && newFormat.colorInfo != null
                                && ColorInfo.isTransferHdr(newFormat.colorInfo)
                                && oldFormat.colorInfo.colorSpace == newFormat.colorInfo.colorSpace
                                && oldFormat.colorInfo.colorTransfer
                                        == newFormat.colorInfo.colorTransfer) {
                            return new DecoderReuseEvaluation(
                                    codecInfo.name,
                                    oldFormat,
                                    newFormat,
                                    DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION,
                                    0);
                        }
                        return eval;
                    }

                    @Override
                    protected MediaCodecAdapter.Configuration getMediaCodecConfiguration(
                            MediaCodecInfo codecInfo,
                            Format format,
                            MediaCrypto crypto,
                            float codecOperatingRate) {
                        Format resolved =
                                codecInfo != null
                                                && !MimeTypes.VIDEO_DOLBY_VISION.equals(
                                                        codecInfo.mimeType)
                                        ? toBaseLayerFormat(format)
                                        : format;
                        MediaCodecAdapter.Configuration config =
                                super.getMediaCodecConfiguration(
                                        codecInfo, resolved, crypto, codecOperatingRate);
                        MediaFormat mf = config.mediaFormat;
                        if (mf != null
                                && Build.VERSION.SDK_INT >= 23
                                && (codecInfo == null || !isSoftwareCodec(codecInfo))) {
                            if (!mf.containsKey(MediaFormat.KEY_PRIORITY)) {
                                mf.setInteger(MediaFormat.KEY_PRIORITY, 0);
                            }
                            if (Build.VERSION.SDK_INT >= 31
                                    && !mf.containsKey("allow-frame-drop")) {
                                mf.setInteger("allow-frame-drop", 1);
                            }
                        }
                        if (mf != null && Build.VERSION.SDK_INT >= 24) {
                            boolean isHdr =
                                    resolved != null && ColorInfo.isTransferHdr(resolved.colorInfo);
                            if (!isHdr
                                    && resolved != null
                                    && MimeTypes.VIDEO_H265.equals(resolved.sampleMimeType)) {
                                if (!mf.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                                    boolean hd = resolved.width >= 1280 || resolved.height >= 720;
                                    mf.setInteger(
                                            MediaFormat.KEY_COLOR_STANDARD,
                                            hd
                                                    ? MediaFormat.COLOR_STANDARD_BT709
                                                    : MediaFormat.COLOR_STANDARD_BT601_PAL);
                                }
                                if (!mf.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                                    mf.setInteger(
                                            MediaFormat.KEY_COLOR_TRANSFER,
                                            MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                                }
                                if (!mf.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                                    mf.setInteger(
                                            MediaFormat.KEY_COLOR_RANGE,
                                            MediaFormat.COLOR_RANGE_LIMITED);
                                }
                            }
                            if (codecInfo != null && isSoftwareCodec(codecInfo)) {
                                mf.setInteger(
                                        MediaFormat.KEY_COLOR_FORMAT,
                                        CodecCapabilities.COLOR_FormatYUV420Flexible);
                                if (isHdr && Build.VERSION.SDK_INT >= 31) {
                                    mf.setInteger(
                                            "color-transfer-request",
                                            MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                                }
                            } else if (isHdr
                                    && Build.VERSION.SDK_INT >= 31
                                    && ((appContext != null
                                                    && appContext
                                                                    .getSharedPreferences(
                                                                            Prefs.FILE, 0)
                                                                    .getInt(Prefs.VIDEO_OUTPUT, 0)
                                                            == 1)
                                            || !VideoOutput.displaySupportsHdr(appContext))) {
                                mf.setInteger(
                                        "color-transfer-request",
                                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                            }
                        }
                        return config;
                    }

                    @Override
                    protected DecoderReuseEvaluation onInputFormatChanged(FormatHolder formatHolder)
                            throws ExoPlaybackException {
                        if (formatHolder != null && formatHolder.format != null) {
                            if (formatHolder.format.frameRate > 1f) {
                                activeSourceFps = formatHolder.format.frameRate;
                            }
                            if (isDolbyVisionProfile5(formatHolder.format)) {
                                formatHolder.format = ensureDolbyVisionMime(formatHolder.format);
                            } else if (mode == 2
                                    || !displaySupportsDolbyVision
                                    || !hasNativeDolbyVisionDecoder(formatHolder.format)) {
                                formatHolder.format = toBaseLayerFormat(formatHolder.format);
                            }
                        }
                        return super.onInputFormatChanged(formatHolder);
                    }
                };
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) instanceof MediaCodecVideoRenderer) {
                out.set(i, doviFallbackRenderer);
                break;
            }
        }
    }

    @Override
    protected void buildTextRenderers(
            Context context,
            TextOutput output,
            Looper outputLooper,
            int extensionRendererMode,
            ArrayList<Renderer> out) {
        out.add(
                new TextRenderer(
                        output, outputLooper, MultiObjectPgsParser.createSubtitleDecoderFactory()));
    }
}
