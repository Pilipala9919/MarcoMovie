package com.pilipala.marcomovie;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A view of the download store. Never reorder the live task queue or move media on disk. */
final class OfflineSeries {
    private OfflineSeries() {}

    private static String clean(String raw) {
        return raw == null ? "" : raw.trim();
    }

    static String id(DownloadManager.Task task) {
        if (task == null) return "";
        String site = clean(task.site), video = clean(task.videoId);
        if (site.isEmpty()
                || video.isEmpty()
                || video.equals("0")
                || video.equalsIgnoreCase("null")
                || video.equals(clean(task.title))) {
            return clean(task.id).isEmpty() ? "" : "dl:" + task.id;
        }
        // Old records only have the site key + raw line. Keep them separate from unrelated
        // subscriptions reusing that site key. Never hash just the title for a new bookmark.
        String line = clean(task.line);
        String scope = clean(task.sourceScope);
        String key =
                site.length()
                        + ":"
                        + site
                        + video.length()
                        + ":"
                        + video
                        + line.length()
                        + ":"
                        + line
                        + scope;
        return "dl2:" + WatchHistory.sha256Hex(key).substring(0, 24);
    }

    private static String label(DownloadManager.Task t) {
        String ep = clean(t.episode);
        return ep.isEmpty() ? "正片" : ep;
    }

    private static long rank(DownloadManager.Task t) {
        EpisodeNameCleaner.CleanedEpisode ep =
                EpisodeNameCleaner.clean(t.episode, t.title, Integer.MAX_VALUE);
        if (ep.episodeNumber == Integer.MAX_VALUE) return Long.MAX_VALUE;
        return ((long) ep.seasonNumber << 32) + ep.episodeNumber;
    }

    private static void order(List<DownloadManager.Task> tasks) {
        if (tasks.size() < 2) return;
        Map<DownloadManager.Task, Long> ranks = new IdentityHashMap<>();
        for (DownloadManager.Task t : tasks) ranks.put(t, rank(t));
        // Stable sort: equal episode numbers and unnumbered extras retain enqueue order.
        Collections.sort(tasks, (a, b) -> Long.compare(ranks.get(a), ranks.get(b)));
    }

    static List<List<DownloadManager.Task>> groups(List<DownloadManager.Task> tasks) {
        Map<String, List<DownloadManager.Task>> groups = new LinkedHashMap<>();
        for (DownloadManager.Task task : tasks) {
            if (task.state != DownloadManager.DONE) continue;
            String key = id(task);
            if (key.isEmpty()) key = "unknown:" + groups.size();
            List<DownloadManager.Task> list = groups.get(key);
            if (list == null) {
                list = new ArrayList<>();
                groups.put(key, list);
            }
            list.add(task);
        }
        List<List<DownloadManager.Task>> completed = new ArrayList<>(groups.values());
        Collections.reverse(completed);
        for (List<DownloadManager.Task> list : completed) order(list);
        return completed;
    }

    static List<DownloadManager.Task> queue(
            List<DownloadManager.Task> tasks, DownloadManager.Task selected) {
        String key = id(selected);
        List<DownloadManager.Task> siblings = new ArrayList<>();
        for (DownloadManager.Task task : tasks) {
            if (task.state == DownloadManager.DONE
                    && !key.isEmpty()
                    && key.equals(id(task))
                    && !clean(task.path).isEmpty()
                    && new File(task.path).isFile()) siblings.add(task);
        }
        order(siblings);
        return siblings;
    }

    static DownloadManager.Task resolve(
            List<DownloadManager.Task> tasks, WatchHistory.Entry entry) {
        if (tasks == null || entry == null || !MobileDownloads.DOWNLOAD_SITE_KEY.equals(entry.site))
            return null;
        String target = clean(entry.id), episode = clean(entry.episode);
        if (target.isEmpty()) return null;
        DownloadManager.Task result = null;
        for (DownloadManager.Task t : tasks) {
            if (t == null || t.state != DownloadManager.DONE || clean(t.path).isEmpty()) continue;
            if (target.equals("dl:" + t.id)) return t;
            if (!target.equals(id(t))) {
                String title = clean(t.title);
                if (!target.startsWith("dl:")
                        || title.isEmpty()
                        || !target.equals("dl:" + WatchHistory.sha256Hex(title).substring(0, 16)))
                    continue;
            }
            if (!episode.isEmpty() && !episode.equalsIgnoreCase(label(t))) continue;
            // Legacy title hashes can collide across remakes, sites or duplicate file names.
            if (result != null) return null;
            result = t;
        }
        return result;
    }

    static Map<String, WatchHistory.Entry> bookmarks(
            List<DownloadManager.Task> tasks, List<WatchHistory.Entry> history) {
        Map<String, WatchHistory.Entry> result = new HashMap<>();
        for (WatchHistory.Entry entry : history) {
            DownloadManager.Task matching = resolve(tasks, entry);
            if (matching == null) continue;
            WatchHistory.Entry old = result.get(matching.id);
            if (old == null || old.updated < entry.updated) result.put(matching.id, entry);
        }
        return result;
    }
}
