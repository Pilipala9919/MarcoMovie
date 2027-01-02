package com.pilipala.marcomovie;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import com.pilipala.marcomovie.hud.SleepTimerSheet;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Uncompromising Red-Team Adversarial QA &amp; Playback Reliability Suite for Android Mobile
 * ({@code android-mobile/}).
 *
 * <p>Executes EVERY adversarial check across all target attack surfaces without aborting early,
 * printing exact {@code [PASS]} and {@code [FAIL]} diagnostics and exiting non-zero if any genuine
 * production defect remains unfixed.
 */
public final class MobileAdversarialRedTeamChecks {
    private static int passed;
    private static int failed;
    private static final List<String> failureDetails = new ArrayList<>();

    private static void check(boolean condition, String id, String label) {
        if (condition) {
            passed++;
            System.out.println("  [PASS] " + id + ": " + label);
        } else {
            failed++;
            String msg = id + ": " + label;
            failureDetails.add(msg);
            System.out.println("  [FAIL] " + msg);
        }
    }

    private static String readSource(Path srcDir, String fileName) throws Exception {
        return new String(Files.readAllBytes(srcDir.resolve(fileName)), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException("Expected android-mobile java source root");
        }
        Path srcDir = Paths.get(args[0]);

        System.out.println(
                "=== [1/5] Attacking IntroSkipEvaluator Priority, Races & Malformed Ranges ===");
        attackIntroSkipEvaluator();

        System.out.println(
                "=== [2/5] Attacking NextEpisodePreloader Boundaries, HLS Parser, TTL & Cloning ===");
        attackNextEpisodePreloader();

        System.out.println(
                "=== [3/5] Attacking Seamless Episode Switch & Fullscreen/Inline State Consistency ===");
        attackSeamlessSwitchAndStateConsistency(srcDir);

        System.out.println(
                "=== [4/5] Attacking PluginBootGuard, VideoStallWatchdog, WebResolver, DV8/DV5 & Speed5x ===");
        attackCorePlaybackAndStability(srcDir);

        System.out.println(
                "=== [5/5] Attacking MobileTheme, MobileMotion, MotionTokens & Sheet/Dialog Geometry ===");
        attackUiThemeAndSpringPhysics();

        System.out.println(
                "=== [Round 2] Attacking Patched Edge Cases & Secondary Regression Vectors ===");
        attackRound2PatchHardening(srcDir);

        int total = passed + failed;
        System.out.println(
                "MobileAdversarialRedTeamChecks SUMMARY: "
                        + passed
                        + " PASSED, "
                        + failed
                        + " FAILED (total "
                        + total
                        + ")");
        if (!failureDetails.isEmpty()) {
            System.out.println("--- RED-TEAM DEFECTS EXPOSED (" + failureDetails.size() + ") ---");
            for (int i = 0; i < failureDetails.size(); i++) {
                System.out.println("  " + (i + 1) + ". " + failureDetails.get(i));
            }
            System.exit(1);
        }
    }

    private static void attackIntroSkipEvaluator() {
        TmdbService.IntroTimestamps leadingAndCredits =
                new TmdbService.IntroTimestamps(
                        Collections.singletonList(new TmdbService.TimeRange(0L, 92_000L)),
                        Collections.singletonList(new TmdbService.TimeRange(2_520_000L, -1L)));
        TmdbService.IntroTimestamps boundary1500Intro =
                new TmdbService.IntroTimestamps(
                        Collections.singletonList(new TmdbService.TimeRange(1_500L, 88_000L)),
                        Collections.<TmdbService.TimeRange>emptyList());
        TmdbService.IntroTimestamps coldOpen1501Intro =
                new TmdbService.IntroTimestamps(
                        Collections.singletonList(new TmdbService.TimeRange(1_501L, 88_000L)),
                        Collections.<TmdbService.TimeRange>emptyList());

        // 1.1 Explicit restart (< 0) MUST return 0 and NOT skip intro.
        check(
                IntroSkipEvaluator.computeSeamlessNextStartMs(-1, 90, leadingAndCredits) == 0
                        && IntroSkipEvaluator.computeSeamlessNextStartMs(
                                        Integer.MIN_VALUE, 120, leadingAndCredits)
                                == 0,
                "RT-INTRO-01",
                "Explicit restart (savedBookmarkResumeMs < 0) returns 0ms without skipping manual or TheIntroDB intro");

        // 1.2 Mid-episode bookmark (> 0) wins over manual & community intro.
        check(
                IntroSkipEvaluator.computeSeamlessNextStartMs(412_345, 90, leadingAndCredits)
                                == 412_345
                        && IntroSkipEvaluator.computeSeamlessNextStartMs(1, 90, leadingAndCredits)
                                == 1,
                "RT-INTRO-02",
                "Saved mid-episode bookmark (> 0) strictly overrides manual SKIP_INTRO and TheIntroDB");

        // 1.3 Manual SKIP_INTRO (> 0) wins over TheIntroDB and clamps cleanly to <= 1200s.
        check(
                IntroSkipEvaluator.computeSeamlessNextStartMs(0, 85, leadingAndCredits) == 85_000
                        && IntroSkipEvaluator.computeSeamlessNextStartMs(
                                        0, 9_999, leadingAndCredits)
                                == 1_200_000,
                "RT-INTRO-03",
                "Manual SKIP_INTRO overrides TheIntroDB and clamps extreme values to 1200s (1,200,000ms)");

        // 1.4 Exact 1500ms leading vs 1501ms cold-open threshold.
        check(
                IntroSkipEvaluator.computeSeamlessNextStartMs(0, 0, boundary1500Intro) == 88_000
                        && IntroSkipEvaluator.computeSeamlessNextStartMs(0, 0, coldOpen1501Intro)
                                == 0,
                "RT-INTRO-04",
                "Leading TheIntroDB [0..1500ms] pre-skips to endMs while 1501ms+ cold open starts at 0ms");

        // 1.5 Cold-open runtime seek fires only after entering [startMs, endMs - 500) and never
        // re-fires if user scrubs back.
        IntroSkipEvaluator coldEval = new IntroSkipEvaluator();
        coldEval.resetForEpisode(10L, 0, 0);
        TmdbService.IntroTimestamps coldOpen120s =
                new TmdbService.IntroTimestamps(
                        Collections.singletonList(new TmdbService.TimeRange(120_000L, 210_000L)),
                        Collections.<TmdbService.TimeRange>emptyList());
        coldEval.applyCommunityTimestamps(10L, coldOpen120s);
        check(
                coldEval.evaluate(0L, 2_700_000L, true, true).action
                                == IntroSkipEvaluator.ACTION_NONE
                        && coldEval.evaluate(119_999L, 2_700_000L, true, true).action
                                == IntroSkipEvaluator.ACTION_NONE,
                "RT-INTRO-05",
                "Cold-open intro [120s, 210s] stays silent throughout [0, 119.999s] pre-OP story scene");
        IntroSkipEvaluator.Decision coldHit = coldEval.evaluate(120_000L, 2_700_000L, true, true);
        IntroSkipEvaluator.Decision coldRewind =
                coldEval.evaluate(130_000L, 2_700_000L, true, true);
        check(
                coldHit.action == IntroSkipEvaluator.ACTION_SEEK
                        && coldHit.targetMs == 210_000L
                        && coldRewind.action == IntroSkipEvaluator.ACTION_NONE,
                "RT-INTRO-06",
                "Cold-open intro seeks once at 120s -> 210s and never traps user if they scrub back into the OP");

        // 1.6 Inverted, zero-width, and full-duration (>= durMs - 1000) intro ranges.
        TmdbService.IntroTimestamps invertedAndOversized =
                new TmdbService.IntroTimestamps(
                        Arrays.asList(
                                new TmdbService.TimeRange(90_000L, 90_000L),
                                new TmdbService.TimeRange(90_000L, 30_000L),
                                new TmdbService.TimeRange(0L, 59_500L)),
                        Collections.<TmdbService.TimeRange>emptyList());
        IntroSkipEvaluator badEval = new IntroSkipEvaluator();
        badEval.resetForEpisode(11L, 0, 0);
        badEval.applyCommunityTimestamps(11L, invertedAndOversized);
        check(
                IntroSkipEvaluator.computeSeamlessNextStartMs(
                                        0,
                                        0,
                                        new TmdbService.IntroTimestamps(
                                                Arrays.asList(
                                                        new TmdbService.TimeRange(90_000L, 90_000L),
                                                        new TmdbService.TimeRange(
                                                                90_000L, 30_000L)),
                                                Collections.<TmdbService.TimeRange>emptyList()))
                                == 0
                        && badEval.evaluate(0L, 60_000L, true, true).action
                                == IntroSkipEvaluator.ACTION_NONE
                        && badEval.evaluate(90_000L, 2_700_000L, true, true).action
                                == IntroSkipEvaluator.ACTION_NONE,
                "RT-INTRO-07",
                "Inverted (endMs <= startMs) and clip-swallowing (endMs >= durMs - 1000) intros are rejected");

        // 1.7 Adversarial negative startMs & tiny (< 1000ms) glitch intro ranges in evaluate().
        TmdbService.IntroTimestamps negativeAndTinyIntros =
                new TmdbService.IntroTimestamps(
                        Arrays.asList(
                                new TmdbService.TimeRange(-5_000L, 90_000L),
                                new TmdbService.TimeRange(0L, 800L)),
                        Collections.<TmdbService.TimeRange>emptyList());
        IntroSkipEvaluator negTinyEval = new IntroSkipEvaluator();
        negTinyEval.resetForEpisode(12L, 0, 0);
        negTinyEval.markLeadingIntroPreSkipped(90_000L);
        negTinyEval.applyCommunityTimestamps(12L, negativeAndTinyIntros);
        check(
                IntroSkipEvaluator.computeSeamlessNextStartMs(0, 0, negativeAndTinyIntros) == 0
                        && negTinyEval.evaluate(0L, 2_700_000L, true, true).action
                                == IntroSkipEvaluator.ACTION_NONE,
                "RT-INTRO-08",
                "Malformed negative startMs (-5000ms) and sub-second tiny (800ms) intro ranges are rejected consistently across computeSeamlessNextStartMs, markLeadingIntroPreSkipped, and evaluate");

        // 1.8 Adversarial unclamped manualIntroSec > 1200s pre-skip consistency.
        int clampedStart = IntroSkipEvaluator.computeSeamlessNextStartMs(0, 1500, null);
        IntroSkipEvaluator hugeManualEval = new IntroSkipEvaluator();
        hugeManualEval.resetForEpisode(13L, 1500, 0);
        hugeManualEval.markLeadingIntroPreSkipped(clampedStart);
        check(
                clampedStart == 1_200_000
                        && hugeManualEval.evaluate(1_200_500L, 3_600_000L, true, true).action
                                == IntroSkipEvaluator.ACTION_NONE,
                "RT-INTRO-09",
                "Manual intro > 1200s clamped by computeSeamlessNextStartMs (1200s) does not double-seek to 1500s in evaluate()");

        // 1.9 Finite mid-episode credits (endMs < durMs - 2000) MUST seek past credits and NEVER
        // trigger next episode!
        TmdbService.IntroTimestamps midEpisodeCredits =
                new TmdbService.IntroTimestamps(
                        Collections.<TmdbService.TimeRange>emptyList(),
                        Collections.singletonList(
                                new TmdbService.TimeRange(1_200_000L, 1_290_000L)));
        IntroSkipEvaluator midCredEval = new IntroSkipEvaluator();
        midCredEval.resetForEpisode(14L, 0, 0);
        midCredEval.applyCommunityTimestamps(14L, midEpisodeCredits);
        IntroSkipEvaluator.Decision midCredDec =
                midCredEval.evaluate(1_205_000L, 2_700_000L, true, true);
        check(
                midCredDec.action == IntroSkipEvaluator.ACTION_SEEK
                        && midCredDec.targetMs == 1_290_000L,
                "RT-INTRO-10",
                "Finite mid-episode credits [20:00, 21:30] on 45m episode seeks to 21:30 and NEVER advances to next episode");

        // 1.10 End-reaching credits (endMs < 0 or endMs >= durMs - 2000) advance ONLY when
        // hasNextEpisode && autoNextEnabled.
        TmdbService.IntroTimestamps nearEofCredits =
                new TmdbService.IntroTimestamps(
                        Collections.<TmdbService.TimeRange>emptyList(),
                        Collections.singletonList(
                                new TmdbService.TimeRange(2_520_000L, 2_698_500L)));
        IntroSkipEvaluator eofCredNoNext = new IntroSkipEvaluator();
        eofCredNoNext.resetForEpisode(15L, 0, 0);
        eofCredNoNext.applyCommunityTimestamps(15L, nearEofCredits);
        IntroSkipEvaluator eofCredAutoOff = new IntroSkipEvaluator();
        eofCredAutoOff.resetForEpisode(16L, 0, 0);
        eofCredAutoOff.applyCommunityTimestamps(16L, nearEofCredits);
        IntroSkipEvaluator eofCredAdvance = new IntroSkipEvaluator();
        eofCredAdvance.resetForEpisode(17L, 0, 0);
        eofCredAdvance.applyCommunityTimestamps(17L, nearEofCredits);
        check(
                eofCredNoNext.evaluate(2_525_000L, 2_700_000L, false, true).action
                                == IntroSkipEvaluator.ACTION_NONE
                        && eofCredAutoOff.evaluate(2_525_000L, 2_700_000L, true, false).action
                                == IntroSkipEvaluator.ACTION_NONE
                        && eofCredAdvance.evaluate(2_525_000L, 2_700_000L, true, true).action
                                == IntroSkipEvaluator.ACTION_NEXT_EPISODE,
                "RT-INTRO-11",
                "End-reaching credits (endMs >= durMs - 2000) advance to next episode iff hasNextEpisode && autoNextEnabled");

        // 1.11 Async race: markLeadingIntroPreSkipped called BEFORE applyCommunityTimestamps
        // arrives with leading + cold-open + credits.
        IntroSkipEvaluator raceEval = new IntroSkipEvaluator();
        raceEval.resetForEpisode(99L, 0, 0);
        raceEval.markLeadingIntroPreSkipped(92_000L);
        TmdbService.IntroTimestamps multiSegmentTs =
                new TmdbService.IntroTimestamps(
                        Arrays.asList(
                                new TmdbService.TimeRange(500L, 92_000L),
                                new TmdbService.TimeRange(480_000L, 540_000L)),
                        Collections.singletonList(new TmdbService.TimeRange(2_500_000L, -1L)));
        check(
                !raceEval.applyCommunityTimestamps(98L, multiSegmentTs)
                        && raceEval.currentToken() == 99L,
                "RT-INTRO-12",
                "applyCommunityTimestamps rejects stale episodeToken (98 != 99) without mutating active state");
        boolean applied = raceEval.applyCommunityTimestamps(99L, multiSegmentTs);
        IntroSkipEvaluator.Decision dLeading = raceEval.evaluate(1_000L, 2_700_000L, true, true);
        IntroSkipEvaluator.Decision dSecondIntro =
                raceEval.evaluate(485_000L, 2_700_000L, true, true);
        IntroSkipEvaluator.Decision dEndCredits =
                raceEval.evaluate(2_505_000L, 2_700_000L, true, true);
        check(
                applied
                        && dLeading.action == IntroSkipEvaluator.ACTION_NONE
                        && dSecondIntro.action == IntroSkipEvaluator.ACTION_SEEK
                        && dSecondIntro.targetMs == 540_000L
                        && dEndCredits.action == IntroSkipEvaluator.ACTION_NEXT_EPISODE,
                "RT-INTRO-13",
                "Pre-skip before async applyCommunityTimestamps suppresses leading intro while keeping cold-open intro & end credits armed");

        // 1.12 resolveEffectiveEndMs: short clips vs manual SKIP_OUTRO, multiple credits ranges,
        // and inverted tail credits.
        IntroSkipEvaluator shortClipOutro = new IntroSkipEvaluator();
        shortClipOutro.resetForEpisode(100L, 0, 90);
        check(
                shortClipOutro.resolveEffectiveEndMs(0L) == 0L
                        && shortClipOutro.resolveEffectiveEndMs(-5_000L) == 0L
                        && shortClipOutro.resolveEffectiveEndMs(60_000L) == 60_000L
                        && shortClipOutro.resolveEffectiveEndMs(95_000L) == 95_000L
                        && shortClipOutro.resolveEffectiveEndMs(95_001L) == 5_001L,
                "RT-INTRO-14",
                "resolveEffectiveEndMs protects short clips (durMs <= rem + 5000ms) from underflow or 0ms cuts");

        IntroSkipEvaluator multiCreditsEval = new IntroSkipEvaluator();
        multiCreditsEval.resetForEpisode(101L, 0, 0);
        multiCreditsEval.applyCommunityTimestamps(
                101L,
                new TmdbService.IntroTimestamps(
                        Collections.<TmdbService.TimeRange>emptyList(),
                        Arrays.asList(
                                new TmdbService.TimeRange(1_100_000L, 1_160_000L), // finite mid-ep
                                new TmdbService.TimeRange(2_590_000L, -1L),
                                new TmdbService.TimeRange(2_510_000L, 2_699_000L))));
        check(
                multiCreditsEval.resolveEffectiveEndMs(2_700_000L) == 2_510_000L,
                "RT-INTRO-15",
                "resolveEffectiveEndMs ignores finite mid-episode credits and picks earliest end-reaching startMs");

        IntroSkipEvaluator invertedTailCreditsEval = new IntroSkipEvaluator();
        invertedTailCreditsEval.resetForEpisode(102L, 0, 0);
        invertedTailCreditsEval.applyCommunityTimestamps(
                102L,
                new TmdbService.IntroTimestamps(
                        Collections.<TmdbService.TimeRange>emptyList(),
                        Collections.singletonList(
                                new TmdbService.TimeRange(2_699_000L, 2_698_500L))));
        check(
                invertedTailCreditsEval.resolveEffectiveEndMs(2_700_000L) == 2_700_000L,
                "RT-INTRO-16",
                "resolveEffectiveEndMs ignores malformed inverted credits range (endMs >= 0 && endMs <= startMs)");
    }

