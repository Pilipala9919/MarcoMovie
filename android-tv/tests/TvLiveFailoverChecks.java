package com.pilipala.marcomovie;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real watchdog and line failover against UI doubles, after a config change dropped the session. */
public final class TvLiveFailoverChecks {
    public static void main(String[] args) throws Exception {
        startupTimeoutSwitchesLine(true);
        startupTimeoutSwitchesLine(false);
        bufferTimeoutReconnects(true);
        bufferTimeoutReconnects(false);
        System.out.println("PASS TV live failover without the activity's live session");
    }

    private static void startupTimeoutSwitchesLine(boolean sessionKept) throws Exception {
        MainActivity a = playing(sessionKept);
        Cms.Episode episode = episode();
        watchdog(a, episode).start();
        a.ui.advance(LiveQualityPolicy.liveStartupTimeout(episode.media));
        check(a.liveOsd.started.equals(Collections.singletonList(1)), "OSD keeps its channel");
        check(
                LiveController.opened.equals(Collections.singletonList("http://line.test/2")),
                "startup timeout opens the next line");
    }

    private static void bufferTimeoutReconnects(boolean sessionKept) throws Exception {
        MainActivity a = playing(sessionKept);
        TvLiveWatchdog watchdog = watchdog(a, episode());
        watchdog.start();
        watchdog.ready();
        watchdog.buffering(true);
        a.ui.advance(LiveRecoveryClock.BUFFER_LIMIT_MS);
        check(a.liveOsd.started.equals(Collections.singletonList(1)), "OSD keeps its channel");
        check(PlaybackController.reconnects == 1, "buffer timeout reconnects the current line");
    }

    private static MainActivity playing(boolean sessionKept) {
        LiveController.opened.clear();
        PlaybackController.reconnects = 0;
        LiveCatalog.Catalog catalog = new LiveCatalog.Catalog();
        LiveCatalog.Group group = new LiveCatalog.Group();
        group.name = "测试";
        for (int i = 1; i <= 2; i++) {
            LiveCatalog.Channel channel = new LiveCatalog.Channel();
            channel.name = "频道 " + i;
            group.channels.add(channel);
        }
        catalog.groups.add(group);
        LiveSession session = new LiveSession(new LiveCatalog.Source(), catalog);
        session.index = 1;
        MainActivity a = new MainActivity();
        a.liveOsd = new TvLiveOsd(session);
        // SourceController.closeEngines clears this field and leaves the player running.
        a.liveSession = sessionKept ? session : null;
        return a;
    }

    private static Cms.Episode episode() throws Exception {
        Cms.Episode episode = new Cms.Episode();
        episode.url = "http://line.test/1";
        episode.media =
                new JSONObject()
                        .put("live", true)
                        .put("_qualityIdx", 0)
                        .put(
                                "qualities",
                                new JSONArray()
                                        .put(new JSONObject().put("url", "http://line.test/1"))
                                        .put(new JSONObject().put("url", "http://line.test/2")));
        return episode;
    }

    private static TvLiveWatchdog watchdog(MainActivity a, Cms.Episode episode) {
        Cms.Site site = new Cms.Site();
        site.key = "live";
        return new TvLiveWatchdog(
                a, a.generation, a.playbackSessionId, site, new Cms.Video(), episode);
    }

    private static void check(boolean result, String label) {
        if (!result) throw new AssertionError(label);
    }
}

final class MainActivity {
    static final class Screen {
        final boolean player = true;
    }

    final Ui ui = new Ui();
    final Screen current = new Screen();
    final android.content.SharedPreferences prefs = null;
    int generation;
    int playbackSessionId;
    LiveSession liveSession;
    TvLiveOsd liveOsd;
    PlayStatus playStatus;
    PlayerChrome playerChrome;

    boolean isTvDevice() {
        return true;
    }

    boolean isFinishing() {
        return false;
    }

    boolean isDestroyed() {
        return false;
    }
}

final class Ui {
    private static final class Timer {
        final Runnable task;
        final long at;

        Timer(Runnable task, long at) {
            this.task = task;
            this.at = at;
        }
    }

    private final List<Timer> timers = new ArrayList<>();

    void post(Runnable task) {
        postDelayed(task, 0L);
    }

    void postDelayed(Runnable task, long delay) {
        timers.add(new Timer(task, android.os.SystemClock.now + delay));
    }

    void removeCallbacks(Runnable task) {
        timers.removeIf(timer -> timer.task == task);
    }

    void advance(long millis) {
        android.os.SystemClock.now += millis;
        ArrayDeque<Timer> due = new ArrayDeque<>();
        do {
            due.clear();
            for (Timer timer : timers) if (timer.at <= android.os.SystemClock.now) due.add(timer);
            if (!due.isEmpty()) {
                timers.remove(due.peek());
                due.peek().task.run();
            }
        } while (!due.isEmpty());
    }
}

final class TvLiveOsd {
    final List<Integer> started = new ArrayList<>();
    private final LiveSession session;

    TvLiveOsd(LiveSession session) {
        this.session = session;
    }

    void status(String message) {}

    void starting(int index) {
        started.add(index);
    }

    void restarting() {
        starting(session.index);
    }
}

final class LiveController {
    static final List<String> opened = new ArrayList<>();

    static void onLiveFailoverAdvanced(MainActivity a, int nextIndex) {}

    static void openLiveLine(
            MainActivity a, Cms.Site site, Cms.Video video, Cms.Episode episode, String url) {
        opened.add(url);
    }

    static void playEmbyLiveAsync(
            MainActivity a, Cms.Site site, Cms.Video video, Cms.Episode episode, String url) {}
}

final class PlayStatus {
    void setText(String text) {}
}

final class PlayerChrome {
    void resetLoadingSpeedSession() {}

    void setLoadingStatus(String text, String detail) {}
}
