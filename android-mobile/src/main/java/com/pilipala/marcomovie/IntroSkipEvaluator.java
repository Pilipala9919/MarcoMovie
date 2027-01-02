package com.pilipala.marcomovie;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Unified intro / credits / outro skip state machine shared by both {@link MobileInlinePlayer} and
 * {@link MobilePlayerOverlay}.
 *
 * <p>Strictly separates timestamp semantics:
 * <ul>
 *   <li>Manual {@link Prefs#SKIP_INTRO}: seconds from start (0 -> target).
 *   <li>Manual {@link Prefs#SKIP_OUTRO}: <b>remaining seconds from end</b> ({@code dur - outro}).
 *   <li>Community TheIntroDB v4 {@code intro[]}: absolute millisecond intervals {@code [startMs,
 *       endMs]} (honoring cold opens when {@code startMs > 0}).
 *   <li>Community TheIntroDB v4 {@code credits[]}: absolute millisecond intervals {@code [startMs,
 *       endMs]} ({@code endMs < 0} means until end-of-file).
 * </ul>
 */
final class IntroSkipEvaluator {
    static final int ACTION_NONE = 0;
    static final int ACTION_SEEK = 1;
    static final int ACTION_NEXT_EPISODE = 2;

    static final class Decision {
        final int action;
        final long targetMs;
        final String toastMessage;

        private Decision(int action, long targetMs, String toastMessage) {
            this.action = action;
            this.targetMs = targetMs;
            this.toastMessage = toastMessage == null ? "" : toastMessage;
        }

        static final Decision NONE = new Decision(ACTION_NONE, -1L, "");

        static Decision seek(long targetMs, String toastMessage) {
            return new Decision(ACTION_SEEK, targetMs, toastMessage);
        }

        static Decision nextEpisode(String toastMessage) {
            return new Decision(ACTION_NEXT_EPISODE, -1L, toastMessage);
        }
    }

    private long episodeToken;
    private int manualIntroSec;
    private int manualOutroRemainingSec;
    private boolean manualIntroApplied;
    private boolean manualOutroApplied;
    private boolean communityIntroBlocked;
    private boolean communityOutroBlocked;
    private long preSkippedLeadingTargetMs;
    private List<TmdbService.TimeRange> communityIntros = Collections.emptyList();
    private List<TmdbService.TimeRange> communityCredits = Collections.emptyList();
    private final Set<Integer> appliedIntroIndices = new HashSet<>();
    private final Set<Integer> appliedCreditIndices = new HashSet<>();

    synchronized void resetForEpisode(long token, int manualIntroSec, int manualOutroRemainingSec) {
        this.episodeToken = token;
        this.manualIntroSec = Math.min(1200, Math.max(0, manualIntroSec));
        this.manualOutroRemainingSec = Math.min(1200, Math.max(0, manualOutroRemainingSec));
        this.manualIntroApplied = false;
        this.manualOutroApplied = false;
        this.communityIntroBlocked = false;
        this.communityOutroBlocked = false;
        this.preSkippedLeadingTargetMs = 0L;
        this.communityIntros = Collections.emptyList();
        this.communityCredits = Collections.emptyList();
        this.appliedIntroIndices.clear();
        this.appliedCreditIndices.clear();
    }

    /**
     * Resets state for fullscreen {@link MobilePlayerOverlay}, where {@link PlaybackControls}
     * already owns manual {@link Prefs#SKIP_INTRO} / {@link Prefs#SKIP_OUTRO}: keeps evaluator
     * manual durations at 0 (never triggering a clamped 1200s seek) while blocking community
     * segments on whichever side has manual skip configured.
     */
    synchronized void resetForCommunityOnly(
            long token, boolean blockCommunityIntro, boolean blockCommunityOutro) {
        resetForEpisode(token, 0, 0);
        this.communityIntroBlocked = blockCommunityIntro;
        this.communityOutroBlocked = blockCommunityOutro;
    }

    synchronized void setCommunityBlocks(boolean blockCommunityIntro, boolean blockCommunityOutro) {
        this.communityIntroBlocked = blockCommunityIntro;
        this.communityOutroBlocked = blockCommunityOutro;
    }

    synchronized long currentToken() {
        return episodeToken;
    }

    /** Suppresses automatic manual intro skip (e.g. after explicit restart or bookmark resume). */
    synchronized void suppressManualIntro() {
        this.manualIntroApplied = true;
    }

    synchronized boolean isManualIntroApplied() {
        return manualIntroApplied;
    }

    /**
     * Marks any leading intro ({@code startMs <= 1500ms}) covered by {@code preSkippedTargetMs} as
     * already applied so seamless pre-positioned episode transitions never double-seek or
     * double-toast, while keeping cold-open intros and end credits armed.
     */
    synchronized void markLeadingIntroPreSkipped(long preSkippedTargetMs) {
        if (preSkippedTargetMs <= 0L) return;
        this.preSkippedLeadingTargetMs =
                Math.max(this.preSkippedLeadingTargetMs, preSkippedTargetMs);
        long ceilingMs =
                preSkippedTargetMs > Long.MAX_VALUE - 1000L
                        ? Long.MAX_VALUE
                        : preSkippedTargetMs + 1000L;
        if (manualIntroSec > 0 && manualIntroSec * 1000L <= ceilingMs) {
            this.manualIntroApplied = true;
        }
        if (!communityIntros.isEmpty()) {
            for (int i = 0; i < communityIntros.size(); i++) {
                TmdbService.TimeRange r = communityIntros.get(i);
                if (r != null && r.startMs >= 0L && r.startMs <= 1500L && r.endMs <= ceilingMs) {
                    appliedIntroIndices.add(i);
                }
            }
        }
    }

    /**
     * Resolves the effective playback end timestamp of the current episode by accounting for
     * configured manual outro remaining seconds or end-reaching TheIntroDB credits intervals.
     */
    synchronized long resolveEffectiveEndMs(long durMs) {
        if (durMs <= 0L) return 0L;
        if (manualOutroRemainingSec > 0) {
            long rem = manualOutroRemainingSec * 1000L;
            if (durMs > rem + 5000L) {
                return durMs - rem;
            }
        } else if (!communityOutroBlocked && !communityCredits.isEmpty()) {
            long earliest = durMs;
            for (int i = 0; i < communityCredits.size(); i++) {
                TmdbService.TimeRange r = communityCredits.get(i);
                if (r == null || r.startMs <= 0L || r.startMs >= durMs) continue;
                if (r.endMs >= 0L && r.endMs <= r.startMs) continue;
                boolean reachesEnd = r.endMs < 0L || r.endMs >= durMs - 2000L;
                if (reachesEnd && r.startMs < earliest) {
                    earliest = r.startMs;
                }
            }
            return earliest;
        }
        return durMs;
    }

    /**
     * Pure-JVM target start position calculator for continuous seamless episode transitions:
     * <ol>
     *   <li>Saved mid-episode watch-history bookmark ({@code savedBookmarkResumeMs > 0}) always
     *       wins.
     *   <li>Manual per-series {@link Prefs#SKIP_INTRO} ({@code manualIntroSec > 0}) pre-positions
     *       directly past the opening theme.
     *   <li>Community TheIntroDB {@code intros[]} starting at {@code 0..1.5s} (no cold open)
     *       pre-positions directly to {@code intro.endMs}; cold opens ({@code startMs > 1.5s})
     *       start at {@code 0ms} so story scenes before the OP are preserved.
     * </ol>
     */
    static int computeSeamlessNextStartMs(
            int savedBookmarkResumeMs,
            int manualIntroSec,
            TmdbService.IntroTimestamps communityTimestamps) {
        if (savedBookmarkResumeMs < 0) {
            return 0;
        }
        if (savedBookmarkResumeMs > 0) {
            return savedBookmarkResumeMs;
        }
        if (manualIntroSec > 0) {
            return Math.min(1200, manualIntroSec) * 1000;
        }
        if (communityTimestamps != null && communityTimestamps.intros != null) {
            for (int i = 0; i < communityTimestamps.intros.size(); i++) {
                TmdbService.TimeRange r = communityTimestamps.intros.get(i);
                if (r != null
                        && r.startMs >= 0L
                        && r.startMs <= 1500L
                        && r.endMs > r.startMs + 1000L) {
                    return (int) Math.min((long) Integer.MAX_VALUE, r.endMs);
                }
            }
        }
        return 0;
    }

    /** Applies async community timestamps only if {@code token} matches the active episode. */
    synchronized boolean applyCommunityTimestamps(long token, TmdbService.IntroTimestamps ts) {
        if (token != episodeToken || ts == null) {
            return false;
        }
        this.communityIntros =
                ts.intros == null
                        ? Collections.<TmdbService.TimeRange>emptyList()
                        : new ArrayList<>(ts.intros);
        this.communityCredits =
                ts.credits == null
                        ? Collections.<TmdbService.TimeRange>emptyList()
                        : new ArrayList<>(ts.credits);
        if (this.preSkippedLeadingTargetMs > 0L) {
            markLeadingIntroPreSkipped(this.preSkippedLeadingTargetMs);
        }
        return true;
    }

    synchronized Decision evaluate(
            long posMs, long durMs, boolean hasNextEpisode, boolean autoNextEnabled) {
        if (durMs <= 0L || posMs < 0L) {
            return Decision.NONE;
        }

        long effectiveEndMs = resolveEffectiveEndMs(durMs);
        long introCeilingMs =
                effectiveEndMs < durMs
                        ? Math.min(durMs - 1000L, effectiveEndMs - 5000L)
                        : (durMs - 1000L);

        // If seamless pre-positioning landed inside or within 5s of an active outro window on a
        // short bonus/preview clip whose duration was unknown prior to prepare, rewind once to
        // 0ms instead of chain-skipping the episode on Tick 1 with 0ms watched.
        if (preSkippedLeadingTargetMs > 0L
                && effectiveEndMs < durMs
                && preSkippedLeadingTargetMs >= introCeilingMs) {
            preSkippedLeadingTargetMs = 0L;
            manualIntroApplied = true;
            if (posMs >= Math.max(1L, introCeilingMs)) {
                return Decision.seek(0L, "");
            }
        }

        // 1. Intro skip: manual SKIP_INTRO takes precedence over community intro[].
        if (manualIntroSec > 0) {
            long targetMs = manualIntroSec * 1000L;
            if (!manualIntroApplied && targetMs < introCeilingMs && posMs < targetMs - 500L) {
                manualIntroApplied = true;
                return Decision.seek(targetMs, "已自动跳过片头 (" + manualIntroSec + "s)");
            }
        } else if (!communityIntroBlocked && !communityIntros.isEmpty()) {
            long maxValidIntroStartMs =
                    durMs >= 15L * 60_000L
                            ? Math.min(12L * 60_000L, (durMs * 35L) / 100L)
                            : (durMs / 2L);
            for (int i = 0; i < communityIntros.size(); i++) {
                if (appliedIntroIndices.contains(i)) continue;
                TmdbService.TimeRange r = communityIntros.get(i);
                if (r == null
                        || r.startMs < 0L
                        || r.startMs > maxValidIntroStartMs
                        || r.endMs <= r.startMs + 1000L
                        || (r.endMs - r.startMs) > 240_000L
                        || r.endMs >= introCeilingMs) continue;
                // Only skip once playback has entered [startMs, endMs), preserving cold opens.
                if (posMs >= r.startMs && posMs < r.endMs - 500L) {
                    appliedIntroIndices.add(i);
                    return Decision.seek(
                            r.endMs, "TheIntroDB 自动跳过片头 (" + Math.round(r.endMs / 1000.0) + "s)");
                }
            }
        }

        // 2. Outro / Credits skip: manual SKIP_OUTRO (remaining duration) vs community credits[]
        //    (absolute millisecond timestamps) are kept strictly distinct.
        if (manualOutroRemainingSec > 0) {
            long remainingMs = manualOutroRemainingSec * 1000L;
            if (!manualOutroApplied
                    && durMs > remainingMs + 5000L
                    && posMs >= durMs - remainingMs) {
                manualOutroApplied = true;
                if (hasNextEpisode && autoNextEnabled) {
                    return Decision.nextEpisode("已自动跳过片尾，切换下一集");
                }
                return Decision.NONE;
            }
        } else if (!communityOutroBlocked && !communityCredits.isEmpty()) {
            for (int i = 0; i < communityCredits.size(); i++) {
                if (appliedCreditIndices.contains(i)) continue;
                TmdbService.TimeRange r = communityCredits.get(i);
                if (r == null || r.startMs <= 0L || r.startMs >= durMs) continue;
                if (r.endMs >= 0L && r.endMs <= r.startMs) continue;
                boolean withinRange =
                        r.endMs < 0L
                                ? (posMs >= r.startMs)
                                : (posMs >= r.startMs && posMs < r.endMs);
                if (!withinRange) continue;
                appliedCreditIndices.add(i);
                // Finite mid-episode credits (ending well before EOF) must NEVER skip the rest of
                // the episode into the next episode, regardless of when playback enters the window.
                boolean reachesEnd = r.endMs < 0L || r.endMs >= durMs - 2000L;
                if (!reachesEnd) {
                    if (r.endMs > posMs + 1000L) {
                        return Decision.seek(
                                r.endMs,
                                "TheIntroDB 已跳过片尾字幕 (" + Math.round(r.endMs / 1000.0) + "s)");
                    }
                    return Decision.NONE;
                }
                if (hasNextEpisode && autoNextEnabled) {
                    return Decision.nextEpisode("TheIntroDB 已到片尾，自动切换下一集");
                }
                return Decision.NONE;
            }
        }

        return Decision.NONE;
    }
}