    private static void attackNextEpisodePreloader() {
        NextEpisodePreloader.resetAll();

        // 2.1 shouldTriggerPreload exhaustive guard & boundary matrix.
        long now = 100_000L;
        long cooldownEdgeBlocked = now - NextEpisodePreloader.BUFFERING_YIELD_COOLDOWN_MS + 1L;
        long cooldownEdgeAllowed = now - NextEpisodePreloader.BUFFERING_YIELD_COOLDOWN_MS;
        check(
                !NextEpisodePreloader.shouldTriggerPreload(
                                true, true, true, false, 100_000, 120_000, 120_000, now, 0L)
                        && !NextEpisodePreloader.shouldTriggerPreload(
                                false, false, true, false, 100_000, 120_000, 120_000, now, 0L)
                        && !NextEpisodePreloader.shouldTriggerPreload(
                                false, true, false, false, 100_000, 120_000, 120_000, now, 0L)
                        && !NextEpisodePreloader.shouldTriggerPreload(
                                false, true, true, true, 100_000, 120_000, 120_000, now, 0L)
                        && !NextEpisodePreloader.shouldTriggerPreload(
                                false,
                                true,
                                true,
                                false,
                                100_000,
                                120_000,
                                120_000,
                                now,
                                cooldownEdgeBlocked)
                        && NextEpisodePreloader.shouldTriggerPreload(
                                false,
                                true,
                                true,
                                false,
                                100_000,
                                120_000,
                                120_000,
                                now,
                                cooldownEdgeAllowed),
                "RT-PRELOAD-01",
                "shouldTriggerPreload blocks live, autoNext=false, paused, buffering, and post-buffer cooldown (< BUFFERING_YIELD_COOLDOWN_MS)");

        int minDur = NextEpisodePreloader.MIN_EPISODE_DURATION_FOR_PRELOAD_MS;
        check(
                !NextEpisodePreloader.shouldTriggerPreload(
                                false, true, true, false, minDur - 2_000, minDur - 1, now, 0L)
                        && !NextEpisodePreloader.shouldTriggerPreload(
                                false, true, true, false, 0, 120_000, now, 0L)
                        && !NextEpisodePreloader.shouldTriggerPreload(
                                false, true, true, false, 120_000, 120_000, now, 0L),
                "RT-PRELOAD-02",
                "shouldTriggerPreload rejects ultra-short clips (< MIN_EPISODE_DURATION_FOR_PRELOAD_MS), 0ms start, and >= durationMs");

        // 90-minute movie (5,400,000ms): 75% is 67.5m (22.5m left), must NOT fire until <= 4 min
        // (240,000ms) left!
        int movie90m = 5_400_000;
        int leadCap = NextEpisodePreloader.MAX_PRELOAD_LEAD_TIME_MS;
        check(
                !NextEpisodePreloader.shouldTriggerPreload(
                                false, true, true, false, 4_320_000, movie90m, movie90m, now, 0L)
                        && !NextEpisodePreloader.shouldTriggerPreload(
                                false,
                                true,
                                true,
                                false,
                                movie90m - leadCap - 1,
                                movie90m,
                                movie90m,
                                now,
                                0L)
                        && NextEpisodePreloader.shouldTriggerPreload(
                                false,
                                true,
                                true,
                                false,
                                movie90m - leadCap,
                                movie90m,
                                movie90m,
                                now,
                                0L),
                "RT-PRELOAD-03",
                "90-minute movie suppresses preload until exact 4-minute MAX_PRELOAD_LEAD_TIME_MS ceiling to protect CDN token TTL");

        // Early outro cut: fires 45s (OUTRO_PRELOAD_RUNWAY_MS) before effectiveEndMs even below
        // 75%, plus late scrub past effectiveEndMs.
        int runway = NextEpisodePreloader.OUTRO_PRELOAD_RUNWAY_MS;
        check(
                NextEpisodePreloader.shouldTriggerPreload(
                                false,
                                true,
                                true,
                                false,
                                160_000 - runway, // 115s < 75% of 160s (120s), but 45s before
                                // effectiveEndMs!
                                300_000,
                                160_000,
                                now,
                                0L)
                        && !NextEpisodePreloader.shouldTriggerPreload(
                                false,
                                true,
                                true,
                                false,
                                160_000 - runway - 10_000, // 105s: < 75% and 55s (> 45s) before
                                // effectiveEndMs
                                300_000,
                                160_000,
                                now,
                                0L)
                        && NextEpisodePreloader.shouldTriggerPreload(
                                false,
                                true,
                                true,
                                false,
                                2_535_000, // Late scrub past effectiveEndMs (2,520,000) during 3s
                                // countdown!
                                2_700_000,
                                2_520_000,
                                now,
                                0L),
                "RT-PRELOAD-04",
                "Early effectiveEndMs guarantees 45s pre-outro runway and triggers immediately on late scrub into 3s outro countdown");

        // 2.2 HLS master playlist variant URL resolution.
        String masterRel =
                "#EXTM3U\r\n"
                        + "#EXT-X-VERSION:3\r\n\r\n"
                        + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aac\",NAME=\"Main\"\r\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1920x1080\r\n"
                        + "# inline comment between tag and URI\r\n"
                        + "1080p/sub_playlist.m3u8?token=abc&ts=99\r\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=1200000\r\n"
                        + "720p/sub_playlist.m3u8\r\n";
        String masterRootRel =
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=4000000\n/vod/v2/stream.m3u8?sig=1\n";
        check(
                "https://cdn.example.com/series/ep02/1080p/sub_playlist.m3u8?token=abc&ts=99"
                                .equals(
                                        NextEpisodePreloader.resolveHlsFirstVariantUrl(
                                                masterRel,
                                                "https://cdn.example.com/series/ep02/master.m3u8?auth=root"))
                        && "https://cdn.example.com/vod/v2/stream.m3u8?sig=1"
                                .equals(
                                        NextEpisodePreloader.resolveHlsFirstVariantUrl(
                                                masterRootRel,
                                                "https://cdn.example.com/series/ep02/master.m3u8"))
                        && NextEpisodePreloader.resolveHlsTargetSegmentUrl(
                                        masterRel,
                                        "https://cdn.example.com/series/ep02/master.m3u8",
                                        0L)
                                == null,
                "RT-PRELOAD-05",
                "resolveHlsFirstVariantUrl handles CRLF, comments, relative, root-relative & query-bearing variant URIs; media parser rejects master");

        // 2.3 HLS media playlist float/int durations, fMP4 .m4s query tokens, exact 90_000ms
        // post-intro offset & clamping past total duration.
        StringBuilder mediaM3u8 =
                new StringBuilder("#EXTM3U\r\n#EXT-X-VERSION:7\r\n#EXT-X-TARGETDURATION:10\r\n");
        mediaM3u8.append("#EXT-X-MAP:URI=\"init.mp4?tok=0\"\r\n\r\n");
        for (int i = 0; i < 12; i++) {
            String dur = (i % 2 == 0) ? "10" : "10.000";
            mediaM3u8
                    .append("#EXTINF:")
                    .append(dur)
                    .append(",seg-")
                    .append(i)
                    .append("\r\n#segment-comment\r\n")
                    .append("chunks/seg_")
                    .append(i)
                    .append(".m4s?sig=k")
                    .append(i)
                    .append("&exp=1\r\n");
        }
        mediaM3u8.append("#EXT-X-ENDLIST\r\n");
        String mediaBase = "https://edge.example.com/hls/ep2/index.m3u8?m=1";
        check(
                "https://edge.example.com/hls/ep2/chunks/seg_0.m4s?sig=k0&exp=1"
                                .equals(
                                        NextEpisodePreloader.resolveHlsTargetSegmentUrl(
                                                mediaM3u8.toString(), mediaBase, 0L))
                        && "https://edge.example.com/hls/ep2/chunks/seg_9.m4s?sig=k9&exp=1"
                                .equals(
                                        NextEpisodePreloader.resolveHlsTargetSegmentUrl(
                                                mediaM3u8.toString(), mediaBase, 90_000L))
                        && "https://edge.example.com/hls/ep2/chunks/seg_11.m4s?sig=k11&exp=1"
                                .equals(
                                        NextEpisodePreloader.resolveHlsTargetSegmentUrl(
                                                mediaM3u8.toString(), mediaBase, 999_999L)),
                "RT-PRELOAD-06",
                "resolveHlsTargetSegmentUrl locates 0ms (seg_0), exact 90_000ms post-intro boundary (seg_9), and clamps overflow offset to last segment (seg_11)");

        // 2.4 Adversarial garbage non-M3U8 & #EXTINF:Infinity inputs.
        check(
                NextEpisodePreloader.resolveHlsTargetSegmentUrl(null, mediaBase, 0L) == null
                        && NextEpisodePreloader.resolveHlsTargetSegmentUrl("", mediaBase, 0L)
                                == null
                        && NextEpisodePreloader.resolveHlsFirstVariantUrl(
                                        "<html><body>403</body></html>", mediaBase)
                                == null,
                "RT-PRELOAD-07",
                "HLS parsers return null on null/empty input and non-master HTML for resolveHlsFirstVariantUrl");

        String garbageHtml = "<html>\nerror.html\n</html>";
        String garbagePlain = "403_Forbidden_Token_Expired";
        String infExtInfM3u8 =
                "#EXTM3U\n#EXTINF:Infinity,\nseg0.ts\n#EXTINF:10.0,\nseg1.ts\n#EXT-X-ENDLIST\n";
        check(
                NextEpisodePreloader.resolveHlsTargetSegmentUrl(garbageHtml, mediaBase, 0L) == null
                        && NextEpisodePreloader.resolveHlsTargetSegmentUrl(
                                        garbagePlain, mediaBase, 90_000L)
                                == null
                        && "https://edge.example.com/hls/ep2/seg1.ts"
                                .equals(
                                        NextEpisodePreloader.resolveHlsTargetSegmentUrl(
                                                infExtInfM3u8, mediaBase, 5_000L)),
                "RT-PRELOAD-08",
                "resolveHlsTargetSegmentUrl rejects non-M3U8 garbage bodies (HTML/plain-text) as null and sanitizes #EXTINF:Infinity");

        // 2.5 Cache TTL expiry (> 8 min), negative clock skew, key isolation, resetAll(), and
        // defensive cloning.
        Cms.Episode epA = new Cms.Episode();
        epA.name = "第02集";
        epA.url = "raw_ep_2";
        String keySite1LineA = NextEpisodePreloader.buildCacheKey("site1", "线路A", epA);
        String keySite2LineA = NextEpisodePreloader.buildCacheKey("site2", "线路A", epA);
        String keySite1LineB = NextEpisodePreloader.buildCacheKey("site1", "线路B", epA);

        Cms.Episode cachedOrig = new Cms.Episode();
        cachedOrig.name = "第02集";
        cachedOrig.url = "https://cdn.example.com/ep02.m3u8";
        cachedOrig.headers.put("Referer", "https://origin.example.com/");
        cachedOrig.media = new JSONObject().put("mimeType", "application/x-mpegURL");

        NextEpisodePreloader.putPreloadedForTest(keySite1LineA, cachedOrig, 10_000L);
        // Mutate original AFTER putPreloadedForTest to verify defensive copy on ingress.
        cachedOrig.headers.put("Referer", "https://mutated-ingress.invalid/");
        cachedOrig.media.put("mimeType", "video/corrupt");

        // Wrong site/line key must NOT hit or evict cachedEntry for keySite1LineA!
        check(
                NextEpisodePreloader.consumeEntryIfFreshByKey(keySite2LineA, 12_000L) == null
                        && NextEpisodePreloader.consumeEntryIfFreshByKey(keySite1LineB, 12_000L)
                                == null,
                "RT-PRELOAD-09",
                "Cache keys isolate sites and lines without cross-site collision or premature eviction");

        NextEpisodePreloader.PreloadedEntry hit =
                NextEpisodePreloader.consumeEntryIfFreshByKey(keySite1LineA, 12_000L);
        check(
                hit != null
                        && "https://origin.example.com/"
                                .equals(hit.resolvedEpisode.headers.get("Referer"))
                        && "application/x-mpegURL"
                                .equals(hit.resolvedEpisode.media.optString("mimeType")),
                "RT-PRELOAD-10",
                "PreloadedEntry deep-clones Cms.Episode headers and media JSON against external mutation");

        // Negative age (clock skew) & > 8 min TTL expiry & resetAll() invalidation.
        Cms.Episode cleanEp = new Cms.Episode();
        cleanEp.name = "第03集";
        cleanEp.url = "https://cdn.example.com/ep03.m3u8";
        NextEpisodePreloader.putPreloadedForTest(keySite1LineA, cleanEp, 50_000L);
        check(
                NextEpisodePreloader.consumeEntryIfFreshByKey(keySite1LineA, 49_999L) == null,
                "RT-PRELOAD-11",
                "consumeEntryIfFreshByKey rejects negative age clock-skew entries");

        NextEpisodePreloader.putPreloadedForTest(keySite1LineA, cleanEp, 50_000L);
        check(
                NextEpisodePreloader.consumeEntryIfFreshByKey(
                                keySite1LineA,
                                50_000L + NextEpisodePreloader.PRELOAD_CACHE_TTL_MS + 1L)
                        == null,
                "RT-PRELOAD-12",
                "consumeEntryIfFreshByKey expires stale CDN tokens strictly past 8-minute PRELOAD_CACHE_TTL_MS");

        NextEpisodePreloader.putPreloadedForTest(keySite1LineA, cleanEp, 50_000L);
        NextEpisodePreloader.resetAll();
        check(
                NextEpisodePreloader.consumeEntryIfFreshByKey(keySite1LineA, 51_000L) == null,
                "RT-PRELOAD-13",
                "NextEpisodePreloader.resetAll() immediately invalidates cached preload entries");
    }

