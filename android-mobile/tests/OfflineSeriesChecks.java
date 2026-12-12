package com.pilipala.marcomovie;

import java.io.File;
import java.util.*;

public final class OfflineSeriesChecks {
    static int next;

    static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
        System.out.println("PASS: " + message);
    }

    static DownloadManager.Task task(File path, String episode) {
        DownloadManager.Task t = new DownloadManager.Task();
        t.id = "task" + (++next);
        t.site = "site";
        t.videoId = "show";
        t.sourceScope = "subscription";
        t.title = "同名剧";
        t.line = "线路";
        t.episode = episode;
        t.path = path.getAbsolutePath();
        t.state = DownloadManager.DONE;
        return t;
    }

    public static void main(String[] args) throws Exception {
        File path = File.createTempFile("queue", ".ts");
        try {
            DownloadManager.Task a = task(path, "第01集"),
                    b = task(path, "第2集 归来"),
                    c = task(path, "10"),
                    d = task(path, "S02E01"),
                    e = task(path, "第二季第十集"),
                    f = task(path, "花絮"),
                    g = task(path, "幕后");
            List<DownloadManager.Task> shuffled = Arrays.asList(f, d, c, g, e, b, a);
            List<DownloadManager.Task> ordered = Arrays.asList(a, b, c, d, e, f, g);
            check(
                    OfflineSeries.groups(shuffled).equals(Collections.singletonList(ordered)),
                    "stable season, episode, extra order");
            check(
                    OfflineSeries.queue(shuffled, b).equals(ordered) && shuffled.get(0) == f,
                    "play next uses same order without changing store");
            List<DownloadManager.Task> mixed = new ArrayList<>(shuffled);
            DownloadManager.Task same = task(path, a.episode),
                    remake = task(path, a.episode),
                    line = task(path, a.episode),
                    site = task(path, a.episode),
                    active = task(path, "E4"),
                    missing = task(path, "E9");
            same.sourceScope = "another";
            remake.videoId = "remake";
            line.line = "备用";
            site.site = "site2";
            active.state = DownloadManager.RUNNING;
            missing.path += ".missing";
            Collections.addAll(mixed, same, remake, line, site, active, missing);
            check(
                    OfflineSeries.groups(mixed).size() == 5
                            && OfflineSeries.queue(mixed, b).equals(ordered),
                    "no mixed subscription/site/line/remake, missing or incomplete playback");
            DownloadManager.Task one = task(path, "E1"), two = task(path, "E2");
            one.videoId = two.videoId = "";
            check(
                    OfflineSeries.groups(Arrays.asList(one, two)).size() == 2,
                    "no series ID stays separate");
            WatchHistory.Entry old = new WatchHistory.Entry();
            old.id = "dl:" + WatchHistory.sha256Hex(a.title).substring(0, 16);
            old.site = "download";
            old.episode = a.episode;
            old.position = 12345;
            check(
                    MobileDownloads.findTaskForHistoryEntry(shuffled, old) == a
                            && MobileDownloads.findTaskForHistoryEntry(mixed, old) == null,
                    "only unambiguous legacy episode is restored");
            WatchHistory.Entry modern = WatchHistory.cloneEntry(old);
            modern.id = MobileDownloads.downloadBookmarkId(a);
            check(
                    OfflineSeries.bookmarks(mixed, Arrays.asList(modern, old)).get(a.id).position
                            == 12345,
                    "new source-scoped bookmark keeps position");
            modern.episode = "E099";
            check(
                    MobileDownloads.findTaskForHistoryEntry(mixed, modern) == null,
                    "removed episode does not donate its progress");
            DownloadManager.Task persisted = DownloadManager.Task.from(a.json());
            check(
                    OfflineSeries.id(a).equals(OfflineSeries.id(persisted))
                            && persisted.path.equals(a.path),
                    "scope and old media location persist on reload");
        } finally {
            path.delete();
        }
    }
}
