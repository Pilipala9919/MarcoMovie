package com.pilipala.marcomovie;

/** Absolute media clock in milliseconds, never a network speed or a decoder fill level. */
final class HudBuffer {
    private HudBuffer() {}

    static int secondary(int position, int duration, int end, boolean unavailable) {
        if (unavailable || duration <= 0 || position < 0 || position >= duration || end <= position)
            return 0;
        return Math.min(duration, end);
    }

    // Android's progressive HTTP callback includes the portion already played.
    static int percent(int duration, int percent) {
        if (duration <= 0 || percent <= 0 || percent > 100) return 0;
        return (int) ((long) duration * percent / 100L);
    }

    static int cacheEnd(double seconds) {
        if (!(seconds > 0) || Double.isInfinite(seconds)) return 0;
        return (int) Math.min(Integer.MAX_VALUE, Math.round(seconds * 1000.0));
    }
}
