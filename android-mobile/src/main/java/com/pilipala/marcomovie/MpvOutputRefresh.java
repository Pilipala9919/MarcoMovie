package com.pilipala.marcomovie;

import java.util.concurrent.atomic.AtomicBoolean;

/** Fold bursts from the native event thread into one UI job, reading the newest values at delivery. */
final class MpvOutputRefresh implements Runnable {
    interface Poster {
        boolean post(Runnable job);
    }

    private final Poster poster;
    private final Runnable refresh;
    private final AtomicBoolean pending = new AtomicBoolean();

    MpvOutputRefresh(Poster poster, Runnable refresh) {
        this.poster = poster;
        this.refresh = refresh;
    }

    void request() {
        if (pending.compareAndSet(false, true) && !poster.post(this)) pending.set(false);
    }

    @Override
    public void run() {
        // Clear before sampling: changes arriving during refresh must get a follow-up callback.
        pending.set(false);
        refresh.run();
    }
}
