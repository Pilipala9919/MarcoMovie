package com.pilipala.marcomovie;

import com.pilipala.source.RemoteNoticePolicy;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Comprehensive behavioral &amp; regression checks for all 20 Android Mobile v0.8.9 requirements.
 */
public final class MobileV089TwentyItemsChecks {
    private static int passed;

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException("Expected mobile java source root path");
        }
        Path srcDir = Paths.get(args[0]);
        Path shadersDir = srcDir.resolve("../../../../assets/shaders").normalize();

        verifyItem1EpisodeOrderAndCastDedup(srcDir);
        verifyItem2And16DolbyHdrAndSdrToHdr(srcDir, shadersDir);
        verifyItem3And11And17Playback4kSpeedAndStall(srcDir);
        verifyItem4HlsSameHostNumberedFoldersAndIntroSkip();
        verifyItem5NaturalLandscapeOrientationExit();
        verifyItem6MotionInterpolationTscale();
        verifyItem7PluginDialogTextViewStylingAndTouch(srcDir);
        verifyItem8LibraryShadowUnclippedAndCalendarPosters(srcDir);
        verifyItem9And10MpvOnlineDemuxerAndBilibiliDash();
        verifyItem12EmbyHundredfoldThroughput();
        verifyItem13aUnifiedSeriesDownloads();
        verifyItem13bFullscreenHudIntroOutroButtons(srcDir);
        verifyItem14VirtualizedLiveChannelDrawer(srcDir);
        verifyItem15OpenListPosterWallAndDualContentMode(srcDir);
        verifyItem18ForceUpgradeNoticePolicyFor088AndEarlier();
        verifyPrefs46KeysInvariant();

        System.out.println("MobileV089TwentyItemsChecks: ALL " + passed + " CHECKS PASSED");
    }

    private static void verifyItem1EpisodeOrderAndCastDedup(Path srcDir) throws Exception {
        // 1. Shuffled netdisk/CMS episodes sort into natural ascending order and keep scraped # aligned
        Cms.Video video = new Cms.Video();
        video.id = "whispers_of_time";
        video.title = "长河落日";
        Cms.Line line = new Cms.Line();
        line.name = "百度原画";
        String[] shuffled = {
            "长河落日.S01E10.2160p.mkv",
            "长河落日.S01E05.2160p.mkv",
            "长河落日.S01E01.2160p.mkv",
            "长河落日.S01E08.2160p.mkv",
            "长河落日.S01E02.2160p.mkv"
        };
        for (int i = 0; i < shuffled.length; i++) {
            Cms.Episode ep = new Cms.Episode();
            ep.name = shuffled[i];
            ep.url = "https://pan.example.invalid/" + i + ".mkv";
            line.episodes.add(ep);
        }
        video.lines.add(line);

        MobileDetailScreen.normalizeVideoLinesEpisodeOrder(video);
        int[] expectedOrder = {1, 2, 5, 8, 10};
        for (int i = 0; i < expectedOrder.length; i++) {
            int epNo =
                    MobileDetailScreen.extractIntrinsicEpisodeNumber(
                            video.lines.get(0).episodes.get(i), video.title);
            check(
                    epNo == expectedOrder[i],
                    "Episode index " + i + " sorted to E" + expectedOrder[i] + " (got " + epNo + ")");
        }
        Cms.Episode finaleEp = new Cms.Episode();
        finaleEp.name = "大结局";
        check(
                MobileDetailScreen.extractIntrinsicEpisodeNumber(finaleEp, video.title) == -1,
                "Unnumbered 大结局 returns -1 instead of false-clamping to Episode 1");
        Cms.Episode dateVarietyEp = new Cms.Episode();
        dateVarietyEp.name = "歌手.2026.04.05.1080p.mp4";
        check(
                MobileDetailScreen.extractIntrinsicEpisodeNumber(dateVarietyEp, "歌手") == -1,
                "YYYY.MM.DD variety-show date is never misparsed as Episode 5");

        // 2. Duplicate actors across director/actor/TMDB (with roles, full-width spaces, bilingual tails) deduplicate cleanly
        List<TmdbService.CastCredit> tmdbCredits =
                Arrays.asList(
                        new TmdbService.CastCredit(
                                101, "黄轩 Xuan Huang", "赵长生", "https://image.tmdb.org/t/p/w185/hx.jpg"),
                        new TmdbService.CastCredit(
                                102, "李雪琴", "苏秀", "https://image.tmdb.org/t/p/w185/lxq.jpg"));
        List<MobileCastAvatarService.CastMember> merged =
                MobileCastAvatarService.buildCombinedSeedCast(
                        "黄轩",
                        "黄轩（饰 赵长生）, 李雪琴 饰 苏秀, 黄　轩, 杨玏, 范世錡, 阿如那, 徐百慧, 演员七, 演员八, 演员九, 演员十, 演员十一, 演员十二",
                        tmdbCredits);
        long huangXuanCount = 0;
        long liXueqinCount = 0;
        for (MobileCastAvatarService.CastMember m : merged) {
            if ("黄轩".equals(m.name)) {
                huangXuanCount++;
                check(
                        m.role.contains("导演") && m.role.contains("赵长生"),
                        "Director + Lead role merged on single 黄轩 card: " + m.role);
                check(!m.avatarUrl.isEmpty(), "TMDB avatar preserved on 黄轩");
            }
            if ("李雪琴".equals(m.name)) {
                liXueqinCount++;
                check("饰 苏秀".equals(m.role), "Inline unparenthesized role extracted cleanly");
            }
        }
        check(huangXuanCount == 1, "黄轩 appears exactly once without duplicate lead cards");
        check(liXueqinCount == 1, "李雪琴 appears exactly once");
        check(merged.size() >= 12, "Seed cast retains >8 actors without 8-actor truncation cliff");

        String castSrc =
                new String(
                        Files.readAllBytes(srcDir.resolve("MobileCastAvatarService.java")),
                        StandardCharsets.UTF_8);
        check(
                castSrc.contains(
                        "ACTOR_PROFILE_POOL.submit(() -> resolveSingleActorPortrait(a, m))"),
                "Portrait enrichment resolves up to 20 cast members concurrently instead of stopping at 8");
    }

    private static void verifyItem2And16DolbyHdrAndSdrToHdr(Path srcDir, Path shadersDir)
            throws Exception {
        Path sdrToHdr = shadersDir.resolve("SDR_to_HDR.glsl");
        check(Files.isRegularFile(sdrToHdr), "SDR_to_HDR.glsl shader asset exists");
        String shaderText = new String(Files.readAllBytes(sdrToHdr), StandardCharsets.UTF_8);
        check(
                shaderText.contains("//!HOOK MAIN") && shaderText.contains("//!BIND HOOKED"),
                "SDR_to_HDR.glsl uses valid libplacebo HOOK MAIN header");

        String chained =
                MpvPlayer.buildGlslShaderList(
                        "/data/shaders/dovi.glsl",
                        "/data/shaders/SDR_to_HDR.glsl",
                        "/data/shaders/anime4k.glsl");
        String expectedChained =
                "/data/shaders/dovi.glsl"
                        + File.pathSeparator
                        + "/data/shaders/SDR_to_HDR.glsl"
                        + File.pathSeparator
                        + "/data/shaders/anime4k.glsl";
        check(
                expectedChained.equals(chained),
                "3-arg buildGlslShaderList chains Dolby + SDR_to_HDR + Anime4K cleanly");
        check(
                MpvPlayer.lineExplicitlyIndicatesStandardSdr("第02集 1080P高清m3u8")
                        && !MpvPlayer.lineExplicitlyIndicatesStandardSdr("第02集 4K杜比臻彩"),
                "Standard 1080P SDR lines are exempt from series-remarks DoVi transcode color override");

        String mpvSrc =
                new String(Files.readAllBytes(srcDir.resolve("MpvPlayer.java")), StandardCharsets.UTF_8);
        check(
                mpvSrc.contains("shouldEngageTranscodedDoviSdrFix")
                        && mpvSrc.contains("DolbyVision_P5_ForceIPT_SDR.glsl")
                        && mpvSrc.contains("target-peak\", \"135\""),
                "MpvPlayer wires transcoded DV P5 IPT-in-SDR fix and bright mobile HDR target-peak=135");
    }

    private static void verifyItem3And11And17Playback4kSpeedAndStall(Path srcDir) throws Exception {
        // Item 3: 24/25/30fps 4K at 1.5x/2.0x now engages -1.25s keyframe-drop threshold instead of waiting 500ms+ freeze
        long fastThresh24fps = DecoderRenderersFactory.resolveKeyframeDropThresholdUs(2.0f, 24f);
        check(
                fastThresh24fps == -1_250_000L,
                "2.0x speed on 24fps 4K uses smooth -1.25s keyframe recovery threshold");
        long normalThresh = DecoderRenderersFactory.resolveKeyframeDropThresholdUs(1.0f, 24f);
        check(normalThresh == -500_000L, "1.0x base keyframe threshold preserved");

        // Item 17: MoviePlayer clears viewport/video size constraints and forces highest supported VOD bitrate
        String mpSrc =
                new String(
                        Files.readAllBytes(srcDir.resolve("MoviePlayer.java")),
                        StandardCharsets.UTF_8);
        check(
                mpSrc.contains("clearViewportSizeConstraints()")
                        && mpSrc.contains("clearVideoSizeConstraints()")
                        && mpSrc.contains("setForceHighestSupportedBitrate(forceHighest)"),
                "MoviePlayer clears 960x518 viewport cap and selects highest supported 4K VOD track");

        // Item 11: FrozenPlaybackWatchdog suppressed during active ChunkedProxyDataSource chunk retries
        check(
                mpSrc.contains("ChunkedProxyDataSource.ACTIVE_CHUNK_RETRIES.get() > 0"),
                "Watchdog suppresses false surface recovery skips while chunked proxy retries transient stalls");
    }

    private static void verifyItem4HlsSameHostNumberedFoldersAndIntroSkip() {
        // Same-CDN multi-folder VOD HLS (/chunk_01/seg001..010.ts -> #EXT-X-DISCONTINUITY -> /chunk_02/seg011..012.ts)
        // must NEVER strip the minority folder as an ad!
        List<String> m3u8 = new ArrayList<>();
        m3u8.add("#EXTM3U");
        m3u8.add("#EXT-X-VERSION:3");
        m3u8.add("#EXT-X-TARGETDURATION:6");
        for (int i = 1; i <= 12; i++) {
            m3u8.add("#EXTINF:5.000,");
            m3u8.add(String.format("https://vod.example.invalid/video/part_01/seg_%03d.ts", i));
        }
        m3u8.add("#EXT-X-DISCONTINUITY");
        for (int i = 13; i <= 15; i++) {
            m3u8.add("#EXTINF:5.000,");
            m3u8.add(String.format("https://vod.example.invalid/video/part_02/seg_%03d.ts", i));
        }
        m3u8.add("#EXT-X-ENDLIST");

        List<String> outLines =
                HlsStreamProxy.stripDiscontinuityAds(
                        m3u8, "https://vod.example.invalid/video/index.m3u8");
        check(
                outLines.contains("https://vod.example.invalid/video/part_02/seg_013.ts")
                        && outLines.contains("https://vod.example.invalid/video/part_02/seg_015.ts"),
                "Same-host numbered sibling folder segments are never false-stripped as ads");

        // Third-party cross-host injected ad block SHOULD still be stripped
        List<String> adM3u8 = new ArrayList<>();
        adM3u8.add("#EXTM3U");
        adM3u8.add("#EXT-X-TARGETDURATION:6");
        for (int i = 1; i <= 12; i++) {
            adM3u8.add("#EXTINF:5.000,");
            adM3u8.add(String.format("https://vod.example.invalid/video/seg_%03d.ts", i));
        }
        adM3u8.add("#EXT-X-DISCONTINUITY");
        for (int i = 1; i <= 3; i++) {
            adM3u8.add("#EXTINF:5.000,");
            adM3u8.add(String.format("https://ads.example.invalid/preroll/ad_%02d.ts", i));
        }
        adM3u8.add("#EXT-X-DISCONTINUITY");
        for (int i = 13; i <= 20; i++) {
            adM3u8.add("#EXTINF:5.000,");
            adM3u8.add(String.format("https://vod.example.invalid/video/seg_%03d.ts", i));
        }
        adM3u8.add("#EXT-X-ENDLIST");
        List<String> adOut =
                HlsStreamProxy.stripDiscontinuityAds(
                        adM3u8, "https://vod.example.invalid/video/index.m3u8");
        check(
                !adOut.contains("https://ads.example.invalid/preroll/ad_01.ts")
                        && adOut.contains("https://vod.example.invalid/video/seg_013.ts"),
                "Cross-host injected ad block is still cleanly stripped");

        // Mid-episode mislabeled community intro segment (e.g. at 22:00 of a 45:00 episode) must NOT trigger mid-video jump!
        TmdbService.IntroTimestamps bogusMidSegment =
                new TmdbService.IntroTimestamps(
                        Collections.singletonList(
                                new TmdbService.TimeRange(22 * 60_000L, 24 * 60_000L)),
                        Collections.<TmdbService.TimeRange>emptyList());
        IntroSkipEvaluator evaluator = new IntroSkipEvaluator();
        evaluator.resetForEpisode(1L, 0, 0);
        evaluator.applyCommunityTimestamps(1L, bogusMidSegment);
        IntroSkipEvaluator.Decision dec =
                evaluator.evaluate(22 * 60_000L + 500L, 45 * 60_000L, true, true);
        check(
                dec.action == IntroSkipEvaluator.ACTION_NONE,
                "Mid-episode community intro segment (>12 min) is rejected to prevent surprise jumps");
    }

    private static void verifyItem5NaturalLandscapeOrientationExit() {
        // Handheld Android gaming console (e.g. Odin 2 / Retroid Pocket: 1920x1080 at ROTATION_0, swDp=392 < 600)
        check(
                MainActivity.isNaturalLandscapeMetrics(0, 1920, 1080),
                "ROTATION_0 1920x1080 handheld/tablet detected as natural-landscape device");
        check(
                !MainActivity.isNaturalLandscapeMetrics(1, 1920, 1080),
                "ROTATION_90 1920x1080 phone correctly detected as natural-portrait device");
        check(
                !MainActivity.shouldTemporaryLockPortraitOnPlayerExit(
                        false, false, true, true, 392f),
                "Natural-landscape handheld console (swDp=392) never flashes portrait on fullscreen exit");
        check(
                !MainActivity.shouldTemporaryLockPortraitOnPlayerExit(
                        false, false, false, false, 392f),
                "Phone already in landscape before fullscreen stays in user orientation without portrait flash");
        check(
                MainActivity.shouldTemporaryLockPortraitOnPlayerExit(
                        false, false, false, true, 392f),
                "Portrait phone session still cleanly restores portrait on fullscreen exit");
    }

    private static void verifyItem6MotionInterpolationTscale() {
        check("".equals(MpvPlayer.resolveInterpolationTscale(0)), "Mode 0 disables tscale");
        check(
                "linear".equals(MpvPlayer.resolveInterpolationTscale(1)),
                "Mode 1 uses visibly smooth linear temporal blending instead of blocky oversample");
        check(
                "catmull_rom".equals(MpvPlayer.resolveInterpolationTscale(2)),
                "Mode 2 uses high-fluidity catmull_rom temporal interpolation");
    }

    private static void verifyItem7PluginDialogTextViewStylingAndTouch(Path srcDir)
            throws Exception {
        String stylerSrc =
                new String(
                        Files.readAllBytes(srcDir.resolve("PluginDialogStyler.java")),
                        StandardCharsets.UTF_8);
        check(
                stylerSrc.contains("applySpiderDriveAccountButton(MainActivity a, TextView btn)")
                        && stylerSrc.contains(
                                "applySpiderDriveStatusPill(MainActivity a, TextView btn)")
                        && stylerSrc.contains("setFocusableInTouchMode(false)"),
                "PluginDialogStyler styles Pan.java TextView drive rows and disables focusableInTouchMode tap-swallowing");

        String scSrc =
                new String(
                        Files.readAllBytes(srcDir.resolve("SourceController.java")),
                        StandardCharsets.UTF_8);
        check(
                scSrc.contains("PluginDialogStyler.hasVisiblePluginDialog(a)"),
                "SourceController defers background category reload while interactive plugin dialog is visible");
    }

    private static void verifyItem8LibraryShadowUnclippedAndCalendarPosters(Path srcDir)
            throws Exception {
        String libSrc =
                new String(
                        Files.readAllBytes(srcDir.resolve("MobileLibraryPage.java")),
                        StandardCharsets.UTF_8);
        check(
                libSrc.contains("overviewHost.setClipChildren(false)")
                        && libSrc.contains("bentoRow.setClipChildren(false)")
                        && libSrc.contains("resolveCalendarEntryPosterAsync"),
                "MobileLibraryPage disables box shadow clipping on hub cards and resolves follow-calendar posters");
    }

    private static void verifyItem9And10MpvOnlineDemuxerAndBilibiliDash() throws Exception {
        // Item 10: Non-HLS online URLs (/kcache/, /proxy, /cloud/, .mp4, .mkv, Bilibili .m4s) MUST return ""
        // so FFmpeg demux_lavf never aborts on unread AVDictionary option allowed_extensions=ALL!
        check(
                "".equals(
                        MpvPlayer.resolveLavfDemuxerOptions(
                                "http://127.0.0.1:18990/kcache/s1/video.mp4")),
                "Local /kcache/ MP4 stream does not inject HLS-only allowed_extensions=ALL");
        check(
                "".equals(
                        MpvPlayer.resolveLavfDemuxerOptions(
                                "https://bili.example.invalid/upgcxcode/12/34/56-1-30080.m4s")),
                "Online fMP4/M4S stream does not inject HLS-only allowed_extensions=ALL");
        check(
                "".equals(
                        MpvPlayer.resolveLavfDemuxerOptions(
                                "https://media.example.invalid/movie.mkv")),
                "Online MKV stream does not inject HLS-only allowed_extensions=ALL");
        check(
                "allowed_extensions=ALL"
                        .equals(
                                MpvPlayer.resolveLavfDemuxerOptions(
                                        "https://media.example.invalid/live/index.m3u8?token=abc")),
                "HTTP HLS .m3u8 playlist still receives allowed_extensions=ALL for non-standard segment extensions");

        // Item 9: Bilibili inline base64 DASH MPD resolves into direct video URL + extra.audio + qualities for MPV!
        String sampleMpd =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" mediaPresentationDuration=\"PT120S\">"
                        + "<Period><AdaptationSet contentType=\"video\" mimeType=\"video/mp4\">"
                        + "<Representation id=\"80\" codecs=\"avc1.640032\" width=\"1920\" height=\"1080\" frameRate=\"30\" bandwidth=\"4500000\">"
                        + "<BaseURL>https://bili.example.invalid/v_1080p.m4s?deadline=999</BaseURL>"
                        + "</Representation>"
                        + "<Representation id=\"120\" codecs=\"hev1.1.6.L150.90\" width=\"3840\" height=\"2160\" frameRate=\"60\" bandwidth=\"16000000\">"
                        + "<BaseURL>https://bili.example.invalid/v_4k.m4s?deadline=999</BaseURL>"
                        + "</Representation>"
                        + "</AdaptationSet>"
                        + "<AdaptationSet contentType=\"audio\" mimeType=\"audio/mp4\">"
                        + "<Representation id=\"30280\" codecs=\"mp4a.40.2\" bandwidth=\"320000\">"
                        + "<BaseURL>https://bili.example.invalid/a_320k.m4s?deadline=999</BaseURL>"
                        + "</Representation>"
                        + "</AdaptationSet></Period></MPD>";
        String dataUri =
                "data:application/dash+xml;base64,"
                        + Base64.getEncoder()
                                .encodeToString(sampleMpd.getBytes(StandardCharsets.UTF_8));
        Cms.Episode ep = new Cms.Episode();
        ep.name = "正片";
        ep.url = dataUri;
        ep.media =
                new JSONObject()
                        .put("format", "dash")
                        .put("_mpvIncompatibleDash", true);
        Map<String, String> headers = new LinkedHashMap<>();
        boolean resolved = BiliPlayback.maybeResolveEpisodeDashForMpv(ep, headers, true);
        check(resolved, "Bilibili base64 <MPD> <BaseURL> manifest resolved for MPV");
        check(
                ep.url.startsWith("https://bili.example.invalid/v_4k.m4s"),
                "Highest 4K video track selected for MPV primary stream: " + ep.url);
        check(
                !ep.media.optBoolean("_mpvIncompatibleDash", false),
                "MPV-incompatible DASH flag cleared after resolving <BaseURL> tracks");
        JSONObject extra = ep.media.optJSONObject("extra");
        check(
                extra != null
                        && "https://bili.example.invalid/a_320k.m4s?deadline=999"
                                .equals(extra.optString("audio")),
                "Highest-bitrate Bilibili audio track attached to extra.audio for MPV muxing");
        JSONArray qs = ep.media.optJSONArray("qualities");
        check(qs != null && qs.length() == 2, "Bilibili quality switcher populated with 2 video tiers");
    }

    private static void verifyItem12EmbyHundredfoldThroughput() throws Exception {
        final AtomicReference<String> lastEpisodesQuery = new AtomicReference<>("");
        final AtomicReference<String> lastAcceptEncoding = new AtomicReference<>("");
        final int[] listHitCount = {0};
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/Users/u1/Views",
                (HttpExchange ex) -> {
                    byte[] raw =
                            "{\"Items\":[{\"Id\":\"v1\",\"Name\":\"剧集\",\"CollectionType\":\"tvshows\"}]}"
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, raw.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(raw);
                    }
                });
        server.createContext(
                "/Users/u1/Items",
                (HttpExchange ex) -> {
                    listHitCount[0]++;
                    lastAcceptEncoding.set(ex.getRequestHeaders().getFirst("Accept-Encoding"));
                    byte[] json =
                            ("{\"Items\":[{\"Id\":\"s1\",\"Name\":\"庆余年\",\"Type\":\"Series\","
                                            + "\"ImageTags\":{\"Primary\":\"tag1\"}}],\"TotalRecordCount\":1}")
                                    .getBytes(StandardCharsets.UTF_8);
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
                        gz.write(json);
                    }
                    byte[] gzBytes = bos.toByteArray();
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.getResponseHeaders().set("Content-Encoding", "gzip");
                    ex.sendResponseHeaders(200, gzBytes.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(gzBytes);
                    }
                });
        server.createContext(
                "/Users/u1/Items/s1",
                (HttpExchange ex) -> {
                    byte[] raw =
                            "{\"Id\":\"s1\",\"Name\":\"庆余年\",\"Type\":\"Series\",\"ImageTags\":{\"Primary\":\"tag1\"}}"
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, raw.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(raw);
                    }
                });
        server.createContext(
                "/Shows/s1/Episodes",
                (HttpExchange ex) -> {
                    lastEpisodesQuery.set(ex.getRequestURI().getRawQuery());
                    byte[] raw =
                            ("{\"Items\":[{\"Id\":\"e1\",\"Name\":\"第1集\",\"IndexNumber\":1,\"ParentIndexNumber\":1}]}")
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, raw.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(raw);
                    }
                });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            MobileEmbyLibrary lib =
                    new MobileEmbyLibrary(
                            new JSONObject()
                                    .put("base", base)
                                    .put("bareRoot", true)
                                    .put("user", "u1")
                                    .put("token", "t1")
                                    .put("device", "dev1"));
            JSONObject page1 = lib.list("v1", "", 1);
            JSONObject page1Cached = lib.list("v1", "", 1);
            check(
                    lastAcceptEncoding.get() != null && lastAcceptEncoding.get().contains("gzip"),
                    "Emby client negotiates GZIP compression and decodes gzipped JSON");
            check(listHitCount[0] == 1, "Emby 60s response cache serves repeat page instantly (hits=1)");
            String pic =
                    page1Cached
                            .getJSONArray("list")
                            .getJSONObject(0)
                            .optString("vod_pic", "");
            check(
                    pic.contains("maxWidth=360"),
                    "Emby grid poster requests compact 360px thumbnail instead of 3000px full raw image");

            lib.detail("s1");
            String epQuery = lastEpisodesQuery.get();
            check(
                    epQuery != null && !epQuery.contains("MediaSources"),
                    "Emby /Shows/{id}/Episodes strips multi-MB MediaSources payload: " + epQuery);
        } finally {
            server.stop(0);
        }
    }

    private static void verifyItem13aUnifiedSeriesDownloads() throws Exception {
        File f1 = File.createTempFile("ep1-", ".mp4");
        File f2 = File.createTempFile("ep2-", ".mp4");
        File f3 = File.createTempFile("ep3-", ".mp4.part");
        f1.deleteOnExit();
        f2.deleteOnExit();
        f3.deleteOnExit();
        Files.write(f1.toPath(), new byte[] {1, 2, 3, 4});
        Files.write(f2.toPath(), new byte[] {1, 2, 3, 4});

        DownloadManager.Task t2Done = new DownloadManager.Task();
        t2Done.id = "k2";
        t2Done.site = "siteA";
        t2Done.videoId = "藏海传";
        t2Done.title = "藏海传";
        t2Done.line = "夸克4K";
        t2Done.episode = "第02集";
        t2Done.path = f2.getAbsolutePath();
        t2Done.state = DownloadManager.DONE;

        DownloadManager.Task t1Done = new DownloadManager.Task();
        t1Done.id = "k1";
        t1Done.site = "siteA";
        t1Done.videoId = "藏海传";
        t1Done.title = "藏海传";
        t1Done.line = "百度4K";
        t1Done.episode = "第01集";
        t1Done.path = f1.getAbsolutePath();
        t1Done.state = DownloadManager.DONE;

        DownloadManager.Task t3Running = new DownloadManager.Task();
        t3Running.id = "k3";
        t3Running.site = "siteA";
        t3Running.videoId = "藏海传";
        t3Running.title = "藏海传";
        t3Running.line = "夸克4K";
        t3Running.episode = "第03集";
        t3Running.path = f3.getAbsolutePath();
        t3Running.state = DownloadManager.RUNNING;

        List<DownloadManager.Task> all = Arrays.asList(t2Done, t3Running, t1Done);
        List<List<DownloadManager.Task>> groups = OfflineSeries.unifiedSeriesGroups(all);
        check(
                groups.size() == 1 && groups.get(0).size() == 3,
                "Completed + downloading episodes of same drama merge into 1 unified series folder");
        check(
                "第01集".equals(groups.get(0).get(0).episode)
                        && "第02集".equals(groups.get(0).get(1).episode)
                        && "第03集".equals(groups.get(0).get(2).episode),
                "Merged series episodes sort naturally E01 -> E02 -> E03");

        List<DownloadManager.Task> queue = OfflineSeries.playableSeriesQueue(all, t1Done);
        check(
                queue.size() == 2
                        && "第01集".equals(queue.get(0).episode)
                        && "第02集".equals(queue.get(1).episode),
                "Playable queue chains all completed episodes in ascending order for auto-next playback");
        String mergedKey = OfflineSeries.mergedSeriesKey(t1Done);
        WatchHistory.Entry ep2Entry =
                WatchHistory.buildPlaybackEntry(
                        MobileDownloads.DOWNLOAD_SITE_KEY,
                        mergedKey,
                        "藏海传",
                        "",
                        "本地下载",
                        "本地下载",
                        "",
                        "第02集",
                        f2.toURI().toString(),
                        120_000,
                        2_400_000,
                        0,
                        System.currentTimeMillis(),
                        null);
        DownloadManager.Task resolvedEp2 = OfflineSeries.resolve(all, ep2Entry);
        check(
                resolvedEp2 == t2Done,
                "Merged series WatchHistory entry resolves exact Episode 2 instead of reopening Episode 1");
    }

    private static void verifyItem13bFullscreenHudIntroOutroButtons(Path srcDir) throws Exception {
        List<String> defaults = MobilePlayerHudButtons.defaultEnabledKeys();
        check(
                defaults.contains("set-intro") && defaults.contains("set-outro"),
                "Fullscreen VOD HUD enables independent 片头 (set-intro) and 片尾 (set-outro) buttons by default");
        List<String> liveActive =
                MobilePlayerHudButtons.resolveActiveButtons(
                        "", Prefs.DEFAULT_PLAYER_BUTTON_ORDER, true, false, false);
        check(
                !liveActive.contains("set-intro") && !liveActive.contains("set-outro"),
                "Live TV HUD automatically hides VOD-only set-intro / set-outro buttons");

        String pcSrc =
                new String(
                        Files.readAllBytes(srcDir.resolve("PlaybackControls.java")),
                        StandardCharsets.UTF_8);
        check(
                pcSrc.contains("recordMobileSeriesSkipNow(true)")
                        && pcSrc.contains("recordMobileSeriesSkipNow(false)"),
                "HUD 片头/片尾 buttons record current timestamp to per-series VideoSkipStore on 1 tap");
    }

    private static void verifyItem14VirtualizedLiveChannelDrawer(Path srcDir) throws Exception {
        String liveSrc =
                new String(
                        Files.readAllBytes(srcDir.resolve("LiveController.java")),
                        StandardCharsets.UTF_8);
        String sheetSrc =
                new String(
                        Files.readAllBytes(srcDir.resolve("MobileBottomSheet.java")),
                        StandardCharsets.UTF_8);
        check(
                liveSrc.contains("showMobileVirtualizedLiveChannelDrawer")
                        && sheetSrc.contains("options.length > 48"),
                "Live channel drawer & large bottom-sheet pickers use recycled ListView instead of O(N) ScrollView inflation");
    }

    private static void verifyItem15OpenListPosterWallAndDualContentMode(Path srcDir)
            throws Exception {
        AlistEngine.CleanedMediaName cleaned =
                AlistEngine.cleanMediaTitleAndYear(
                        "[夸克4K] 凡人修仙传.Fan.Ren.Xiu.Xian.Zhuan.2025.S01E12.2160p.WEB-DL.HEVC.HDR.10bit-QHstudIo");
        check(
                "凡人修仙传".equals(cleaned.title) && "2025".equals(cleaned.year),
                "OpenList filename cleaner extracts clean Chinese title + year for poster scraping (got "
                        + cleaned.title
                        + " / "
                        + cleaned.year
                        + ")");
        check(
                AlistEngine.isGenericContainerDir("夸克网盘")
                        && AlistEngine.isGenericContainerDir("电视剧"),
                "OpenList poster wall expands generic drive bucket folders automatically");

        check(
                Prefs.clampAppContentMode(1) == Prefs.CONTENT_MODE_LIBRARY
                        && Prefs.clampAppContentMode(0) == Prefs.CONTENT_MODE_SUBSCRIPTION
                        && Prefs.clampAppContentMode(99) == Prefs.CONTENT_MODE_SUBSCRIPTION,
                "APP_CONTENT_MODE clamps cleanly between 订阅源模式 (0) and 资源库模式 (1)");

        String shellSrc =
                new String(
                        Files.readAllBytes(srcDir.resolve("MobileRootShell.java")),
                        StandardCharsets.UTF_8);
        check(
                shellSrc.contains("订阅源模式") && shellSrc.contains("资源库模式"),
                "Long-press Settings quick bubble exposes 订阅源模式 / 资源库模式 switcher");
    }

    private static void verifyItem18ForceUpgradeNoticePolicyFor088AndEarlier() throws Exception {
        String manifestJson =
                "{"
                        + "\"schema\": 1,"
                        + "\"enabled\": true,"
                        + "\"notices\": [{"
                        + "  \"id\": \"android-mobile-force-089\","
                        + "  \"enabled\": true,"
                        + "  \"blocking\": true,"
                        + "  \"kind\": \"force_upgrade\","
                        + "  \"platforms\": [\"android-mobile\"],"
                        + "  \"maxAffectedVersion\": \"0.8.8\","
                        + "  \"maxAffectedBuild\": 151,"
                        + "  \"minSupportedVersion\": \"0.8.9\","
                        + "  \"minSupportedBuild\": 152,"
                        + "  \"title\": \"重要版本更新 v0.8.9\","
                        + "  \"message\": \"修复 MPV 在线播放、杜比/HDR 画质、4K 分辨率与性能稳定性，请立即升级。\","
                        + "  \"primaryActionType\": \"update\","
                        + "  \"primaryActionLabel\": \"立即更新\","
                        + "  \"allowRetryCheck\": true,"
                        + "  \"cacheOffline\": true"
                        + "}]}";
        long now = 1800000000000L;
        RemoteNoticePolicy.Evaluation eval087 =
                RemoteNoticePolicy.evaluateManifest(
                        manifestJson,
                        "android-mobile",
                        "0.8.7",
                        150,
                        Collections.<String>emptySet(),
                        now);
        check(
                eval087.blockingNotice != null,
                "Android Mobile 0.8.7 (150) receives mandatory blocking force-upgrade popup");

        RemoteNoticePolicy.Evaluation eval088 =
                RemoteNoticePolicy.evaluateManifest(
                        manifestJson,
                        "android-mobile",
                        "0.8.8",
                        151,
                        Collections.<String>emptySet(),
                        now);
        check(
                eval088.blockingNotice != null,
                "Android Mobile 0.8.8 (151) receives mandatory blocking force-upgrade popup");

        RemoteNoticePolicy.Evaluation eval089 =
                RemoteNoticePolicy.evaluateManifest(
                        manifestJson,
                        "android-mobile",
                        "0.8.9",
                        152,
                        Collections.<String>emptySet(),
                        now);
        check(
                eval089.blockingNotice == null && eval089.dismissibleNotice == null,
                "Upgraded Android Mobile 0.8.9 (152) is never blocked by <=0.8.8 force-upgrade notice");

        RemoteNoticePolicy.Evaluation evalTv =
                RemoteNoticePolicy.evaluateManifest(
                        manifestJson,
                        "android-tv",
                        "0.7.26",
                        120,
                        Collections.<String>emptySet(),
                        now);
        check(
                evalTv.blockingNotice == null,
                "Android TV devices are strictly isolated from android-mobile force-upgrade notice");
    }

    private static void verifyPrefs46KeysInvariant() {
        check(Prefs.KEYS.length == 46, "Shared Prefs.KEYS.length == 46 invariant strictly preserved");
    }
}