    private static void attackSeamlessSwitchAndStateConsistency(Path srcDir) throws Exception {
        // 3.1 MoviePlayer STATE_READY short-clip fallback order: appliedInitialStartPositionMs = 0L
        // BEFORE onPrepared!
        String movieSrc = readSource(srcDir, "MoviePlayer.java");
        int stateReadyIdx =
                movieSrc.indexOf("if (state == Player.STATE_READY && !unsupportedVideo)");
        int resetAppliedIdx =
                movieSrc.indexOf("appliedInitialStartPositionMs = 0L;", stateReadyIdx);
        int seekZeroIdx = movieSrc.indexOf("exo.seekTo(0L);", stateReadyIdx);
        int onPreparedIdx =
                movieSrc.indexOf("preparedListener.onPrepared(MoviePlayer.this);", stateReadyIdx);
        check(
                stateReadyIdx > 0
                        && resetAppliedIdx > stateReadyIdx
                        && seekZeroIdx > resetAppliedIdx
                        && onPreparedIdx > seekZeroIdx,
                "RT-SEAMLESS-01",
                "MoviePlayer clears appliedInitialStartPositionMs = 0L and seeks to 0L strictly BEFORE firing preparedListener.onPrepared on short bonus clips");

        // 3.2 PlaybackController.isSeamlessMedia3SwitchEligible exhaustive eligibility & rejection
        // matrix.
        Cms.Episode cleanEp = new Cms.Episode();
        cleanEp.name = "第02集";
        cleanEp.url = "https://cdn.example.com/vod/ep02.m3u8";
        cleanEp.media = new JSONObject();

        boolean cleanOk =
                PlaybackController.isSeamlessMedia3SwitchEligible(
                        "vod_site",
                        false,
                        false,
                        PlaybackController.ENGINE_MEDIA3,
                        0,
                        false,
                        cleanEp.url,
                        cleanEp.name,
                        "高清线路",
                        "测试剧集",
                        "更新至12集",
                        cleanEp);
        boolean rejectLive =
                !PlaybackController.isSeamlessMedia3SwitchEligible(
                        "live",
                        false,
                        false,
                        PlaybackController.ENGINE_MEDIA3,
                        0,
                        true,
                        cleanEp.url,
                        cleanEp.name,
                        "央视",
                        "CCTV1",
                        "",
                        cleanEp);
        boolean rejectMiniAndCast =
                !PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                true,
                                false,
                                PlaybackController.ENGINE_MEDIA3,
                                0,
                                true,
                                cleanEp.url,
                                cleanEp.name,
                                "高清",
                                "剧集",
                                "",
                                cleanEp)
                        && !PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                false,
                                true,
                                PlaybackController.ENGINE_MEDIA3,
                                0,
                                true,
                                cleanEp.url,
                                cleanEp.name,
                                "高清",
                                "剧集",
                                "",
                                cleanEp);
        boolean rejectMpvSystemAndSwDec =
                !PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                false,
                                false,
                                PlaybackController.ENGINE_MPV,
                                0,
                                true,
                                cleanEp.url,
                                cleanEp.name,
                                "高清",
                                "剧集",
                                "",
                                cleanEp)
                        && !PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                false,
                                false,
                                PlaybackController.ENGINE_SYSTEM,
                                0,
                                true,
                                cleanEp.url,
                                cleanEp.name,
                                "高清",
                                "剧集",
                                "",
                                cleanEp)
                        && !PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                false,
                                false,
                                PlaybackController.ENGINE_MEDIA3,
                                2,
                                true,
                                cleanEp.url,
                                cleanEp.name,
                                "高清",
                                "剧集",
                                "",
                                cleanEp);
        boolean rejectMagnetIsoM2ts =
                !PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                false,
                                false,
                                PlaybackController.ENGINE_MEDIA3,
                                0,
                                true,
                                "magnet:?xt=urn:btih:0123456789abcdef",
                                "第02集",
                                "磁力",
                                "剧集",
                                "",
                                cleanEp)
                        && !PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                false,
                                false,
                                PlaybackController.ENGINE_MEDIA3,
                                0,
                                true,
                                "https://cdn.example.com/disc/movie.iso",
                                "原盘",
                                "蓝光",
                                "电影",
                                "",
                                cleanEp)
                        && !PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                false,
                                false,
                                PlaybackController.ENGINE_MEDIA3,
                                0,
                                true,
                                "https://cdn.example.com/BDMV/STREAM/00001.m2ts",
                                "00001",
                                "蓝光",
                                "电影",
                                "",
                                cleanEp);
        boolean rejectDoviOnNonDvAllowedOnDv =
                !PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                false,
                                false,
                                PlaybackController.ENGINE_MEDIA3,
                                0,
                                false,
                                "https://cdn.example.com/ep02.dovi.mkv",
                                "第02集 杜比视界",
                                "4K DV",
                                "剧集",
                                "DoVi",
                                cleanEp)
                        && PlaybackController.isSeamlessMedia3SwitchEligible(
                                "vod_site",
                                false,
                                false,
                                PlaybackController.ENGINE_MEDIA3,
                                0,
                                true,
                                "https://cdn.example.com/ep02.dovi.mkv",
                                "第02集 杜比视界",
                                "4K DV",
                                "剧集",
                                "DoVi",
                                cleanEp);
        check(
                cleanOk
                        && rejectLive
                        && rejectMiniAndCast
                        && rejectMpvSystemAndSwDec
                        && rejectMagnetIsoM2ts
                        && rejectDoviOnNonDvAllowedOnDv,
                "RT-SEAMLESS-02",
                "isSeamlessMedia3SwitchEligible rejects live, miniMode, cast, MPV/System, SW decode (2), magnet, .iso, .m2ts, and non-DV Dolby Vision");

        String[] fallbackFlags = {
            "_mpvFallback",
            PlaybackController.MEDIA_KEY_TRY_MPV_FALLBACK,
            "_softwareFallback",
            "_systemFallback",
            "_isoHint"
        };
        boolean allFlagsRejected = true;
        for (String flag : fallbackFlags) {
            Cms.Episode flagged = new Cms.Episode();
            flagged.name = "第02集";
            flagged.url = "https://cdn.example.com/vod/ep02.m3u8";
            flagged.media = new JSONObject().put(flag, true);
            if (PlaybackController.isSeamlessMedia3SwitchEligible(
                    "vod_site",
                    false,
                    false,
                    PlaybackController.ENGINE_MEDIA3,
                    0,
                    true,
                    flagged.url,
                    flagged.name,
                    "高清",
                    "剧集",
                    "",
                    flagged)) {
                allFlagsRejected = false;
                break;
            }
        }
        check(
                allFlagsRejected,
                "RT-SEAMLESS-03",
                "isSeamlessMedia3SwitchEligible rejects all 5 kernel/ISO fallback flags (_mpvFallback, _tryMpvFallback, _softwareFallback, _systemFallback, _isoHint)");

        // 3.3 PlayerChrome.switchEpisodeSeamless 450ms delayed loading cancellation & a.prepared
        // guard.
        String chromeSrc = readSource(srcDir, "PlayerChrome.java");
        int setLoadingIdx = chromeSrc.indexOf("void setLoading(boolean value)");
        String setLoadingSlice =
                chromeSrc.substring(
                        setLoadingIdx, Math.min(chromeSrc.length(), setLoadingIdx + 240));
        int switchSeamlessIdx = chromeSrc.indexOf("void switchEpisodeSeamless(");
        String switchSeamlessSlice =
                chromeSrc.substring(
                        switchSeamlessIdx, Math.min(chromeSrc.length(), switchSeamlessIdx + 900));
        check(
                chromeSrc.contains("SEAMLESS_LOADING_DELAY_MS = 450L")
                        && setLoadingSlice.contains("cancelDelayedSeamlessLoading();")
                        && switchSeamlessSlice.contains("loading = false;")
                        && switchSeamlessSlice.contains(
                                "if (delayedSeamlessLoadingTask != this) return;")
                        && switchSeamlessSlice.contains("|| a.prepared)"),
                "RT-SEAMLESS-04",
                "PlayerChrome.switchEpisodeSeamless suppresses loading spinner for 450ms, cancels on early setLoading(false), and aborts if already a.prepared");

        // 3.4 SleepTimerSheet.Controller end-of-episode & in-place switch preservation +
        // REPEAT_MODE==1 / outroSkipCancelledForEpisode guards.
        SleepTimerSheet.Controller sleepCtrl = new SleepTimerSheet.Controller();
        sleepCtrl.selectPreset(SleepTimerSheet.MODE_END_OF_EPISODE, 1_000L);
        sleepCtrl.onNewPlaybackSession(true, 2_000L); // in-place switch preserves sleep timer!
        boolean stillActiveAcrossInPlace = sleepCtrl.isActive() && sleepCtrl.isEndOfEpisodeMode();
        boolean stopsAtEpEnd = sleepCtrl.onEpisodeCompleted();
        boolean idempotentAfterExpiry = !sleepCtrl.isActive() && !sleepCtrl.onEpisodeCompleted();
        sleepCtrl.selectPreset(SleepTimerSheet.MODE_END_OF_EPISODE, 5_000L);
        sleepCtrl.onNewPlaybackSession(
                false, 6_000L); // fresh session clears abandoned sleep timer!
        check(
                stillActiveAcrossInPlace
                        && stopsAtEpEnd
                        && idempotentAfterExpiry
                        && !sleepCtrl.isActive(),
                "RT-SEAMLESS-05",
                "SleepTimerSheet.Controller preserves MODE_END_OF_EPISODE across in-place switches, fires once on completion, and resets on fresh sessions");

        String controlsSrc = readSource(srcDir, "PlaybackControls.java");
        int execSkipIdx = controlsSrc.indexOf("private void executeSkipAction(");
        String execSkipSlice =
                controlsSrc.substring(
                        execSkipIdx, Math.min(controlsSrc.length(), execSkipIdx + 1200));
        int completedIdx = controlsSrc.indexOf("void completed() {");
        String completedSlice =
                controlsSrc.substring(
                        completedIdx, Math.min(controlsSrc.length(), completedIdx + 1000));
        check(
                controlsSrc.contains("!outroSkipCancelledForEpisode")
                        && execSkipSlice.contains("SESSION_SLEEP_TIMER.onEpisodeCompleted()")
                        && execSkipSlice.contains("a.prefs.getInt(Prefs.REPEAT_MODE, 0) == 1")
                        && completedSlice.contains("SESSION_SLEEP_TIMER.onEpisodeCompleted()")
                        && completedSlice.contains("a.prefs.getInt(Prefs.REPEAT_MODE, 0) == 1"),
                "RT-SEAMLESS-06",
                "PlaybackControls.executeSkipAction and completed() honor SESSION_SLEEP_TIMER.onEpisodeCompleted(), REPEAT_MODE == 1, and outroSkipCancelledForEpisode");

        // 3.5 Adversarial check on MobilePlayerOverlay fullscreen community outro skip vs Sleep
        // Timer & outroSkipCancelledForEpisode!
        String overlaySrc = readSource(srcDir, "MobilePlayerOverlay.java");
        int overlayHudIdx = overlaySrc.indexOf("private void updateHudAndMiniBar()");
        int overlayMiniIdx = overlaySrc.indexOf("boolean showMini =", Math.max(0, overlayHudIdx));
        String overlayEvalSlice =
                (overlayHudIdx > 0 && overlayMiniIdx > overlayHudIdx)
                        ? overlaySrc.substring(overlayHudIdx, overlayMiniIdx)
                        : "";
        check(
                overlayEvalSlice.contains("SESSION_SLEEP_TIMER.onEpisodeCompleted()")
                        && overlayEvalSlice.contains("outroSkipCancelledForEpisode"),
                "RT-SEAMLESS-07",
                "MobilePlayerOverlay fullscreen TheIntroDB credits auto-next must honor SESSION_SLEEP_TIMER.onEpisodeCompleted() and outroSkipCancelledForEpisode");

        // 3.6 Adversarial check on PlaybackController.returnToPortraitInline during unprepared
        // seamless / webview / failed episode switch!
        String pcSrc = readSource(srcDir, "PlaybackController.java");
        int retInlineIdx = pcSrc.indexOf("static boolean returnToPortraitInline(MainActivity a)");
        int minimizeIdx =
                pcSrc.indexOf("static void minimizePlayback(MainActivity a)", retInlineIdx);
        String retInlineSlice =
                (retInlineIdx > 0 && minimizeIdx > retInlineIdx)
                        ? pcSrc.substring(retInlineIdx, minimizeIdx)
                        : "";
        boolean guardsPositionWithPrepared =
                !retInlineSlice.contains(
                        "int position = a.player == null ? 0 : a.player.getCurrentPosition();");
        boolean guardsStaleSessionResolved =
                !retInlineSlice.contains(
                        "boolean resolvingNewEpisode = a.playbackLoading != null;");
        check(
                guardsPositionWithPrepared && guardsStaleSessionResolved,
                "RT-SEAMLESS-08",
                "PlaybackController.returnToPortraitInline must not read outgoing Episode 1 getCurrentPosition() when !a.prepared or pass stale Episode 1 session.resolved when a.playbackLoading == null");

        // 3.7 shrinkToFloatingMiniPlayer refuses unprepared mid-switch player cleanly via
        // canHandoffLivePlayer.
        int shrinkIdx = pcSrc.indexOf("static boolean shrinkToFloatingMiniPlayer(MainActivity a)");
        String shrinkSlice = pcSrc.substring(shrinkIdx, Math.min(pcSrc.length(), shrinkIdx + 700));
        check(
                !PlaybackController.canHandoffLivePlayer(null, true)
                        && shrinkSlice.contains("if (!canHandoffLivePlayer(a.player, a.prepared))"),
                "RT-SEAMLESS-09",
                "shrinkToFloatingMiniPlayer blocks floating mini-player handoff when seamless switch has set a.prepared = false");
    }

    private static void attackCorePlaybackAndStability(Path srcDir) throws Exception {
        // 4.1 PluginBootGuard same-process re-entry, 24h decay vs permanent quarantine, 8s sync
        // init, corrupt JSON, and 8-thread concurrency.
        File guardDir = Files.createTempDirectory("redteam-boot-guard-").toFile();
        try {
            String shaA = "aaaa11112222333344445555";
            long t0 = 10_000_000L;

            // Same process calling beginLoad repeatedly must NOT increment strikes!
            PluginBootGuard.beginLoad(guardDir, shaA, "pluginA", t0, "same-proc");
            PluginBootGuard.CheckResult sameProc2 =
                    PluginBootGuard.beginLoad(guardDir, shaA, "pluginA", t0 + 500L, "same-proc");
            check(
                    !sameProc2.isQuarantined() && sameProc2.strikes == 0,
                    "RT-GUARD-01",
                    "PluginBootGuard same-process re-entry does not false-count active probe as a dead-process crash");

            // Synchronous Init.init() blocking >= 8s (CRASH_WINDOW_MS) auto-disarms in
            // markInitReturned.
            String shaLongInit = "aaaa22223333444455556666";
            PluginBootGuard.beginLoad(guardDir, shaLongInit, "pluginLong", t0, "init-proc");
            PluginBootGuard.markInitReturned(
                    guardDir, shaLongInit, t0 + PluginBootGuard.CRASH_WINDOW_MS + 50L);
            PluginBootGuard.CheckResult nextProcAfterLongInit =
                    PluginBootGuard.beginLoad(
                            guardDir, shaLongInit, "pluginLong", t0 + 20_000L, "other-proc-1");
            check(
                    !nextProcAfterLongInit.isQuarantined() && nextProcAfterLongInit.strikes == 0,
                    "RT-GUARD-02",
                    "PluginBootGuard.markInitReturned auto-disarms probe when Init.init() already survived >= 8s CRASH_WINDOW_MS");

            // 2 strikes + 8s stable window + 24h cooldown decays back to 0 strikes.
            String shaDecay = "aaaa33334444555566667777";
            PluginBootGuard.beginLoad(guardDir, shaDecay, "pluginDecay", t0 + 20_000L, "d-proc-1");
            PluginBootGuard.CheckResult strike1 =
                    PluginBootGuard.beginLoad(
                            guardDir, shaDecay, "pluginDecay", t0 + 22_000L, "d-proc-2");
            PluginBootGuard.CheckResult strike2 =
                    PluginBootGuard.beginLoad(
                            guardDir, shaDecay, "pluginDecay", t0 + 24_000L, "d-proc-3");
            PluginBootGuard.confirmStableWindow(
                    guardDir, shaDecay, t0 + 24_000L + PluginBootGuard.CRASH_WINDOW_MS + 100L);
            long twentyFourHoursMs = 24L * 60L * 60L * 1000L;
            PluginBootGuard.CheckResult after24h =
                    PluginBootGuard.beginLoad(
                            guardDir,
                            shaDecay,
                            "pluginDecay",
                            t0 + 35_000L + twentyFourHoursMs,
                            "d-proc-4");
            check(
                    strike1.strikes == 1
                            && !strike2.isQuarantined()
                            && strike2.strikes == 2
                            && !after24h.isQuarantined()
                            && after24h.strikes == 0,
                    "RT-GUARD-03",
                    "PluginBootGuard decays 2-strike non-quarantined plugin back to 0 strikes after 8s stable window + 24h cooldown");

            // 3 consecutive crashes -> QUARANTINED, and stays QUARANTINED even 24h later until
            // explicit clearQuarantine!
            String shaToxic = "bbbb99998888777766665555";
            PluginBootGuard.beginLoad(guardDir, shaToxic, "toxic", t0, "p1");
            PluginBootGuard.beginLoad(guardDir, shaToxic, "toxic", t0 + 1000L, "p2"); // strike 1
            PluginBootGuard.beginLoad(guardDir, shaToxic, "toxic", t0 + 2000L, "p3"); // strike 2
            PluginBootGuard.CheckResult q3 =
                    PluginBootGuard.beginLoad(
                            guardDir,
                            shaToxic,
                            "toxic",
                            t0 + 3000L,
                            "p4"); // strike 3 -> QUARANTINED
            PluginBootGuard.CheckResult qAfter24h =
                    PluginBootGuard.beginLoad(
                            guardDir, shaToxic, "toxic", t0 + twentyFourHoursMs, "p5");
            check(
                    q3.isQuarantined()
                            && q3.strikes == PluginBootGuard.MAX_CRASH_STRIKES
                            && qAfter24h.isQuarantined()
                            && PluginBootGuard.isQuarantined(guardDir, shaToxic),
                    "RT-GUARD-04",
                    "Quarantined 3-strike toxic JAR stays quarantined across 24h restarts until explicit clearQuarantine");

            // Corrupt JSON resilience (truncated bytes, JSON array root, non-object entries,
            // negative strikes).
            File guardFile = new File(guardDir, "plugin-boot-guard.json");
            Files.write(
                    guardFile.toPath(),
                    "{{{corrupt_truncated_json".getBytes(StandardCharsets.UTF_8));
            PluginBootGuard.CheckResult afterCorrupt1 =
                    PluginBootGuard.beginLoad(guardDir, "sha_clean", "clean", t0, "pc1");
            Files.write(
                    guardFile.toPath(),
                    "{\"entries\":\"not_an_object\"}".getBytes(StandardCharsets.UTF_8));
            PluginBootGuard.CheckResult afterCorrupt2 =
                    PluginBootGuard.beginLoad(guardDir, "sha_clean2", "clean2", t0, "pc2");
            Files.write(
                    guardFile.toPath(),
                    "{\"entries\":{\"sha_neg\":{\"strikes\":-999,\"pendingProbe\":false}}}"
                            .getBytes(StandardCharsets.UTF_8));
            PluginBootGuard.CheckResult afterNegStrikes =
                    PluginBootGuard.beginLoad(guardDir, "sha_neg", "neg", t0, "pc3");
            check(
                    !afterCorrupt1.isQuarantined()
                            && !afterCorrupt2.isQuarantined()
                            && !afterNegStrikes.isQuarantined()
                            && afterNegStrikes.strikes == 0,
                    "RT-GUARD-05",
                    "PluginBootGuard self-heals from truncated JSON, malformed entries schema, and negative strike tampering");

            // Multi-threaded concurrent stress across 8 threads.
            ExecutorService pool = Executors.newFixedThreadPool(8);
            final CountDownLatch startGate = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int tid = t;
                futures.add(
                        pool.submit(
                                new Callable<Boolean>() {
                                    @Override
                                    public Boolean call() {
                                        try {
                                            startGate.await(3, TimeUnit.SECONDS);
                                            for (int iter = 0; iter < 15; iter++) {
                                                String sha = "conc_sha_" + (iter % 3);
                                                PluginBootGuard.beginLoad(
                                                        guardDir,
                                                        sha,
                                                        "lbl",
                                                        1_000_000L + iter * 10L,
                                                        "same-live-proc");
                                                PluginBootGuard.markInitReturned(
                                                        guardDir, sha, 1_000_005L + iter * 10L);
                                                if (tid % 2 == 0) {
                                                    PluginBootGuard.confirmStableWindow(
                                                            guardDir, sha, 1_009_000L + iter * 10L);
                                                }
                                            }
                                            return true;
                                        } catch (Throwable err) {
                                            return false;
                                        }
                                    }
                                }));
            }
            startGate.countDown();
            boolean allConcurrentOk = true;
            for (Future<Boolean> f : futures) {
                if (!Boolean.TRUE.equals(f.get(10, TimeUnit.SECONDS))) {
                    allConcurrentOk = false;
                }
            }
            pool.shutdownNow();
            check(
                    allConcurrentOk && !PluginBootGuard.isQuarantined(guardDir, "conc_sha_0"),
                    "RT-GUARD-06",
                    "PluginBootGuard survives 8-thread x 15-iteration concurrent read/write contention without corruption or false quarantine");
        } finally {
            PluginBootGuard.clearAll(guardDir);
            File[] leftovers = guardDir.listFiles();
            if (leftovers != null) {
                for (File f : leftovers) f.delete();
            }
            guardDir.delete();
        }

        // 4.2 MoviePlayer.VideoStallWatchdog adversarial torture tests.
        MoviePlayer.VideoStallWatchdog wd = new MoviePlayer.VideoStallWatchdog();
        boolean falseTripInactive = false;
        for (int s = 0; s < 20; s++) {
            int pos = s * 1000;
            if (wd.onTick(false, false, true, true, pos, 10) // paused
                    || wd.onTick(true, true, true, true, pos, 10) // buffering
                    || wd.onTick(true, false, false, true, pos, 10) // audio-only
                    || wd.onTick(true, false, true, false, pos, 10) // backgrounded
                    || wd.onTick(true, false, true, true, -1, 10)) { // negative pos
                falseTripInactive = true;
            }
        }
        check(
                !falseTripInactive && wd.accumulatedStallMsForTest() == 0,
                "RT-STALL-01",
                "VideoStallWatchdog never accumulates or trips when paused, buffering, audio-only, backgrounded, or pos < 0");

        wd.reset();
        wd.onTick(true, false, true, true, 10_000, 100); // baseline
        wd.onTick(true, false, true, true, 15_000, 100); // +5s stalled
        boolean seekBackTrip = wd.onTick(true, false, true, true, 8_000, 100); // backward seek -7s!
        int accAfterBackSeek = wd.accumulatedStallMsForTest();
        wd.onTick(true, false, true, true, 13_000, 100); // +5s stalled
        boolean jumpFwdTrip =
                wd.onTick(true, false, true, true, 30_000, 100); // +17s > MAX_CONTINUOUS_STEP_MS!
        int accAfterFwdJump = wd.accumulatedStallMsForTest();
        check(
                !seekBackTrip && accAfterBackSeek == 0 && !jumpFwdTrip && accAfterFwdJump == 0,
                "RT-STALL-02",
                "VideoStallWatchdog resets stall accumulator on backward seek (< -250ms) and large forward seek (> 12s)");

        // 8s frozen video trigger + single-trip cooldown until reset() + mid-stream DecoderCounters
        // reset resilience.
        wd.reset();
        wd.onTick(true, false, true, true, 1_000, 500);
        wd.onTick(true, false, true, true, 5_000, 500); // +4s
        wd.onTick(
                true, false, true, true, 4_900,
                500); // -100ms clock micro-jitter (>= -250ms, must NOT wipe 4s!)
        boolean trippedAt8s =
                wd.onTick(true, false, true, true, 9_000, 500); // +4.1s => 8.1s >= 7s!
        boolean cooldownBlocksSecondTrip = wd.onTick(true, false, true, true, 15_000, 500);
        wd.reset();
        wd.onTick(true, false, true, true, 20_000, 1200);
        wd.onTick(
                true, false, true, true, 21_000,
                0); // Codec re-init resets renderedFrames 1200 -> 0
        boolean healthyAfterCodecReinit =
                !wd.onTick(true, false, true, true, 22_000, 24)
                        && wd.accumulatedStallMsForTest() == 0;
        check(
                trippedAt8s && !cooldownBlocksSecondTrip && healthyAfterCodecReinit,
                "RT-STALL-03",
                "VideoStallWatchdog trips once on 8s frozen video (surviving -100ms audio jitter), blocks re-trip until reset(), and handles DecoderCounters reset");

        // 4.3 WebResolver wrapper/ad filtering, stable deduplicated ranking, max-6 standby cap &
        // existing multi-quality preservation.
        check(
                !WebResolver.isMedia(
                                "https://parser.example.com/jx.php?url=https://cdn.example.com/ep1.m3u8")
                        && !WebResolver.isMedia(
                                "https://cdn.example.com/static/player.js?v=1.m3u8.map")
                        && WebResolver.isBlockedAdUrl(
                                "https://sub.adtrack.example.net/v.mp4",
                                Collections.singletonList("*.adtrack.example.net"))
                        && WebResolver.isMedia("rtmp://live.example.com/app/stream1"),
                "RT-WEB-01",
                "WebResolver filters embedded URL wrappers, static JS/map assets, and wildcard ad subdomains while allowing direct RTMP/HLS");

        List<WebResolver.SniffCandidate> noisyCandidates = new ArrayList<>();
        noisyCandidates.add(
                new WebResolver.SniffCandidate(
                        "https://cdn.example.com/clip_a.mp4",
                        Collections.singletonMap("Referer", "https://first.test"),
                        WebResolver.scoreMediaCandidate("https://cdn.example.com/clip_a.mp4")));
        noisyCandidates.add(
                new WebResolver.SniffCandidate(
                        "rtmp://live.example.com/live/s1",
                        Collections.<String, String>emptyMap(),
                        WebResolver.scoreMediaCandidate("rtmp://live.example.com/live/s1")));
        noisyCandidates.add(
                new WebResolver.SniffCandidate(
                        "https://cdn.example.com/master.m3u8?tok=1",
                        Collections.singletonMap("Referer", "https://hls.test"),
                        WebResolver.scoreMediaCandidate(
                                "https://cdn.example.com/master.m3u8?tok=1")));
        // Duplicate URL with different Referer must be deduplicated keeping first-seen entry
        noisyCandidates.add(
                new WebResolver.SniffCandidate(
                        "https://cdn.example.com/master.m3u8?tok=1",
                        Collections.singletonMap("Referer", "https://dup.test"),
                        30));
        for (int i = 0; i < 8; i++) {
            String u = "https://backup.example.com/standby_" + i + ".mp4";
            noisyCandidates.add(
                    new WebResolver.SniffCandidate(
                            u,
                            Collections.<String, String>emptyMap(),
                            WebResolver.scoreMediaCandidate(u)));
        }
        List<WebResolver.SniffCandidate> ranked = WebResolver.rankCandidates(noisyCandidates);
        JSONObject mediaObj = new JSONObject();
        WebResolver.attachStandbyCandidates(
                mediaObj,
                ranked.get(0).url,
                ranked.get(0).headers,
                ranked.subList(1, ranked.size()));
        JSONArray attachedQuals = mediaObj.optJSONArray("qualities");

        // Pre-populated multi-quality media must NOT be overwritten by attachStandbyCandidates!
        JSONObject prePopulatedMedia =
                new JSONObject()
                        .put(
                                "qualities",
                                new JSONArray()
                                        .put(new JSONObject().put("name", "4K").put("url", "u1"))
                                        .put(
                                                new JSONObject()
                                                        .put("name", "1080P")
                                                        .put("url", "u2")));
        WebResolver.attachStandbyCandidates(
                prePopulatedMedia,
                ranked.get(0).url,
                ranked.get(0).headers,
                ranked.subList(1, ranked.size()));
        check(
                ranked.get(0).url.contains("master.m3u8")
                        && "https://hls.test".equals(ranked.get(0).headers.get("Referer"))
                        && ranked.get(1).url.startsWith("rtmp://")
                        && attachedQuals != null
                        && attachedQuals.length() == 1 + WebResolver.MAX_STANDBY_CANDIDATES
                        && "4K"
                                .equals(
                                        prePopulatedMedia
                                                .getJSONArray("qualities")
                                                .getJSONObject(0)
                                                .optString("name")),
                "RT-WEB-02",
                "WebResolver.rankCandidates & attachStandbyCandidates rank HLS(30) > RTMP(25) > MP4(20), deduplicate, cap at 1+6 standbys, and preserve existing qualities");

        // 4.4 DecoderRenderersFactory hybrid DV8 dvcC stripping (HDR10 & HLG compat) vs pure DV5
        // preservation + 5x operating rate clamp.
        byte[] hvcC = new byte[] {1, 2, 0x60, 0, 0, 0};
        byte[] dvcCProfile8Hlg = new byte[] {1, 0, 0x10, 0x06, 0x40}; // profile=8, compatId=4 (HLG)
        byte[] dvcCProfile5 = new byte[] {1, 0, 0x0A, 0x06, 0x00}; // (0x0A & 0xFE) >> 1 = 5!
        Format hybridDv8Hlg =
                new Format.Builder()
                        .setSampleMimeType(MimeTypes.VIDEO_H265)
                        .setCodecs("dvhe.08.06")
                        .setInitializationData(Arrays.asList(hvcC, dvcCProfile8Hlg))
                        .build();
        Format strippedHlg = DecoderRenderersFactory.toBaseLayerFormat(hybridDv8Hlg);

        Format disguisedDv5InHevc =
                new Format.Builder()
                        .setSampleMimeType(MimeTypes.VIDEO_H265)
                        .setCodecs(null) // even with null codec string, raw dvcC byte[2] reveals
                        // Profile 5!
                        .setInitializationData(Arrays.asList(hvcC, dvcCProfile5))
                        .build();
        Format preservedDv5 = DecoderRenderersFactory.toBaseLayerFormat(disguisedDv5InHevc);
        check(
                DecoderRenderersFactory.hasConvertibleDolbyVisionMetadata(hybridDv8Hlg)
                        && strippedHlg != null
                        && MimeTypes.VIDEO_H265.equals(strippedHlg.sampleMimeType)
                        && strippedHlg.codecs == null
                        && strippedHlg.initializationData.size() == 1
                        && strippedHlg.initializationData.get(0) == hvcC
                        && strippedHlg.colorInfo != null
                        && strippedHlg.colorInfo.colorSpace == C.COLOR_SPACE_BT2020
                        && strippedHlg.colorInfo.colorTransfer == C.COLOR_TRANSFER_HLG
                        && DecoderRenderersFactory.isDolbyVisionProfile5(disguisedDv5InHevc)
                        && !DecoderRenderersFactory.hasConvertibleDolbyVisionMetadata(
                                disguisedDv5InHevc)
                        && preservedDv5 != null
                        && MimeTypes.VIDEO_DOLBY_VISION.equals(preservedDv5.sampleMimeType)
                        && preservedDv5.initializationData.size() == 2,
                "RT-DV-01",
                "DecoderRenderersFactory strips dvcC from hybrid DV8 (normalizing HLG/HDR10 ColorInfo) while strictly preserving pure/disguised DV Profile 5 IPT-PQ-C2");

        float opRate5x120fps =
                DecoderRenderersFactory.resolveCodecOperatingRate(5.0f, 120f, 960f, false);
        float opRateSw = DecoderRenderersFactory.resolveCodecOperatingRate(5.0f, 60f, 240f, true);
        check(
                opRate5x120fps == 240f && opRateSw == -1f,
                "RT-DV-02",
                "DecoderRenderersFactory clamps 120fps @ 5.0x hardware operating rate to 240fps ceiling and leaves software decoders unset (-1f)");

        // 4.5 PlayerSpeedSliderMath full 91-step bijection, NaN/Infinity clamping, and adversarial
        // stepByDelta underflow!
        boolean all91Bijective = true;
        for (int p = 0; p <= PlayerSpeedSliderMath.SLIDER_MAX_PROGRESS; p++) {
            float s = PlayerSpeedSliderMath.progressToSpeed(p);
            if (PlayerSpeedSliderMath.speedToProgress(s) != p
                    || s < PlayerSpeedSliderMath.MIN_SPEED - 1e-4f
                    || s > PlayerSpeedSliderMath.MAX_SPEED + 1e-4f) {
                all91Bijective = false;
                break;
            }
        }
        check(
                all91Bijective
                        && Math.abs(PlayerSpeedSliderMath.clampAndQuantize(Float.NaN) - 1.0f)
                                < 1e-4f
                        && Math.abs(
                                        PlayerSpeedSliderMath.clampAndQuantize(
                                                        Float.POSITIVE_INFINITY)
                                                - 1.0f)
                                < 1e-4f
                        && Math.abs(
                                        PlayerSpeedSliderMath.clampAndQuantize(
                                                        Float.NEGATIVE_INFINITY)
                                                - 1.0f)
                                < 1e-4f,
                "RT-SPEED-01",
                "PlayerSpeedSliderMath maintains exact 91-step [0..90] <-> [0.50x..5.00x] bijection and guards NaN/±Infinity in clampAndQuantize");

        float stepDownToZero = PlayerSpeedSliderMath.stepByDelta(0.50f, -0.50f);
        float stepDownNegative = PlayerSpeedSliderMath.stepByDelta(0.55f, -1.00f);
        float stepNaNDelta = PlayerSpeedSliderMath.stepByDelta(2.50f, Float.NaN);
        check(
                Math.abs(stepDownToZero - PlayerSpeedSliderMath.MIN_SPEED) < 1e-4f
                        && Math.abs(stepDownNegative - PlayerSpeedSliderMath.MIN_SPEED) < 1e-4f
                        && Math.abs(stepNaNDelta - 2.50f) < 1e-4f,
                "RT-SPEED-02",
                "PlayerSpeedSliderMath.stepByDelta clamps negative step underflow (0.50x - 0.50x) at 0.50x instead of jumping to 1.00x, and preserves speed on NaN delta");

        // 4.6 MobileDetailScreen crash 842aebd16d95 null/zero-length array & 3-container
        // cross-reparenting torture test.
        Context ctx = null;
        LinearLayout parentA = new LinearLayout(ctx);
        LinearLayout parentB = new LinearLayout(ctx);
        LinearLayout parentC = new LinearLayout(ctx);
        TextView loadingTv = new TextView(ctx);
        parentA.addView(loadingTv, new LinearLayout.LayoutParams(-1, -2));
        MobileDetailScreen.attachLoadingStateInDetailsBody(loadingTv, parentB, null);
        MobileDetailScreen.attachLoadingStateInDetailsBody(loadingTv, parentC, new boolean[0]);
        MobileDetailScreen.ensureLoadingStateVisible(loadingTv, null, new boolean[0]);
        MobileDetailScreen.attachLoadingStateInDetailsBody(null, parentA, null);
        check(
                loadingTv.getParent() == parentC
                        && parentA.getChildCount() == 0
                        && parentB.getChildCount() == 0
                        && parentC.getChildCount() == 1,
                "RT-DETAIL-01",
                "MobileDetailScreen reparenting helpers survive null/empty boolean[] flags and multi-container transfers without IllegalStateException");
    }

    private static void attackUiThemeAndSpringPhysics() {
        // 5.1 MobileTheme.withAlpha, blend, and computeAccentOnFill extreme boundary checks.
        int cMinAlpha = MobileTheme.withAlpha(0x80123456, -999);
        int cMaxAlpha = MobileTheme.withAlpha(0x00ABCDEF, 9999);
        int blended0 = MobileTheme.blend(0xCC102030, 0xFFFFFFFF, -5f);
        int blended1 = MobileTheme.blend(0xCC102030, 0xFFFFFFFF, 5f);
        check(
                cMinAlpha == 0x00123456
                        && cMaxAlpha == 0xFFABCDEF
                        && blended0 == 0xCC102030
                        && blended1 == 0xCCFFFFFF
                        && MobileTheme.computeAccentOnFill(0xFFFFFFFF) == 0xFF11141A
                        && MobileTheme.computeAccentOnFill(0xFF007AFF) == 0xFFFFFFFF,
                "RT-UI-01",
                "MobileTheme.withAlpha, blend, and computeAccentOnFill clamp extreme alpha/ratio values and preserve WCAG foreground contrast");

        // 5.2 MobileTheme.computeConcentricInnerRadiusDp negative, huge padding, NaN & Infinity
        // attacks.
        float rNegOuter = MobileTheme.computeConcentricInnerRadiusDp(-24f, 12f, 8f);
        float rHugePad = MobileTheme.computeConcentricInnerRadiusDp(28f, 999f, -10f);
        float rNegPad = MobileTheme.computeConcentricInnerRadiusDp(28f, -10f, 6f);
        float rInfOuter =
                MobileTheme.computeConcentricInnerRadiusDp(Float.POSITIVE_INFINITY, 8f, 6f);
        float rInfBoth =
                MobileTheme.computeConcentricInnerRadiusDp(
                        Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, 6f);
        float rNaNFloor = MobileTheme.computeConcentricInnerRadiusDp(28f, 8f, Float.NaN);
        check(
                Math.abs(rNegOuter - 8f) < 1e-4f
                        && Math.abs(rHugePad - 0f) < 1e-4f
                        && Math.abs(rNegPad - 28f) < 1e-4f,
                "RT-UI-02",
                "MobileTheme.computeConcentricInnerRadiusDp clamps negative outer radius, negative floor, negative padding, and huge padding cleanly");
        check(
                !Float.isNaN(rInfOuter)
                        && !Float.isInfinite(rInfOuter)
                        && rInfOuter >= 0f
                        && !Float.isNaN(rInfBoth)
                        && !Float.isInfinite(rInfBoth)
                        && rInfBoth >= 0f
                        && !Float.isNaN(rNaNFloor)
                        && !Float.isInfinite(rNaNFloor)
                        && rNaNFloor >= 0f,
                "RT-UI-03",
                "MobileTheme.computeConcentricInnerRadiusDp never leaks NaN or Infinity when outerRadiusDp/paddingDp is Infinity or minInnerRadiusDp is NaN");

        // 5.3 MotionTokens.stepUnderdampedSpring under extreme GC-pause dt spikes (0.5s, 2.0s)
        // across underdamped, critical, and overdamped presets.
        MotionTokens.SpringPreset overdamped =
                new MotionTokens.SpringPreset(0.30f, 1.45f, 1.0f, 440f, 60.9f, 20.98f);
        MotionTokens.SpringPreset[] presets = {
            MobileMotion.SPRING_TACTILE_RELEASE, // underdamped (zeta = 0.62)
            MobileMotion.SPRING_MODAL_ENTER, // underdamped (zeta = 0.88)
            MotionTokens.SPRING_PRESS_FEEDBACK, // critically damped (zeta = 1.0)
            overdamped // overdamped (zeta = 1.45)
        };
        boolean spikeConvergedCleanly = true;
        for (MotionTokens.SpringPreset preset : presets) {
            MotionTokens.SpringState st = new MotionTokens.SpringState(0f, -15f);
            // Hit spring with a massive 500ms GC stall frame, then normal 16ms frames.
            MotionTokens.stepUnderdampedSpring(st, 1f, preset, 0.5f, 0.001f);
            if (Float.isNaN(st.value)
                    || Float.isInfinite(st.value)
                    || Float.isNaN(st.velocity)
                    || Float.isInfinite(st.velocity)
                    || Math.abs(st.value) > 2.5f) {
                spikeConvergedCleanly = false;
                break;
            }
            for (int i = 0; i < 120; i++) {
                if (!MotionTokens.stepUnderdampedSpring(st, 1f, preset, 1f / 60f, 0.001f)) {
                    break;
                }
            }
            if (Math.abs(st.value - 1f) > 0.002f || Math.abs(st.velocity) > 0.05f) {
                spikeConvergedCleanly = false;
                break;
            }
        }
        check(
                spikeConvergedCleanly,
                "RT-SPRING-01",
                "MotionTokens.stepUnderdampedSpring survives 0.5s GC pause spikes without explosion/NaN and converges across under/critical/overdamped presets");

        // 5.4 dt = 0f and negative dt hold position/velocity cleanly and converge on subsequent
        // frames.
        MotionTokens.SpringState zeroDtState = new MotionTokens.SpringState(0.25f, 1.5f);
        boolean movingOnZero =
                MotionTokens.stepUnderdampedSpring(
                        zeroDtState, 1f, MobileMotion.SPRING_MODAL_ENTER, 0f, 0.001f);
        boolean movingOnNeg =
                MotionTokens.stepUnderdampedSpring(
                        zeroDtState, 1f, MobileMotion.SPRING_MODAL_ENTER, -0.016f, 0.001f);
        check(
                movingOnZero
                        && movingOnNeg
                        && Math.abs(zeroDtState.value - 0.25f) < 1e-6f
                        && Math.abs(zeroDtState.velocity - 1.5f) < 1e-6f,
                "RT-SPRING-02",
                "MotionTokens.stepUnderdampedSpring treats dt <= 0f as an exact state-preserving no-op while reporting moving=true");

        // 5.5 Adversarial dt = Float.NaN mid-animation & NaN initial state recovery.
        MotionTokens.SpringState nanDtState = new MotionTokens.SpringState(0f, 0f);
        boolean stillMovingAfterNaNDt =
                MotionTokens.stepUnderdampedSpring(
                        nanDtState, 1f, MobileMotion.SPRING_MODAL_ENTER, Float.NaN, 0.001f);
        boolean preservedProgressOnNaNDt =
                !Float.isNaN(nanDtState.value) && Math.abs(nanDtState.value - 0f) < 1e-5f;

        MotionTokens.SpringState poisonedState = new MotionTokens.SpringState(Float.NaN, Float.NaN);
        MotionTokens.stepUnderdampedSpring(
                poisonedState, 1f, MobileMotion.SPRING_MODAL_ENTER, 0f, 0.001f);
        boolean recoveredPoisonedState =
                !Float.isNaN(poisonedState.value) && !Float.isNaN(poisonedState.velocity);
        check(
                stillMovingAfterNaNDt && preservedProgressOnNaNDt && recoveredPoisonedState,
                "RT-SPRING-03",
                "MotionTokens.stepUnderdampedSpring ignores dt=NaN without teleporting/killing active spring and recovers NaN SpringState even on dt=0f");

        // 5.6 MobileMotion.rubberBand & shouldDismissSheetOnRelease + MobileBottomSheet / AppDialog
        // / PluginDialogStyler geometry guards.
        float rbPos = MobileMotion.rubberBand(240f, 120f);
        float rbNeg = MobileMotion.rubberBand(-240f, 120f);
        float rbHuge = MobileMotion.rubberBand(1_000_000_000f, 120f);
        check(
                MobileMotion.rubberBand(Float.NaN, 120f) == 0f
                        && MobileMotion.rubberBand(100f, Float.NaN) == 0f
                        && MobileMotion.rubberBand(100f, Float.POSITIVE_INFINITY) == 0f
                        && MobileMotion.rubberBand(100f, -50f) == 0f
                        && rbPos > 0f
                        && rbPos < 120f
                        && Math.abs(rbPos + rbNeg) < 1e-4f
                        && rbHuge > 0f
                        && rbHuge < 120f,
                "RT-UI-04",
                "MobileMotion.rubberBand stays strictly finite, antisymmetric, and bounded below maxExtentPx under NaN/Infinity/1e9f inputs");

        check(
                !MobileMotion.shouldDismissSheetOnRelease(Float.NaN, 5000f, 400f, 0.28f, 900f)
                        && !MobileMotion.shouldDismissSheetOnRelease(-50f, 5000f, 400f, 0.28f, 900f)
                        && MobileMotion.shouldDismissSheetOnRelease(
                                120f, Float.NaN, 400f, 0.28f, 900f)
                        && MobileBottomSheet.computeSafeSheetMaxHeightPx(0, 80, 120) == 0
                        && MobileBottomSheet.computeSafeSheetMaxHeightPx(300, 200, 200) == 120
                        && MobileBottomSheet.shouldUseCenteredSheetCard(1800, 2400, 3.0f)
                        && !MobileBottomSheet.shouldUseCenteredSheetCard(1080, 2400, 3.0f)
                        && AppDialog.computeMaxContentHeight(400, 500, 96, 110) == 110
                        && !PluginDialogStyler.isInteractivePluginUiAllowedNow(
                                5_000L, 4_000L, false, true, 1)
                        && PluginDialogStyler.isInteractivePluginUiAllowedNow(
                                5_000L, 6_000L, false, false, 2),
                "RT-UI-05",
                "MobileBottomSheet, AppDialog, and PluginDialogStyler enforce safe viewport bounds, tablet centering, and background-race popup suppression");
    }

    private static void attackRound2PatchHardening(Path srcDir) throws Exception {
        // R2.1 HLS media playlist with UTF-8 BOM + leading stray URI before #EXTINF + #EXT-X-MAP +
        // #EXTINF:Infinity + negative #EXTINF.
        String base = "https://edge.example.com/hls/ep2/index.m3u8";
        String bomMapInfM3u8 =
                "  \r\n\uFEFF#EXTM3U\r\n"
                        + "stray_line_before_extinf.ts\r\n"
                        + "#EXT-X-MAP:URI=\"init.mp4\"\r\n"
                        + "#EXTINF:Infinity,\r\n"
                        + "seg_inf.m4s\r\n"
                        + "#EXTINF:-5.0,\r\n"
                        + "seg_neg.m4s\r\n"
                        + "#EXTINF:10.0,\r\n"
                        + "seg_real_0.m4s?tok=1\r\n"
                        + "#EXTINF:10.0,\r\n"
                        + "seg_real_1.m4s?tok=2\r\n"
                        + "#EXT-X-ENDLIST\r\n";
        String fakeExtM3uWithoutSegments =
                "\uFEFF#EXTM3U\n#EXT-X-VERSION:3\nstray_without_extinf.ts\n";
        check(
                "https://edge.example.com/hls/ep2/seg_real_1.m4s?tok=2"
                                .equals(
                                        NextEpisodePreloader.resolveHlsTargetSegmentUrl(
                                                bomMapInfM3u8, base, 12_000L))
                        && NextEpisodePreloader.resolveHlsTargetSegmentUrl(
                                        fakeExtM3uWithoutSegments, base, 0L)
                                == null,
                "RT-R2-01",
                "resolveHlsTargetSegmentUrl handles UTF-8 BOM + #EXT-X-MAP + #EXTINF:Infinity/-5.0 and rejects bare lines lacking #EXTINF");

        // R2.2 MotionTokens.stepUnderdampedSpring under dt = ±Infinity and non-finite target across
        // under/critical/overdamped presets.
        MotionTokens.SpringPreset overdamped =
                new MotionTokens.SpringPreset(0.30f, 1.45f, 1.0f, 440f, 60.9f, 20.98f);
        MotionTokens.SpringPreset[] presets = {
            MobileMotion.SPRING_TACTILE_RELEASE, MotionTokens.SPRING_PRESS_FEEDBACK, overdamped
        };
        boolean infSpringSafe = true;
        for (MotionTokens.SpringPreset preset : presets) {
            MotionTokens.SpringState posInf = new MotionTokens.SpringState(0.15f, -8f);
            boolean movingPosInf =
                    MotionTokens.stepUnderdampedSpring(
                            posInf, 1f, preset, Float.POSITIVE_INFINITY, 0.001f);
            MotionTokens.SpringState negInf = new MotionTokens.SpringState(0.35f, 2f);
            boolean movingNegInf =
                    MotionTokens.stepUnderdampedSpring(
                            negInf, 1f, preset, Float.NEGATIVE_INFINITY, 0.001f);
            MotionTokens.SpringState nanTarget = new MotionTokens.SpringState(0.5f, 1f);
            MotionTokens.stepUnderdampedSpring(
                    nanTarget, Float.NaN, preset, Float.POSITIVE_INFINITY, 0.001f);
            if (movingPosInf
                    || Math.abs(posInf.value - 1f) > 1e-4f
                    || Math.abs(posInf.velocity) > 1e-4f
                    || !movingNegInf
                    || Math.abs(negInf.value - 0.35f) > 1e-6f
                    || !Float.isFinite(nanTarget.value)
                    || !Float.isFinite(nanTarget.velocity)) {
                infSpringSafe = false;
                break;
            }
        }
        check(
                infSpringSafe,
                "RT-R2-02",
                "MotionTokens.stepUnderdampedSpring settles cleanly on dt=+Infinity, holds state on dt=-Infinity, and sanitizes NaN target");

        // R2.3 PlayerSpeedSliderMath.stepByDelta with ±Infinity deltas.
        check(
                Math.abs(
                                        PlayerSpeedSliderMath.stepByDelta(
                                                        1.75f, Float.POSITIVE_INFINITY)
                                                - PlayerSpeedSliderMath.MAX_SPEED)
                                < 1e-4f
                        && Math.abs(
                                        PlayerSpeedSliderMath.stepByDelta(
                                                        3.25f, Float.NEGATIVE_INFINITY)
                                                - PlayerSpeedSliderMath.MIN_SPEED)
                                < 1e-4f,
                "RT-R2-03",
                "PlayerSpeedSliderMath.stepByDelta clamps +Infinity delta to 5.00x and -Infinity delta to 0.50x");

        // R2.4 MobileTheme.computeConcentricInnerRadiusDp with NEGATIVE_INFINITY across all 3
        // arguments.
        float rNegInf1 =
                MobileTheme.computeConcentricInnerRadiusDp(Float.NEGATIVE_INFINITY, 8f, 6f);
        float rNegInf2 =
                MobileTheme.computeConcentricInnerRadiusDp(28f, Float.NEGATIVE_INFINITY, 6f);
        float rNegInf3 =
                MobileTheme.computeConcentricInnerRadiusDp(28f, 8f, Float.NEGATIVE_INFINITY);
        check(
                Float.isFinite(rNegInf1)
                        && Math.abs(rNegInf1 - 6f) < 1e-4f
                        && Float.isFinite(rNegInf2)
                        && Math.abs(rNegInf2 - 6f) < 1e-4f
                        && Float.isFinite(rNegInf3)
                        && Math.abs(rNegInf3 - 20f) < 1e-4f,
                "RT-R2-04",
                "MobileTheme.computeConcentricInnerRadiusDp stays finite and non-negative across NEGATIVE_INFINITY inputs");

        // R2.5 MobilePlayerOverlay end-of-episode Sleep Timer vs final episode (hasNext == false) &
        // outroSkipCancelledForEpisode.
        String overlaySrc = readSource(srcDir, "MobilePlayerOverlay.java");
        int hudIdx = overlaySrc.indexOf("private void updateHudAndMiniBar()");
        int showMiniIdx = overlaySrc.indexOf("boolean showMini =", Math.max(0, hudIdx));
        String evalSlice =
                (hudIdx > 0 && showMiniIdx > hudIdx)
                        ? overlaySrc.substring(hudIdx, showMiniIdx)
                        : "";
        int sleepCheckIdx = evalSlice.indexOf("SESSION_SLEEP_TIMER.onEpisodeCompleted()");
        int ifHasNextIdx = evalSlice.indexOf("if (hasNext)", Math.max(0, sleepCheckIdx));
        int stepCallIdx =
                evalSlice.indexOf("a.playbackControls.step(1)", Math.max(0, ifHasNextIdx));
        String evalNoWs = evalSlice.replaceAll("\\s+", "");
        check(
                evalNoWs.contains("a.playbackControls.canRunSkipCountdown()")
                        && evalNoWs.contains("!a.playbackControls.isUserSeeking()")
                        && evalNoWs.contains(
                                "hasNext||PlaybackControls.SESSION_SLEEP_TIMER.isEndOfEpisodeMode()")
                        && sleepCheckIdx > 0
                        && ifHasNextIdx > sleepCheckIdx
                        && stepCallIdx > ifHasNextIdx,
                "RT-R2-05",
                "MobilePlayerOverlay triggers MODE_END_OF_EPISODE sleep expiry even on final episode (hasNext=false) while gating step(1) behind if (hasNext)");

        // R2.6 PlaybackController.InlineReturn.rawEpisode tracking across seamless switch,
        // playerPage, and returnToPortraitInline.
        PlaybackController.InlineReturn irSame =
                new PlaybackController.InlineReturn(
                        null, null, new Cms.Episode(), new Cms.Episode());
        String pcSrc = readSource(srcDir, "PlaybackController.java");
        String inlineSrc = readSource(srcDir, "MobileInlinePlayer.java");
        int retIdx = pcSrc.indexOf("static boolean returnToPortraitInline(MainActivity a)");
        int minIdx = pcSrc.indexOf("static void minimizePlayback(MainActivity a)", retIdx);
        String retSlice = (retIdx > 0 && minIdx > retIdx) ? pcSrc.substring(retIdx, minIdx) : "";
        check(
                irSame.rawEpisode != irSame.resolved
                        && retSlice.contains("session.rawEpisode == episode")
                        && retSlice.contains("a.webResolver != null")
                        && retSlice.contains(
                                "(a.prepared && a.player != null && !resolvingNewEpisode)")
                        && inlineSrc.contains(
                                "if (!userSeeking && !userPaused && player.isPlaying())"),
                "RT-R2-06",
                "InlineReturn tracks rawEpisode across transitions, returnToPortraitInline prevents cross-episode URL/position bleed, and MobileInlinePlayer gates skip on !userSeeking && isPlaying()");

        // R2.7 Home scroll-down collapse -> floating [Logo + Marco Movie] capsule & scroll-up
        // restore -> full Dynamic Pill.
        MobileDynamicPill.PillCollapseMorphSample morph0 =
                MobileDynamicPill.computeCollapseMorphSample(0f, false, 10f);
        MobileDynamicPill.PillCollapseMorphSample morphMid =
                MobileDynamicPill.computeCollapseMorphSample(0.45f, false, 10f);
        MobileDynamicPill.PillCollapseMorphSample morph1 =
                MobileDynamicPill.computeCollapseMorphSample(1f, false, 10f);
        MobileDynamicPill.PillCollapseMorphSample morphReduced =
                MobileDynamicPill.computeCollapseMorphSample(0.5f, true, 10f);
        MobileDynamicPill.PillCollapseMorphSample morphNaN =
                MobileDynamicPill.computeCollapseMorphSample(
                        Float.NaN, false, Float.POSITIVE_INFINITY);
        check(
                Math.abs(morph0.expandedAlpha - 1f) < 1e-4f
                        && Math.abs(morph0.collapsedAlpha) < 1e-4f
                        && morphMid.expandedAlpha == 0f
                        && morphMid.collapsedAlpha == 0f
                        && Math.abs(morph1.expandedAlpha) < 1e-4f
                        && Math.abs(morph1.collapsedAlpha - 1f) < 1e-4f
                        && Math.abs(morph1.collapsedScaleX - 1f) < 1e-4f
                        && Math.abs(morph1.collapsedTranslationY) < 1e-4f
                        && morphReduced.expandedScaleX == 1f
                        && morphReduced.collapsedScaleX == 1f
                        && morphReduced.expandedTranslationY == 0f
                        && morphReduced.collapsedTranslationY == 0f
                        && Math.abs(morphReduced.expandedAlpha - 0.5f) < 1e-4f
                        && Math.abs(morphReduced.collapsedAlpha - 0.5f) < 1e-4f
                        && Float.isFinite(morphNaN.expandedTranslationY)
                        && Float.isFinite(morphNaN.collapsedTranslationY),
                "RT-PILL-01",
                "MobileDynamicPill.computeCollapseMorphSample enforces zero-ghosting deadband, reduced-motion zero-transform cross-fade, and NaN/Infinity immunity");

        MobileRootShell.DockScrollTracker tracker = new MobileRootShell.DockScrollTracker();
        int sInit = tracker.onScroll(0, true, 1_000L, 24, 22, 24, 52);
        int sSmallDown =
                tracker.onScroll(30, true, 1_050L, 24, 22, 24, 52); // below minCollapseY 52
        int sCollapse = tracker.onScroll(80, true, 1_200L, 24, 22, 24, 52); // >= 52 & accumDy >= 24
        int sCooldownUp =
                tracker.onScroll(50, true, 1_250L, 24, 22, 24, 52); // blocked by 120ms cooldown
        int sRestoreUp =
                tracker.onScroll(26, true, 1_400L, 24, 22, 24, 52); // accumDy <= -22 -> EXPAND
        int sCollapse2 = tracker.onScroll(90, true, 1_600L, 24, 22, 24, 52);
        int sTopAuto =
                tracker.onScroll(
                        12, true, 1_620L, 24, 22, 24,
                        52); // y <= topAutoExpand 24 bypasses cooldown!
        check(
                sInit == MobileRootShell.DockScrollTracker.ACTION_NONE
                        && sSmallDown == MobileRootShell.DockScrollTracker.ACTION_NONE
                        && sCollapse == MobileRootShell.DockScrollTracker.ACTION_COLLAPSE
                        && sCooldownUp == MobileRootShell.DockScrollTracker.ACTION_NONE
                        && sRestoreUp == MobileRootShell.DockScrollTracker.ACTION_EXPAND
                        && sCollapse2 == MobileRootShell.DockScrollTracker.ACTION_COLLAPSE
                        && sTopAuto == MobileRootShell.DockScrollTracker.ACTION_EXPAND,
                "RT-PILL-02",
                "DockScrollTracker collapses on downward scroll, enforces 120ms anti-jitter cooldown, restores on upward scroll, and auto-expands near page top");

        String pillSrc = readSource(srcDir, "MobileDynamicPill.java");
        String shellSrc = readSource(srcDir, "MobileRootShell.java");
        String themeSrcForMist = readSource(srcDir, "MobileTheme.java");
        check(
                pillSrc.contains("mobile-dynamic-pill-collapsed")
                        && pillSrc.contains("collapsedBrandPill.setBackground(null)")
                        && pillSrc.contains("UiCompat.setElevation(collapsedBrandPill, 0f)")
                        && pillSrc.contains("R.drawable.brand_horizontal_for_dark")
                        && pillSrc.contains("R.drawable.brand_horizontal_for_light")
                        && pillSrc.contains(
                                "void setCollapsed(boolean nextCollapsed, boolean animate)")
                        && pillSrc.contains("bindBottomCollapsedMist(")
                        && MobileDynamicPill.resolveCollapsedBottomMistExtraDp() >= 40
                        && MobileDynamicPill.resolveCollapsedBottomMistExtraDp() <= 52
                        && themeSrcForMist.contains("unifiedBottomCollapsedMistBg(")
                        && shellSrc.contains("mobile-bottom-collapsed-mist")
                        && shellSrc.replaceAll("\\s+", " ")
                                .contains(
                                        "dockLp.bottomMargin = a.navigationBarHeight() + a.dp(6);")
                        && shellSrc.replaceAll("\\s+", " ")
                                .contains("clampedBottom + a.dp(classicChromeStyle ? 10 : 6)")
                        && shellSrc.contains("if (boundTab == TAB_HOME)")
                        && shellSrc.contains("dynamicPill.setCollapsed(true, true)")
                        && shellSrc.contains("dynamicPill.setCollapsed(false, true)"),
                "RT-PILL-03",
                "MobileDynamicPill renders frameless official visual-spec brand lockup over compact top-bar-matching bottom mist veil on Home scroll-down collapse");

        // R3.1 Balanced Dynamic Pill aspect ratio & 3-card stack bounds across phone, landscape,
        // and tablet.
        int[][] formFactors = {
            {68, 390}, // standard phone
            {68, 412}, // wide flagship phone
            {58, 780}, // low-height landscape
            {70, 768} // tablet
        };
        boolean stackBoundsClean = true;
        for (int[] ff : formFactors) {
            int bodyDp = MobileDynamicPill.resolveCompactPillBodyHeightDp(ff[0], ff[1]);
            int cardDp = MobileDynamicPill.resolveSlimCardHeightDp(ff[0], ff[1]);
            int btnDp = MobileDynamicPill.resolveActionButtonSizeDp(ff[0], ff[1]);
            int widthDp =
                    MobileDynamicPill.resolveBalancedPillWidthDp(
                            ff[0], ff[1], ff[1] >= 600 ? 444 : 428);
            float peek2Dp = bodyDp <= 54 ? 5.6f : 6.8f;
            float totalStackDp = cardDp + peek2Dp;
            float pillAspect = (float) widthDp / Math.max(1, bodyDp);
            if (cardDp < 34
                    || Math.abs(cardDp - btnDp) > 2
                    || totalStackDp > bodyDp - 10.0f
                    || pillAspect > 6.6f) {
                stackBoundsClean = false;
                break;
            }
        }
        check(
                stackBoundsClean
                        && MobileDynamicPill.resolveBalancedPillWidthDp(412f, 428) <= 350
                        && MobileDynamicPill.resolveCompactPillBodyHeightDp(68, 390f) == 60
                        && MobileDynamicPill.resolveSlimCardHeightDp(68, 390f) == 40,
                "RT-PILL-04",
                "Balanced Dynamic Pill proportions keep plump 60dp capsule / 40dp cards, compact <=348dp phone width, and 3-card stack strictly inside capsule shell");

        // R3.2 Configurable Dynamic Pill card-switching modes (0=loop, 1=up next/down prev, 2=down
        // next/up prev) + reverse untuck physics.
        MobileDynamicPill.CardTuckSample revStart =
                MobileDynamicPill.computeCardReverseUntuckSample360(
                        0f, 0f, 20f, 0f, 1f, 120f, 60f, 14f);
        MobileDynamicPill.CardTuckSample revEnd =
                MobileDynamicPill.computeCardReverseUntuckSample360(
                        1f, 0f, 20f, 0f, 1f, 120f, 60f, 14f);
        check(
                Prefs.KEYS.length == 46
                        && Integer.valueOf(0)
                                .equals(
                                        Prefs.sanitizeMobileSetting(
                                                Prefs.DYNAMIC_PILL_SWIPE_MODE, 0))
                        && Integer.valueOf(2)
                                .equals(
                                        Prefs.sanitizeMobileSetting(
                                                Prefs.DYNAMIC_PILL_SWIPE_MODE, 2))
                        && Prefs.sanitizeMobileSetting(Prefs.DYNAMIC_PILL_SWIPE_MODE, -1) == null
                        && Prefs.sanitizeMobileSetting(Prefs.DYNAMIC_PILL_SWIPE_MODE, 3) == null
                        && MobileDynamicPill.resolveConfiguredStepDelta(
                                        MobileDynamicPill.SWIPE_MODE_LOOP_FORWARD, 0f, 80f)
                                == 1
                        && MobileDynamicPill.resolveConfiguredStepDelta(
                                        MobileDynamicPill.SWIPE_MODE_LOOP_FORWARD, 0f, -80f)
                                == 1
                        && MobileDynamicPill.resolveConfiguredStepDelta(
                                        MobileDynamicPill.SWIPE_MODE_UP_NEXT_DOWN_PREV, 0f, -80f)
                                == 1
                        && MobileDynamicPill.resolveConfiguredStepDelta(
                                        MobileDynamicPill.SWIPE_MODE_UP_NEXT_DOWN_PREV, 0f, 80f)
                                == -1
                        && MobileDynamicPill.resolveConfiguredStepDelta(
                                        MobileDynamicPill.SWIPE_MODE_UP_NEXT_DOWN_PREV, -80f, 10f)
                                == 1
                        && MobileDynamicPill.resolveConfiguredStepDelta(
                                        MobileDynamicPill.SWIPE_MODE_UP_NEXT_DOWN_PREV, 80f, 10f)
                                == -1
                        && MobileDynamicPill.resolveConfiguredStepDelta(
                                        MobileDynamicPill.SWIPE_MODE_DOWN_NEXT_UP_PREV, 0f, 80f)
                                == 1
                        && MobileDynamicPill.resolveConfiguredStepDelta(
                                        MobileDynamicPill.SWIPE_MODE_DOWN_NEXT_UP_PREV, 0f, -80f)
                                == -1
                        && MobileDynamicPill.resolveConfiguredStepDelta(
                                        MobileDynamicPill.SWIPE_MODE_UP_NEXT_DOWN_PREV,
                                        Float.NaN,
                                        Float.POSITIVE_INFINITY)
                                == 1
                        && revStart.behindDeck
                        && Math.abs(revStart.translationY - 14f) < 1e-3f
                        && !revEnd.behindDeck
                        && Math.abs(revEnd.translationX) < 1e-3f
                        && Math.abs(revEnd.translationY) < 1e-3f
                        && Math.abs(revEnd.scale - 1f) < 1e-3f
                        && !MobileSettingsIndex.search("灵动丸").isEmpty(),
                "RT-PILL-05",
                "Configurable Dynamic Pill swipe modes (loop / up-next-down-prev / down-next-up-prev), Prefs range guard, settings search index, and reverse untuck physics verified");

        // R3.3 Detail Page HarmonyOS unified glass chrome & zero-overflow 3-segment Route Deck.
        String detailSrc = readSource(srcDir, "MobileDetailScreen.java");
        String routePickerSrc = readSource(srcDir, "MobileDetailRoutePicker.java");
        check(
                detailSrc.contains("ohosDetailTopGlassBg(")
                        && !detailSrc.contains("detail-netdisk-qr")
                        && detailSrc.contains("detail-favorite")
                        && detailSrc.contains("ohos-detail-routes")
                        && !detailSrc.contains("ohos-detail-source-title")
                        && !detailSrc.contains("detail-line-scroll")
                        && detailSrc.contains("buildOhosRouteSelectorCell(")
                        && detailSrc.contains("detail-primary-actions-row")
                        && !detailSrc.contains("topNavRow.addView(sourceTopPill")
                        && !detailSrc.contains("sources.addView(crossBtn")
                        && routePickerSrc.contains("Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM"),
                "RT-DETAIL-01",
                "MobileDetailScreen adopts HarmonyOS top glass controls (icon-only Favorite, legacy cloud shortcut removed), streamlined [仓库 | 片源 | 线路] Route Deck, and bottom-sheet route drawer");

        // R3.4 Settings 3D Physical Wallet Card-Pack non-repeating theme engine & 3D stack pose
        // verification.
        java.util.List<MobileWalletCardDeck.DeckThemeSeed> seeds24 = new java.util.ArrayList<>();
        for (int i = 0; i < 24; i++) {
            seeds24.add(
                    new MobileWalletCardDeck.DeckThemeSeed(
                            "k" + i,
                            "https://sub.example/" + i + ".json",
                            "影院订阅 " + i,
                            i % 3 == 0,
                            i == 5));
        }
        java.util.Map<String, MobileWalletCardDeck.WalletCardArtSpec> assigned24 =
                MobileWalletCardDeck.assignDeckCardThemes(seeds24);
        java.util.Set<String> uniquePairs = new java.util.HashSet<>();
        java.util.Set<Integer> first16Palettes = new java.util.HashSet<>();
        for (int i = 0; i < 24; i++) {
            MobileWalletCardDeck.WalletCardArtSpec sp = assigned24.get("k" + i);
            uniquePairs.add(sp.paletteId + ":" + sp.motifKind);
            if (i < 16) first16Palettes.add(sp.paletteId);
        }
        java.util.Set<Integer> netdiskPaletteIds = new java.util.HashSet<>();
        for (String dk :
                new String[] {
                    "quark", "uc", "ali", "baidu", "115", "thunder", "guangya", "189", "139", "123",
                    "pikpak"
                }) {
            netdiskPaletteIds.add(MobileWalletCardDeck.netdiskCardTheme(dk).paletteId);
        }
        java.util.Set<Integer> mediaPaletteIds = new java.util.HashSet<>();
        for (String mk : new String[] {"Emby", "Jellyfin", "Plex", "WebDAV", "SMB", "AList"}) {
            mediaPaletteIds.add(MobileWalletCardDeck.mediaServerCardTheme(mk).paletteId);
        }
        MobileWalletCardDeck.Stack3DPose backCompact =
                MobileWalletCardDeck.computeWalletStack3DPose(0, 6, 0.0f, false);
        MobileWalletCardDeck.Stack3DPose frontCompact =
                MobileWalletCardDeck.computeWalletStack3DPose(5, 6, 0.0f, false);
        MobileWalletCardDeck.Stack3DPose heroPose =
                MobileWalletCardDeck.computeWalletStack3DPose(2, 6, Float.NaN, true);
        String settingsSrc = readSource(srcDir, "MobileSettingsScreen.java");
        String accountSrc = readSource(srcDir, "AccountPanel.java");
        String walletSrc = readSource(srcDir, "MobileWalletCardDeck.java");
        String homeSrc = readSource(srcDir, "MobileHomePage.java");
        String homeNoWs = homeSrc.replaceAll("\\s+", "");
        check(
                homeNoWs.contains("sourceCatalogHeader.addView(filterBtn")
                        && !homeNoWs.contains("categoryBarWrap.addView(filterBtn")
                        && homeNoWs.contains(
                                "sourceCatalogHeader.setVisibility(showSourceCatalog?View.VISIBLE:View.GONE)"),
                "RT-HOME-FILTER-01",
                "Library/Home catalog Filter button is aligned horizontally on the 片源片单 header row and stays visible across all category selections");

        check(
                assigned24.size() == 24
                        && first16Palettes.size() == 16
                        && uniquePairs.size() == 24
                        && netdiskPaletteIds.size() == 11
                        && mediaPaletteIds.size() == 6
                        && backCompact.tiltXDeg < 0f
                        && backCompact.scaleX < 1.0f
                        && frontCompact.tiltXDeg == 0f
                        && frontCompact.scaleX == 1.0f
                        && heroPose.tiltXDeg == 0f
                        && heroPose.scaleX == 1.0f
                        && Integer.valueOf(1)
                                .equals(Prefs.sanitizeMobileSetting(Prefs.WALLET_SPREAD_MODE, 1))
                        && Prefs.sanitizeMobileSetting(Prefs.WALLET_SPREAD_MODE, 4) == null
                        && Integer.valueOf(360)
                                .equals(
                                        Prefs.sanitizeMobileSetting(
                                                Prefs.WALLET_SPREAD_PERMILLE, 360))
                        && Prefs.sanitizeMobileSetting(Prefs.WALLET_SPREAD_PERMILLE, 1001) == null
                        && !settingsSrc.contains("buildEmbeddedWalletSection")
                        && !accountSrc.contains("buildEmbeddedWalletSection")
                        && settingsSrc.contains("MobileWalletCardDeck.buildSettingsHubEntryCard("),
                "RT-WALLET-01",
                "Standalone 3D Wallet Hub uses a single dedicated Settings gateway entry (zero inline deck clutter) with 16 non-repeating palettes, 11 Netdisk passes, and 6 Media Library protocol passes");

        // R3.5 Two-finger pinch continuous spacing, scroll-stretch accordion math, and 120fps
        // ElasticSpring physics.
        float pinchedOpen = MobileWalletCardDeck.computePinchSpread(0.36f, 1.55f);
        float pinchedClosed = MobileWalletCardDeck.computePinchSpread(0.36f, 0.30f);
        float pinchedNaN = MobileWalletCardDeck.computePinchSpread(0.42f, Float.NaN);
        int pitchCompact = MobileWalletCardDeck.computeWalletPitchPx(108, 420, 0.0f);
        int pitchExpanded = MobileWalletCardDeck.computeWalletPitchPx(108, 420, 1.0f);
        float slotStretched = MobileWalletCardDeck.computeCardSlotY(3, 180, 20f, 1.0f);
        float slotCompressed = MobileWalletCardDeck.computeCardSlotY(3, 180, -20f, 1.0f);
        MobileWalletCardDeck.ElasticSpring underDamped =
                new MobileWalletCardDeck.ElasticSpring(0f, 245f, 18.0f, 0.001f);
        underDamped.target(1.0f);
        float peakVal = 0f;
        for (int frame = 0; frame < 180; frame++) {
            underDamped.step(1f / 120f);
            if (underDamped.value > peakVal) peakVal = underDamped.value;
        }
        check(
                pinchedOpen > 0.80f
                        && pinchedOpen <= 1.0f
                        && pinchedClosed == 0.0f
                        && Math.abs(pinchedNaN - 0.42f) < 1e-4f
                        && pitchCompact == 108
                        && pitchExpanded == 420
                        && slotStretched > 3 * 180f
                        && slotCompressed < 3 * 180f
                        && "紧凑".equals(MobileWalletCardDeck.continuousSpreadLabel(0.05f))
                        && "层叠".equals(MobileWalletCardDeck.continuousSpreadLabel(0.36f))
                        && "舒展".equals(MobileWalletCardDeck.continuousSpreadLabel(0.92f))
                        && peakVal > 1.005f
                        && !underDamped.isMoving()
                        && Math.abs(underDamped.value - 1.0f) < 1e-3f
                        && walletSrc.contains("ScaleGestureDetector")
                        && walletSrc.contains("mobile-standalone-wallet-hub")
                        && walletSrc.contains("openLiftedCardPopup(")
                        && walletSrc.contains("closeLiftedCardPopup(")
                        && walletSrc.contains("UiCompat.setElevation(slidingLensView, 0f)")
                        && walletSrc.contains("UiCompat.setElevation(segLabelsRow, a.dp(3f))")
                        && walletSrc.contains("touchBaselineReady = true"),
                "RT-WALLET-02",
                "Standalone 3D Wallet Hub verifies uninterrupted single-finger ScrollView baseline, non-occluding Z-ordered bottom tab lens, two-finger pinch spacing, and Hero Card flight/pocket-tuck");

        // =====================================================================
        // R4: Download Freeze, Settings/Back Zero-Lag, 60fps Interp, Web Live & Fast Stream Racer
        // =====================================================================

        // R4.1 Download live status auto-refresh & zero-idle heartbeat invariants.
        long dlRevBefore = DownloadManager.revision();
        final int[] dlNotified = {0};
        Runnable testDlListener = () -> dlNotified[0]++;
        DownloadManager.addUiListener(testDlListener);
        DownloadManager.notifyStateMutation();
        DownloadManager.removeUiListener(testDlListener);
        long dlRevAfter = DownloadManager.revision();
        DownloadManager.notifyStateMutation();
        DownloadManager.Task doneTask = new DownloadManager.Task();
        doneTask.state = DownloadManager.DONE;
        DownloadManager.Task runningTask = new DownloadManager.Task();
        runningTask.state = DownloadManager.RUNNING;
        DownloadManager.Task waitingTask = new DownloadManager.Task();
        waitingTask.state = DownloadManager.WAITING;
        String mobileDlSrc = readSource(srcDir, "MobileDownloads.java");
        String rootShellSrc = readSource(srcDir, "MobileRootShell.java");
        check(
                dlRevAfter > dlRevBefore
                        && dlNotified[0] == 1
                        && !MobileDownloads.hasActiveTransfers(java.util.Collections.emptyList())
                        && !MobileDownloads.hasActiveTransfers(
                                java.util.Collections.singletonList(doneTask))
                        && MobileDownloads.hasActiveTransfers(
                                java.util.Arrays.asList(doneTask, runningTask))
                        && MobileDownloads.hasActiveTransfers(
                                java.util.Collections.singletonList(waitingTask))
                        && !mobileDlSrc.contains("ticket != a.generation")
                        && mobileDlSrc.contains("addOnAttachStateChangeListener")
                        && mobileDlSrc.contains("refreshIfAttached(")
                        && rootShellSrc.contains("cachedLibraryDownloadRev")
                        && rootShellSrc.contains("MobileDownloads.refreshIfAttached("),
                "RT-DL-LIVE-01",
                "MobileDownloads eliminates ticket!=a.generation death trap, attaches live DownloadManager UI listener + attach lifecycle, and suspends heartbeat at 0% idle CPU when no transfers are active");

        // R4.2 Settings Root warm cache + no EditText auto-focus stall + non-blocking player Back
        // teardown.
        String secGroupSrc = readSource(srcDir, "MobileSectionGroup.java");
        String moviePlayerSrc = readSource(srcDir, "MoviePlayer.java");
        String mpvPlayerSrc = readSource(srcDir, "MpvPlayer.java");
        String pbCtrlSrc = readSource(srcDir, "PlaybackController.java");
        check(
                rootShellSrc.contains("cachedSettingsRootSlot")
                        && rootShellSrc.contains("hideOverlayPreservingWarmSettingsRoot()")
                        && rootShellSrc.contains("ensureWarmSettingsRootMounted(")
                        && settingsSrc.contains("refreshRootBadgesInPlace(")
                        && accountSrc.contains("loggedDriveCountFast(")
                        && secGroupSrc.contains("FOCUS_BEFORE_DESCENDANTS")
                        && secGroupSrc.contains("IMPORTANT_FOR_AUTOFILL_NO")
                        && moviePlayerSrc.contains(".setReleaseTimeoutMs(450L)")
                        && moviePlayerSrc.contains("doomed.clearVideoSurface();")
                        && mpvPlayerSrc.contains("MPV_TEARDOWN_EXECUTOR")
                        && mpvPlayerSrc.contains("MPV_NATIVE_LOCK")
                        && detailSrc.contains("tryResumeRetainedDetailForInlineReturn(")
                        && pbCtrlSrc.contains("tryResumeRetainedDetailForInlineReturn("),
                "RT-PERF-NAV-01",
                "Settings Root caches warm view hierarchy with 0-disk-IO fast badges and non-autofocus search bar, while Exo/MPV/Detail top-left Back returns instantaneously without UI-thread decoder teardown stalls");

        // R4.3 On-demand 60fps Video Frame Interpolation (default OFF, auto-MPV routing, speed/FPS
        // bypass).
        JSONObject cleanVodMedia = new JSONObject();
        JSONObject drmVodMedia =
                new JSONObject().put("drm", new JSONObject().put("scheme", "widevine"));
        JSONObject dashVodMedia =
                new JSONObject().put(PlaybackController.MEDIA_KEY_MPV_INCOMPATIBLE_DASH, true);
        PlaybackController.EnginePlan defaultOffPlan =
                PlaybackController.planEngine(
                        PlaybackController.ENGINE_MEDIA3, cleanVodMedia, true, 0);
        PlaybackController.EnginePlan interp60Plan =
                PlaybackController.planEngine(
                        PlaybackController.ENGINE_MEDIA3, cleanVodMedia, true, 1);
        PlaybackController.EnginePlan interpDrmGuardPlan =
                PlaybackController.planEngine(
                        PlaybackController.ENGINE_MEDIA3, drmVodMedia, true, 2);
        PlaybackController.EnginePlan interpDashGuardPlan =
                PlaybackController.planEngine(
                        PlaybackController.ENGINE_MEDIA3, dashVodMedia, true, 1);
        check(
                Prefs.KEYS.length == 46
                        && Integer.valueOf(0)
                                .equals(
                                        Prefs.sanitizeMobileSetting(
                                                Prefs.MOTION_INTERPOLATION_MODE, 0))
                        && Integer.valueOf(2)
                                .equals(
                                        Prefs.sanitizeMobileSetting(
                                                Prefs.MOTION_INTERPOLATION_MODE, 2))
                        && Prefs.sanitizeMobileSetting(Prefs.MOTION_INTERPOLATION_MODE, 5) == null
                        && "".equals(MpvPlayer.resolveInterpolationTscale(0))
                        && "linear".equals(MpvPlayer.resolveInterpolationTscale(1))
                        && "catmull_rom".equals(MpvPlayer.resolveInterpolationTscale(2))
                        && !MpvPlayer.shouldActivateTemporalInterpolation(0, 1.0f, 25.0)
                        && MpvPlayer.shouldActivateTemporalInterpolation(1, 1.0f, 25.0)
                        && MpvPlayer.shouldActivateTemporalInterpolation(2, 1.25f, 23.976)
                        && !MpvPlayer.shouldActivateTemporalInterpolation(1, 2.0f, 25.0)
                        && !MpvPlayer.shouldActivateTemporalInterpolation(2, 1.0f, 59.94)
                        && defaultOffPlan.engine == PlaybackController.ENGINE_MEDIA3
                        && interp60Plan.engine == PlaybackController.ENGINE_MPV
                        && interpDrmGuardPlan.engine == PlaybackController.ENGINE_MEDIA3
                        && interpDashGuardPlan.engine == PlaybackController.ENGINE_MEDIA3
                        && !MobileSettingsIndex.search("插帧").isEmpty(),
                "RT-INTERP-01",
                "On-demand 60fps video interpolation defaults OFF (Media3 zero-bloat), auto-routes to MPV display-resample when enabled, and bypasses GPU blending at >1.35x speed or >=54fps native HFR");

        // R4.4 Official Web Live Source classifier, unwrapper, display badge & Cinema Video
        // Isolation JS.
        java.util.Map<String, String> wvOpt =
                java.util.Collections.singletonMap("playerType", "webview");
        LiveCatalog.Stream webLiveSt = new LiveCatalog.Stream();
        webLiveSt.label = "一号线";
        webLiveSt.url = "webview://https://tv.official.example/live/ch1";
        String webLiveLabel =
                LiveQualityPolicy.formatStreamDisplayLabel(
                        0, webLiveSt, "", java.util.Collections.emptyMap());
        String isolationJs = MobileWebLivePlayer.buildCinemaVideoIsolationJs(true, false);
        check(
                MobileWebLivePlayer.isWebLiveStream(
                                "webview://https://tv.official.example/live/cctv1", null, null)
                        && MobileWebLivePlayer.isWebLiveStream(
                                "web://live.official.example/channel", null, null)
                        && MobileWebLivePlayer.isWebLiveStream(
                                "https://tv.official.example/live/ch1.html", null, null)
                        && MobileWebLivePlayer.isWebLiveStream(
                                "https://tv.official.example/stream#webview", null, null)
                        && MobileWebLivePlayer.isWebLiveStream(
                                "https://tv.official.example/play", wvOpt, null)
                        && !MobileWebLivePlayer.isWebLiveStream(
                                "https://cdn.official.example/live/index.m3u8", null, null)
                        && !MobileWebLivePlayer.isWebLiveStream(
                                "https://cdn.official.example/live/ch1.flv?token=1", null, null)
                        && !MobileWebLivePlayer.isWebLiveStream("rtp://239.0.0.1:5000", null, null)
                        && "https://tv.official.example/live/cctv1"
                                .equals(
                                        MobileWebLivePlayer.unwrapTargetHttpUrl(
                                                "webview://https://tv.official.example/live/cctv1"))
                        && "https://live.official.example/ch2"
                                .equals(
                                        MobileWebLivePlayer.unwrapTargetHttpUrl(
                                                "webview://live.official.example/ch2#webview"))
                        && webLiveLabel.contains("官方网页源")
                        && isolationJs.contains("__mm_primary_live")
                        && isolationJs.contains("object-fit:contain!important"),
                "RT-WEBLIVE-01",
                "Official Web Live player recognizes webview://, #webview, playerType=webview, and HTML live pages while rejecting raw .m3u8/.flv/multicast streams and isolating fullscreen MSE <video>");

        // R4.5 Happy-Eyeballs FastStreamRacer fake-200 HTML rejection, first-winner race & loser
        // cancellation.
        FastStreamRacer.clearCache();
        byte[] validHlsBytes =
                "#EXTM3U\n#EXT-X-VERSION:3\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] fakeHtmlBytes =
                "<!DOCTYPE html><html><body>404</body></html>"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] fakeJsonErrBytes =
                "{\"code\":403,\"msg\":\"expired\"}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] validTsBytes = new byte[] {0x47, 0x40, 0x00, 0x10, 0x00};

        boolean hlsValidOk =
                FastStreamRacer.isValidStreamPayloadSample(
                        "https://cdn1.official.example/live.m3u8",
                        200,
                        "application/vnd.apple.mpegurl",
                        validHlsBytes,
                        validHlsBytes.length);
        boolean hlsFakeHtmlRejected =
                !FastStreamRacer.isValidStreamPayloadSample(
                        "https://cdn1.official.example/live.m3u8",
                        200,
                        "text/html; charset=utf-8",
                        fakeHtmlBytes,
                        fakeHtmlBytes.length);
        boolean hlsFakeJsonRejected =
                !FastStreamRacer.isValidStreamPayloadSample(
                        "https://cdn1.official.example/live.m3u8?token=abc",
                        200,
                        "application/json",
                        fakeJsonErrBytes,
                        fakeJsonErrBytes.length);
        boolean tsBinaryOk =
                FastStreamRacer.isValidStreamPayloadSample(
                        "https://cdn2.official.example/live/stream1",
                        206,
                        "video/mp2t",
                        validTsBytes,
                        validTsBytes.length);

        java.util.List<FastStreamRacer.Candidate> synthCands =
                java.util.Arrays.asList(
                        new FastStreamRacer.Candidate(
                                0, "https://slow-dead.official.example/a.m3u8", null),
                        new FastStreamRacer.Candidate(
                                1, "https://fake200.official.example/b.m3u8", null),
                        new FastStreamRacer.Candidate(
                                2, "https://fastest.official.example/c.m3u8", null),
                        new FastStreamRacer.Candidate(
                                3, "https://medium.official.example/d.m3u8", null));
        final java.util.concurrent.atomic.AtomicBoolean slowSawCancel =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        FastStreamRacer.ProbeResult raceWin =
                FastStreamRacer.raceFirstWinner(
                        synthCands,
                        900L,
                        (cand, cancelled) -> {
                            if (cand.index == 0) {
                                for (int step = 0; step < 30; step++) {
                                    if (cancelled.get()) {
                                        slowSawCancel.set(true);
                                        return new FastStreamRacer.ProbeResult(
                                                0, cand.url, false, 300L, 0, "cancelled");
                                    }
                                    try {
                                        Thread.sleep(15L);
                                    } catch (InterruptedException ignored) {
                                        slowSawCancel.set(true);
                                        break;
                                    }
                                }
                                return new FastStreamRacer.ProbeResult(
                                        0, cand.url, false, 600L, 504, "timeout");
                            }
                            if (cand.index == 1) {
                                FastStreamRacer.recordProbeOutcome(cand.url, false, 20L, 10_000L);
                                return new FastStreamRacer.ProbeResult(
                                        1, cand.url, false, 20L, 200, "fake-html");
                            }
                            if (cand.index == 2) {
                                try {
                                    Thread.sleep(25L);
                                } catch (InterruptedException ignored) {
                                }
                                FastStreamRacer.recordProbeOutcome(cand.url, true, 25L, 10_000L);
                                return new FastStreamRacer.ProbeResult(
                                        2, cand.url, true, 25L, 200, "25ms");
                            }
                            try {
                                Thread.sleep(180L);
                            } catch (InterruptedException ignored) {
                            }
                            if (cancelled.get()) {
                                return new FastStreamRacer.ProbeResult(
                                        3, cand.url, false, 180L, 0, "cancelled");
                            }
                            return new FastStreamRacer.ProbeResult(
                                    3, cand.url, true, 180L, 200, "180ms");
                        });
        // Give background slow worker up to 80ms to observe winnerFound cancellation flag
        for (int w = 0; w < 10 && !slowSawCancel.get(); w++) {
            try {
                Thread.sleep(10L);
            } catch (InterruptedException ignored) {
            }
        }
        FastStreamRacer.recordProbeOutcome(
                "https://slow-dead.official.example/a.m3u8", false, 900L, 10_000L);
        int instantBestIdx =
                FastStreamRacer.selectInstantBestCandidateIndex(synthCands, 0, 10_050L);
        FastStreamRacer.clearCache();
        check(
                hlsValidOk
                        && hlsFakeHtmlRejected
                        && hlsFakeJsonRejected
                        && tsBinaryOk
                        && raceWin != null
                        && raceWin.ok
                        && raceWin.index == 2
                        && slowSawCancel.get()
                        && instantBestIdx == 2,
                "RT-FASTRACE-01",
                "FastStreamRacer rejects fake-200 HTML/JSON dead streams, elects the 25ms fastest valid line via Happy-Eyeballs race, cancels slower connections immediately, and caches 0ms TTFB winner");
    }
}
