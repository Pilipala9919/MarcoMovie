package com.pilipala.marcomovie;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Live TV source/group/channel browsing, HD multi-source aggregation, udpxy multicast rewrite, Emby
 * Live TV, XMLTV EPG/Catchup, numeric keypad overlay, and remote key bindings.
 */
final class LiveController {
    private static final long CATALOG_CACHE_TTL_MS = 30L * 60L * 1000L;
    private static final long CATALOG_SOFT_REVALIDATE_MS = 10L * 60L * 1000L;
    private static final long DISK_SNAPSHOT_MAX_AGE_MS = 7L * 24L * 3600L * 1000L;
    private static final long PREWARM_DISK_FRESH_MS = 2L * 3600L * 1000L;
    private static final int SNAPSHOT_MAX_CHANNELS = 4000;
    private static final String SNAPSHOT_DIR_NAME = "live_catalog_snapshots_v1";

    private static final AtomicInteger LIVE_THREAD_SEQ = new AtomicInteger(1);
    static final ThreadPoolExecutor LIVE_EXECUTOR = buildDaemonPool(2, 3, "live-catalog-");
    private static final ThreadPoolExecutor EPG_EXECUTOR = buildDaemonPool(1, 1, "live-epg-");
    private static final AtomicInteger CATALOG_REVISION = new AtomicInteger(1);
    private static final AtomicBoolean PREWARM_IN_FLIGHT = new AtomicBoolean(false);
    private static volatile File lastSnapshotDir;

    private static ThreadPoolExecutor buildDaemonPool(int core, int max, final String prefix) {
        ThreadPoolExecutor exec =
                new ThreadPoolExecutor(
                        core,
                        max,
                        30L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<Runnable>(),
                        new ThreadFactory() {
                            @Override
                            public Thread newThread(Runnable r) {
                                Thread t =
                                        new Thread(r, prefix + LIVE_THREAD_SEQ.getAndIncrement());
                                t.setDaemon(true);
                                return t;
                            }
                        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    interface CatalogWaveListener {
        void onCatalogWave(LiveCatalog.Catalog catalog, boolean isFinal);
    }

    static final class PreviewTarget {
        final LiveCatalog.Stream stream;
        final String resolvedUrl;
        final boolean blockedByMissingUdpxy;

        PreviewTarget(
                LiveCatalog.Stream stream, String resolvedUrl, boolean blockedByMissingUdpxy) {
            this.stream = stream;
            this.resolvedUrl = resolvedUrl;
            this.blockedByMissingUdpxy = blockedByMissingUdpxy;
        }
    }

    private static final java.util.Map<String, CachedCatalog> CATALOG_CACHE =
            new java.util.LinkedHashMap<String, CachedCatalog>(12, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, CachedCatalog> eldest) {
                    return size() > 8;
                }
            };

    private static final class CachedCatalog {
        final LiveCatalog.Catalog catalog;
        volatile LiveEpgService.Guide guide;
        final long loadedAtMs;

        CachedCatalog(LiveCatalog.Catalog catalog, LiveEpgService.Guide guide, long loadedAtMs) {
            this.catalog = catalog;
            this.guide = guide;
            this.loadedAtMs = loadedAtMs;
        }
    }

    private LiveController() {}

    static final int MAX_MERGED_LIVE_SOURCES = 16;

    static int catalogRevision() {
        return CATALOG_REVISION.get();
    }

    static void initSnapshotDir(android.content.Context ctx) {
        if (ctx == null || lastSnapshotDir != null) return;
        try {
            File cacheBase = ctx.getCacheDir();
            if (cacheBase != null) {
                lastSnapshotDir = new File(cacheBase, SNAPSHOT_DIR_NAME);
            }
        } catch (Throwable ignored) {
        }
    }

    static void clearCatalogCache() {
        clearCatalogCache(null);
    }

    static void clearCatalogCache(android.content.Context ctx) {
        synchronized (CATALOG_CACHE) {
            CATALOG_CACHE.clear();
        }
        LiveEpgService.clearCache();
        LiveQualityPolicy.clearCanonicalNameCache();
        CATALOG_REVISION.incrementAndGet();
        File targetDir = lastSnapshotDir;
        if (targetDir == null && ctx != null) {
            try {
                File cacheBase = ctx.getCacheDir();
                if (cacheBase != null) {
                    targetDir = new File(cacheBase, SNAPSHOT_DIR_NAME);
                }
            } catch (Throwable ignored) {
            }
        }
        final File dir = targetDir;
        if (dir != null) {
            LIVE_EXECUTOR.execute(() -> deleteSnapshotFiles(dir));
        }
    }

    static void clearPrivateMemoryCaches() {
        synchronized (CATALOG_CACHE) {
            java.util.Iterator<String> it = CATALOG_CACHE.keySet().iterator();
            while (it.hasNext()) {
                String k = it.next();
                if (k != null && k.startsWith("priv|")) {
                    it.remove();
                }
            }
        }
        LiveEpgService.clearCache();
        LiveQualityPolicy.clearCanonicalNameCache();
    }

    private static void deleteSnapshotFiles(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            try {
                if (f != null && f.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static String singleSourceFingerprint(LiveCatalog.Source s) {
        if (s == null) return "";
        String url = s.url != null ? s.url : "";
        String pluginKey = s.plugin != null && s.plugin.key != null ? s.plugin.key : "";
        String name = s.name != null ? s.name : "";
        String origin = s.origin != null ? s.origin : "";
        String inlineSig = "";
        if (s.inline != null) {
            String h = sha256Hex(s.inline.toString());
            inlineSig = h.length() > 16 ? h.substring(0, 16) : h;
        }
        return url + "@" + pluginKey + "@" + name + "@" + origin + "@" + inlineSig;
    }

    static String sourceFingerprint(MainActivity a, LiveCatalog.Source source) {
        if (source == null) return "";
        String url = source.url != null ? source.url : "";
        if (LiveQualityPolicy.MERGED_SOURCE_URL.equals(url)) {
            List<LiveCatalog.Source> raw = rawSourcesFor(a);
            StringBuilder sb = new StringBuilder(url);
            int cap = Math.min(raw.size(), MAX_MERGED_LIVE_SOURCES);
            for (int i = 0; i < cap; i++) {
                LiveCatalog.Source item = raw.get(i);
                if (item == null) continue;
                sb.append('|').append(singleSourceFingerprint(item));
            }
            return sb.toString();
        }
        return singleSourceFingerprint(source);
    }

    private static String catalogCacheKey(MainActivity a, LiveCatalog.Source source) {
        String mode = a != null && a.privateMode ? "priv" : "pub";
        String fp = sourceFingerprint(a, source);
        String udpxy =
                a != null && a.prefs != null ? a.prefs.getString(Prefs.LIVE_UDPXY_URL, "") : "";
        boolean preferHq =
                a == null || a.prefs == null || a.prefs.getBoolean(Prefs.LIVE_HIGH_QUALITY, true);
        boolean mergeSameName =
                a == null || a.prefs == null || a.prefs.getBoolean(Prefs.LIVE_MERGE_SOURCES, true);
        return mode + "|" + fp + "|" + udpxy + "|" + preferHq + "|" + mergeSameName;
    }

    static LiveCatalog.Catalog peekCachedCatalog(MainActivity a, LiveCatalog.Source source) {
        if (source == null) return null;
        String key = catalogCacheKey(a, source);
        synchronized (CATALOG_CACHE) {
            CachedCatalog entry = CATALOG_CACHE.get(key);
            if (entry != null
                    && (System.currentTimeMillis() - entry.loadedAtMs) <= CATALOG_CACHE_TTL_MS) {
                return entry.catalog;
            }
        }
        return null;
    }

    static boolean isCachedCatalogSoftFresh(MainActivity a, LiveCatalog.Source source) {
        if (source == null) return false;
        String key = catalogCacheKey(a, source);
        synchronized (CATALOG_CACHE) {
            CachedCatalog entry = CATALOG_CACHE.get(key);
            return entry != null
                    && (System.currentTimeMillis() - entry.loadedAtMs)
                            <= CATALOG_SOFT_REVALIDATE_MS;
        }
    }

    private static File snapshotDir(MainActivity a) {
        if (a == null || a.privateMode) return null;
        try {
            File base = a.getCacheDir();
            if (base == null) return null;
            File dir = new File(base, SNAPSHOT_DIR_NAME);
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            lastSnapshotDir = dir;
            return dir;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                int v = b & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    static LiveCatalog.Catalog readDiskSnapshot(MainActivity a, LiveCatalog.Source source) {
        File file = snapshotFileFor(a, source);
        if (file == null || !file.isFile()) return null;
        long modified = file.lastModified();
        long now = System.currentTimeMillis();
        if (modified > 0 && (now - modified) > DISK_SNAPSHOT_MAX_AGE_MS) {
            return null;
        }
        try (FileInputStream fis = new FileInputStream(file);
                GZIPInputStream gis = new GZIPInputStream(fis);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = gis.read(buf)) != -1) {
                if (out.size() + n > LiveCatalog.MAX_BYTES) return null;
                out.write(buf, 0, n);
            }
            String json = new String(out.toByteArray(), StandardCharsets.UTF_8);
            LiveCatalog.Catalog cat = LiveCatalog.fromSnapshotJson(json);
            if (cat != null && cat.channelCount() > 0) {
                LiveEpgService.Guide warmGuide = applyCachedEpgIfPresent(a, cat);
                String key = catalogCacheKey(a, source);
                synchronized (CATALOG_CACHE) {
                    if (!CATALOG_CACHE.containsKey(key)) {
                        CATALOG_CACHE.put(
                                key,
                                new CachedCatalog(cat, warmGuide, modified > 0 ? modified : now));
                    }
                }
                return cat;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static File snapshotFileFor(MainActivity a, LiveCatalog.Source source) {
        if (a == null || source == null || a.privateMode) return null;
        File dir = snapshotDir(a);
        if (dir == null) return null;
        String hash = sha256Hex(catalogCacheKey(a, source));
        return new File(dir, hash + ".json.gz");
    }

    private static void writeDiskSnapshotJson(
            MainActivity a, LiveCatalog.Source source, String json) {
        if (a == null || source == null || json == null || json.isEmpty() || a.privateMode) {
            return;
        }
        File target = snapshotFileFor(a, source);
        if (target == null) return;
        File dir = target.getParentFile();
        File tmp = new File(dir, target.getName() + ".tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp);
                    GZIPOutputStream gos = new GZIPOutputStream(fos)) {
                gos.write(json.getBytes(StandardCharsets.UTF_8));
                gos.finish();
            }
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(target);
            pruneSnapshotDir(dir);
        } catch (Throwable ignored) {
            try {
                if (tmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            } catch (Throwable ignored2) {
            }
        }
    }

    private static void pruneSnapshotDir(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null || files.length <= 8) return;
        java.util.Arrays.sort(
                files, (f1, f2) -> Long.compare(f2.lastModified(), f1.lastModified()));
        for (int i = 8; i < files.length; i++) {
            try {
                //noinspection ResultOfMethodCallIgnored
                files[i].delete();
            } catch (Throwable ignored) {
            }
        }
    }

    static List<LiveCatalog.Source> allSourcesFor(MainActivity a) {
        if (a == null) return java.util.Collections.emptyList();
        String raw = a.config != null ? a.config.raw : "";
        String origin =
                a.config != null && a.config.origin != null && !a.config.origin.isEmpty()
                        ? a.config.origin
                        : a.configOrigin;
        String customJson = a.prefs != null ? a.prefs.getString(Prefs.LIVE_SOURCES_JSON, "") : "";
        String customUrl = a.prefs != null ? a.prefs.getString(Prefs.LIVE_URL, "") : "";
        String customName = a.prefs != null ? a.prefs.getString(Prefs.LIVE_NAME, "自定义直播源") : "";
        String overridesJson =
                a.prefs != null ? a.prefs.getString(Prefs.LIVE_SOURCE_OVERRIDES_JSON, "") : "";
        java.util.Map<String, LiveQualityPolicy.LiveSourceOverride> overrides =
                LiveQualityPolicy.parseLiveSourceOverrides(overridesJson);

        List<LiveCatalog.Source> out = new java.util.ArrayList<>();
        if (a.config != null && a.config.sites != null) {
            java.util.Set<String> seenEmby = new java.util.HashSet<>();
            for (Cms.Site site : a.config.sites) {
                if (site == null
                        || site.api == null
                        || !site.api.startsWith(MobileEmbyLibrary.PREFIX)) continue;
                String acct = site.api.substring(MobileEmbyLibrary.PREFIX.length()).trim();
                if (acct.isEmpty() || !seenEmby.add(acct)) continue;
                LiveCatalog.Source embyLive = new LiveCatalog.Source();
                embyLive.name =
                        (site.name == null || site.name.trim().isEmpty()
                                        ? "Emby"
                                        : site.name.trim())
                                + " · 直播";
                embyLive.url = MobileEmbyLibrary.LIVE_CATALOG_PREFIX + acct;
                embyLive.rawUrl = embyLive.url;
                embyLive.origin = embyLive.url;
                embyLive.sourceId = "emby:" + embyLive.url;
                applyBuiltinLiveOverride(embyLive, overrides.get(embyLive.sourceId));
                out.add(embyLive);
            }
        }

        List<LiveQualityPolicy.CustomLiveSource> customs =
                LiveQualityPolicy.parseCustomSources(customJson, customUrl, customName);
        for (LiveQualityPolicy.CustomLiveSource item : customs) {
            if (item.url.isEmpty()) continue;
            LiveCatalog.Source custom = new LiveCatalog.Source();
            custom.name = item.name.isEmpty() ? "自定义直播源" : item.name;
            custom.url = item.url;
            custom.rawUrl = item.url;
            custom.origin = item.url;
            custom.sourceId = "custom:" + item.url;
            custom.custom = true;
            custom.enabled = item.enabled;
            custom.headers.put("User-Agent", Cms.USER_AGENT);
            out.add(custom);
        }

        if (raw != null && !raw.isEmpty()) {
            try {
                List<LiveCatalog.Source> builtins = LiveCatalog.sources(raw, origin);
                for (int i = 0; i < builtins.size(); i++) {
                    LiveCatalog.Source s = builtins.get(i);
                    if (s == null) continue;
                    if (s.sourceId == null || s.sourceId.isEmpty()) {
                        s.rawUrl = s.url == null ? "" : s.url;
                        s.sourceId =
                                LiveQualityPolicy.builtinLiveSourceId(
                                        s.origin,
                                        s.rawUrl,
                                        s.plugin != null ? s.plugin.key : "",
                                        s.name,
                                        i);
                    }
                    applyBuiltinLiveOverride(s, overrides.get(s.sourceId));
                    out.add(s);
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static void applyBuiltinLiveOverride(
            LiveCatalog.Source src, LiveQualityPolicy.LiveSourceOverride ov) {
        if (src == null || ov == null) return;
        if (ov.enabled != null) {
            src.enabled = ov.enabled.booleanValue();
        }
        if (!ov.name.isEmpty()) {
            src.name = ov.name;
        }
        if (!ov.url.isEmpty() && src.inline == null && src.plugin == null) {
            src.url = ov.url;
        }
    }

    static List<LiveCatalog.Source> rawSourcesFor(MainActivity a) {
        List<LiveCatalog.Source> all = allSourcesFor(a);
        if (all.isEmpty()) return all;
        List<LiveCatalog.Source> active = new java.util.ArrayList<>(all.size());
        for (LiveCatalog.Source s : all) {
            if (s != null && s.enabled) {
                active.add(s);
            }
        }
        return active;
    }

    static List<LiveCatalog.Source> sourcesFor(MainActivity a) {
        List<LiveCatalog.Source> base = rawSourcesFor(a);
        if (base.size() <= 1
                || a.prefs == null
                || !a.prefs.getBoolean(Prefs.LIVE_MERGE_SOURCES, true)) {
            return base;
        }
        List<LiveCatalog.Source> out = new java.util.ArrayList<>(base.size() + 1);
        LiveCatalog.Source merged = new LiveCatalog.Source();
        merged.name = LiveQualityPolicy.MERGED_SOURCE_NAME;
        merged.url = LiveQualityPolicy.MERGED_SOURCE_URL;
        merged.origin = LiveQualityPolicy.MERGED_SOURCE_URL;
        out.add(merged);
        out.addAll(base);
        return out;
    }

    static String[] streamLabelsFor(MainActivity a, LiveCatalog.Channel channel) {
        if (channel == null || channel.streams.isEmpty()) return new String[0];
        String udpxy =
                a != null && a.prefs != null ? a.prefs.getString(Prefs.LIVE_UDPXY_URL, "") : "";
        java.util.Map<String, LiveQualityPolicy.Metrics> metrics =
                LiveQualityPolicy.parseMetrics(
                        a != null && a.prefs != null
                                ? a.prefs.getString(Prefs.LIVE_STREAM_METRICS, "")
                                : "");
        String[] names = new String[channel.streams.size()];
        for (int n = 0; n < names.length; n++) {
            names[n] =
                    LiveQualityPolicy.formatStreamDisplayLabel(
                            n, channel.streams.get(n), udpxy, metrics);
        }
        return names;
    }

    static void liveSources(MainActivity a) {
        a.renderPage("直播", "LIVE TV");
        LinearLayout actions = a.row();
        a.addButton(
                actions,
                a.button(
                        "＋ 导入直播源 (M3U / TXT / JSON)",
                        "live-import",
                        () -> SourceController.showLiveImportDialog(a)));
        a.body.addView(actions);
        a.gap(a.body, 10);
        try {
            List<LiveCatalog.Source> sources = sourcesFor(a);
            if (sources.isEmpty()) {
                a.paragraph("当前没有直播频道列表。可点击上方「＋ 导入直播源」导入 M3U、TXT 或 JSON 直播源。");
                return;
            }
            int cols = 3;
            LinearLayout row = null;
            for (int i = 0; i < sources.size(); i++) {
                if (i % cols == 0) {
                    row = a.row();
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                    rlp.bottomMargin = a.dp(10);
                    a.body.addView(row, rlp);
                }
                LiveCatalog.Source source = sources.get(i);
                TextView btn =
                        a.button(
                                source.name,
                                "live-source:" + source.name,
                                () ->
                                        a.open(
                                                new MainActivity.Screen(
                                                        () -> liveGroups(a, source)),
                                                true));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1f);
                if (i % cols != cols - 1) blp.rightMargin = a.dp(10);
                row.addView(btn, blp);
            }
        } catch (Exception e) {
            AppLog.w("LiveController", "parse live sources failed", e);
            a.paragraph("无法读取直播配置。");
        }
    }

    static void liveGroups(MainActivity a, LiveCatalog.Source source) {
        a.renderPage(source.name, "LIVE CHANNELS");
        a.load(
                "读取频道分组…",
                () -> loadCatalog(a, source),
                catalog -> {
                    a.liveSession = new LiveSession(source, catalog);
                    a.paragraph(catalog.channelCount() + " 个频道 · 选择分组");
                    int cols = 4;
                    LinearLayout row = null;
                    for (int i = 0; i < catalog.groups.size(); i++) {
                        if (i % cols == 0) {
                            row = a.row();
                            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                            rlp.bottomMargin = a.dp(10);
                            a.body.addView(row, rlp);
                        }
                        LiveCatalog.Group group = catalog.groups.get(i);
                        TextView btn =
                                a.button(
                                        group.name + "  ·  " + group.channels.size(),
                                        "group:" + group.name,
                                        () ->
                                                a.open(
                                                        new MainActivity.Screen(
                                                                () ->
                                                                        liveChannels(
                                                                                a, source, group,
                                                                                0)),
                                                        true));
                        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1f);
                        if (i % cols != cols - 1) blp.rightMargin = a.dp(10);
                        row.addView(btn, blp);
                    }
                });
    }

    private static LiveCatalog.Catalog loadSingleCatalog(MainActivity a, LiveCatalog.Source source)
            throws Exception {
        if (source != null
                && source.url != null
                && source.url.startsWith(MobileEmbyLibrary.LIVE_CATALOG_PREFIX)) {
            return loadEmbyLiveCatalog(a, source.url);
        }
        LiveCatalog.Source effective = source.copy();
        if (effective.plugin != null || effective.isLocalProxy()) {
            if (!a.prefs.getBoolean(Prefs.EXPERIMENTAL_CSP, true))
                throw new IOException("请先启用来源扩展");
            a.ensureProxy(a.config);
            if (effective.plugin == null) effective.url = LocalProxy.rewrite(effective.url);
        }
        return LiveCatalog.load(effective, (site, url) -> a.engine(site).liveContent(url));
    }

    private static LiveCatalog.Catalog loadEmbyLiveCatalog(MainActivity a, String catalogUrl)
            throws Exception {
        String acct = MobileEmbyLibrary.parseLiveAccount(catalogUrl);
        if (acct.isEmpty()) throw new IOException("Emby 直播账户标识无效");
        MobileEmbyLibrary lib = MobileEmbyAccounts.open(a, MobileEmbyLibrary.PREFIX + acct);
        org.json.JSONArray rows = lib.liveChannels();
        if (rows.length() == 0) throw new IOException("该 Emby 服务器未配置电视直播频道");
        LiveCatalog.Catalog cat = new LiveCatalog.Catalog();
        cat.origin = catalogUrl;
        java.util.Map<String, LiveCatalog.Group> groupMap = new java.util.LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            org.json.JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            LiveCatalog.Channel ch = new LiveCatalog.Channel();
            ch.id = row.optString("id", "");
            ch.name = row.optString("name", "频道 " + (i + 1));
            ch.logo = row.optString("logo", "");
            String epg = row.optString("epg", "").trim();
            if (!epg.isEmpty()) ch.options.put("epg", epg);
            String num = row.optString("number", "").trim();
            if (!num.isEmpty()) ch.options.put("number", num);
            LiveCatalog.Stream s = new LiveCatalog.Stream();
            s.url = row.optString("url", "");
            s.label = "Emby直连";
            if (s.url.isEmpty()) continue;
            ch.streams.add(s);
            String rawGroup = row.optString("group", "").trim();
            String canon = LiveQualityPolicy.canonicalChannelName(ch.name);
            String grpName =
                    LiveQualityPolicy.standardGroupForChannel(
                            canon, rawGroup.isEmpty() ? "Emby 直播" : rawGroup);
            LiveCatalog.Group grp = groupMap.get(grpName);
            if (grp == null) {
                grp = new LiveCatalog.Group();
                grp.name = grpName;
                groupMap.put(grpName, grp);
            }
            grp.channels.add(ch);
        }
        cat.groups.addAll(groupMap.values());
        if (cat.channelCount() == 0) throw new IOException("未能读取到有效的 Emby 直播频道");
        return cat;
    }

    static LiveCatalog.Catalog loadCatalog(MainActivity a, LiveCatalog.Source source)
            throws Exception {
        return loadCatalog(a, source, false);
    }

    static LiveCatalog.Catalog loadCatalog(
            MainActivity a, LiveCatalog.Source source, boolean forceRefresh) throws Exception {
        return loadCatalogProgressive(a, source, forceRefresh, null);
    }

    /**
     * Progressive two-wave Live TV catalog loader:
     *
     * <ol>
     *   <li>Returns immediately from RAM cache (0 ms) or hydrates GZIP disk snapshot (&lt;40 ms) as
     *       an instant first wave before revalidating over the network.
     *   <li>For merged multi-source lists, delivers Wave 1 as soon as the fastest live source(s)
     *       finish (+650 ms sibling-coalesce window) so one slow/dead subscription never blocks
     *       entry for 8.5 s, and cancels stragglers cleanly at 4.5 s via per-worker {@link
     *       RequestScope}.
     *   <li>Decouples XMLTV EPG downloads completely from interactive channel-list display
     *       (applying warm cached EPG in &lt;1 ms and enriching asynchronously on {@link
     *       #EPG_EXECUTOR}).
     * </ol>
     */
    static LiveCatalog.Catalog loadCatalogProgressive(
            final MainActivity a,
            final LiveCatalog.Source source,
            final boolean forceRefresh,
            final CatalogWaveListener waveListener)
            throws Exception {
        if (source == null) throw new IOException("未选择直播源");
        LiveCatalog.Catalog diskWave = null;
        if (!forceRefresh) {
            LiveCatalog.Catalog cached = peekCachedCatalog(a, source);
            if (cached != null) {
                if (waveListener != null) waveListener.onCatalogWave(cached, true);
                return cached;
            }
            diskWave = readDiskSnapshot(a, source);
            if (diskWave != null && waveListener != null) {
                waveListener.onCatalogWave(diskWave, false);
            }
        }
        final String udpxy = a.prefs != null ? a.prefs.getString(Prefs.LIVE_UDPXY_URL, "") : "";
        final boolean preferHq =
                a.prefs == null || a.prefs.getBoolean(Prefs.LIVE_HIGH_QUALITY, true);
        final boolean hasIpv6 = LiveQualityPolicy.hasGlobalIpv6Connectivity();
        final java.util.Map<String, LiveQualityPolicy.Metrics> metrics =
                LiveQualityPolicy.parseMetrics(
                        a.prefs != null ? a.prefs.getString(Prefs.LIVE_STREAM_METRICS, "") : "");
        try {
            if (LiveQualityPolicy.MERGED_SOURCE_URL.equals(source.url)) {
                final List<LiveCatalog.Source> all = rawSourcesFor(a);
                final int cap = Math.min(all.size(), MAX_MERGED_LIVE_SOURCES);
                if (cap == 0) throw new IOException("当前没有可用的直播源");
                final LiveCatalog.Catalog[] results = new LiveCatalog.Catalog[cap];
                final Exception[] firstError = {null};
                final RequestScope[] scopes = new RequestScope[cap];
                final Object monitor = new Object();
                final int[] finishedCount = {0};
                final int[] successCount = {0};
                final long[] firstSuccessAtMs = {0L};

                for (int i = 0; i < cap; i++) {
                    final int idx = i;
                    final LiveCatalog.Source item = all.get(i);
                    final RequestScope workerScope = new RequestScope();
                    scopes[i] = workerScope;
                    Thread worker =
                            new Thread(
                                    () -> {
                                        LiveCatalog.Catalog cat = null;
                                        Exception err = null;
                                        try {
                                            cat =
                                                    workerScope.call(
                                                            () -> {
                                                                LiveCatalog.Source bounded =
                                                                        item.copy();
                                                                bounded.timeoutMs =
                                                                        Math.min(
                                                                                bounded.timeoutMs,
                                                                                4500);
                                                                return loadSingleCatalog(
                                                                        a, bounded);
                                                            });
                                        } catch (Exception ex) {
                                            err = ex;
                                        }
                                        synchronized (monitor) {
                                            if (cat != null && cat.channelCount() > 0) {
                                                results[idx] = cat;
                                                successCount[0]++;
                                                if (firstSuccessAtMs[0] == 0L) {
                                                    firstSuccessAtMs[0] =
                                                            System.currentTimeMillis();
                                                }
                                            } else if (err != null && firstError[0] == null) {
                                                firstError[0] = err;
                                            }
                                            finishedCount[0]++;
                                            monitor.notifyAll();
                                        }
                                    },
                                    "live-merge-" + i);
                    worker.setDaemon(true);
                    worker.start();
                }

                final long hardDeadlineMs = System.currentTimeMillis() + 4600L;
                boolean emittedFirstWave = false;
                try {
                    while (true) {
                        boolean emitWaveNow = false;
                        boolean allDone;
                        synchronized (monitor) {
                            long now = System.currentTimeMillis();
                            allDone = finishedCount[0] >= cap || now >= hardDeadlineMs;
                            if (!allDone) {
                                if (!emittedFirstWave
                                        && waveListener != null
                                        && diskWave == null
                                        && successCount[0] > 0) {
                                    long sinceFirst = now - firstSuccessAtMs[0];
                                    if (sinceFirst >= 650L) {
                                        emitWaveNow = true;
                                    } else {
                                        long waitMs =
                                                Math.min(650L - sinceFirst, hardDeadlineMs - now);
                                        if (waitMs > 0) {
                                            monitor.wait(waitMs);
                                        }
                                        continue;
                                    }
                                } else {
                                    long waitMs = hardDeadlineMs - now;
                                    if (waitMs > 0) {
                                        monitor.wait(Math.min(waitMs, 400L));
                                    }
                                    continue;
                                }
                            }
                        }
                        if (emitWaveNow && !allDone) {
                            emittedFirstWave = true;
                            List<LiveQualityPolicy.NamedCatalog> partial =
                                    collectNamedCatalogs(all, results, cap, monitor);
                            if (!partial.isEmpty()) {
                                LiveCatalog.Catalog waveCat =
                                        LiveQualityPolicy.mergeCatalogs(
                                                partial, udpxy, hasIpv6, metrics, preferHq);
                                applyCachedEpgIfPresent(a, waveCat);
                                waveListener.onCatalogWave(waveCat, false);
                            }
                            continue;
                        }
                        break;
                    }
                } finally {
                    for (RequestScope sc : scopes) {
                        if (sc != null) sc.cancel();
                    }
                }

                List<LiveQualityPolicy.NamedCatalog> loaded =
                        collectNamedCatalogs(all, results, cap, monitor);
                if (loaded.isEmpty()) {
                    if (diskWave != null) {
                        if (waveListener != null) waveListener.onCatalogWave(diskWave, true);
                        return diskWave;
                    }
                    if (firstError[0] != null) throw firstError[0];
                    throw new IOException("未能从任何直播源读取到有效频道");
                }
                LiveCatalog.Catalog merged =
                        LiveQualityPolicy.mergeCatalogs(loaded, udpxy, hasIpv6, metrics, preferHq);
                LiveEpgService.Guide warmGuide = applyCachedEpgIfPresent(a, merged);
                storeCatalogCacheAndSnapshot(a, source, merged, warmGuide);
                if (waveListener != null) waveListener.onCatalogWave(merged, true);
                return merged;
            }

            LiveCatalog.Source boundedSingle = source.copy();
            boundedSingle.timeoutMs = Math.min(boundedSingle.timeoutMs, 6500);
            LiveCatalog.Catalog single = loadSingleCatalog(a, boundedSingle);
            boolean mergeSameName =
                    a.prefs == null || a.prefs.getBoolean(Prefs.LIVE_MERGE_SOURCES, true);
            if (mergeSameName) {
                single =
                        LiveQualityPolicy.mergeChannelsInCatalog(
                                single, udpxy, hasIpv6, metrics, preferHq);
            } else {
                LiveQualityPolicy.rankCatalogInPlace(single, udpxy, hasIpv6, metrics, preferHq);
            }
            LiveEpgService.Guide warmGuide = applyCachedEpgIfPresent(a, single);
            storeCatalogCacheAndSnapshot(a, source, single, warmGuide);
            if (waveListener != null) waveListener.onCatalogWave(single, true);
            return single;
        } catch (Exception netErr) {
            if (diskWave != null) {
                if (waveListener != null) waveListener.onCatalogWave(diskWave, true);
                return diskWave;
            }
            throw netErr;
        }
    }

    private static List<LiveQualityPolicy.NamedCatalog> collectNamedCatalogs(
            List<LiveCatalog.Source> all, LiveCatalog.Catalog[] results, int cap, Object monitor) {
        List<LiveQualityPolicy.NamedCatalog> out = new java.util.ArrayList<>(cap);
        synchronized (monitor) {
            for (int i = 0; i < cap; i++) {
                if (results[i] != null && results[i].channelCount() > 0) {
                    out.add(new LiveQualityPolicy.NamedCatalog(all.get(i).name, results[i]));
                }
            }
        }
        return out;
    }

    private static void storeCatalogCacheAndSnapshot(
            final MainActivity a,
            final LiveCatalog.Source source,
            final LiveCatalog.Catalog catalog,
            final LiveEpgService.Guide guide) {
        final String snapshotJson =
                (a != null && !a.privateMode && catalog != null && catalog.channelCount() > 0)
                        ? LiveCatalog.toSnapshotJson(catalog, SNAPSHOT_MAX_CHANNELS)
                        : "";
        String key = catalogCacheKey(a, source);
        synchronized (CATALOG_CACHE) {
            CATALOG_CACHE.put(key, new CachedCatalog(catalog, guide, System.currentTimeMillis()));
        }
        if (!snapshotJson.isEmpty()) {
            LIVE_EXECUTOR.execute(() -> writeDiskSnapshotJson(a, source, snapshotJson));
        }
    }

    private static LiveEpgService.Guide applyCachedEpgIfPresent(
            MainActivity a, LiveCatalog.Catalog catalog) {
        if (catalog == null || catalog.channelCount() == 0) return null;
        String userEpg =
                a != null && a.prefs != null ? a.prefs.getString(Prefs.LIVE_EPG_URL, "") : "";
        String epgUrl = LiveEpgService.firstEpgUrl(catalog, userEpg);
        if (epgUrl.isEmpty()) return null;
        long now = System.currentTimeMillis();
        LiveEpgService.Guide cached = LiveEpgService.peekCached(epgUrl, now);
        if (cached != null && !cached.isEmpty()) {
            LiveEpgService.applyGuideToCatalog(catalog, cached, now);
            if (a != null && a.liveSession != null && a.liveSession.catalog == catalog) {
                a.liveSession.epgGuide = cached;
            }
            return cached;
        }
        return null;
    }

    /**
     * Asynchronously downloads &amp; applies XMLTV EPG metadata on a dedicated single-thread
     * background worker so channel browsing and preview startup are NEVER blocked by EPG servers.
     */
    static void enrichCatalogWithEpgAsync(
            final MainActivity a,
            final LiveCatalog.Source source,
            final LiveCatalog.Catalog catalog,
            final Runnable onUiUpdated) {
        if (a == null || catalog == null || catalog.channelCount() == 0) return;
        final String userEpg = a.prefs != null ? a.prefs.getString(Prefs.LIVE_EPG_URL, "") : "";
        final String epgUrl = LiveEpgService.firstEpgUrl(catalog, userEpg);
        if (epgUrl.isEmpty()) return;
        long now = System.currentTimeMillis();
        final LiveEpgService.Guide warmGuide = LiveEpgService.peekCached(epgUrl, now);
        if (warmGuide != null) {
            if (!warmGuide.isEmpty()) {
                if (source != null) {
                    String key = catalogCacheKey(a, source);
                    synchronized (CATALOG_CACHE) {
                        CachedCatalog hit = CATALOG_CACHE.get(key);
                        if (hit != null && hit.catalog == catalog) {
                            hit.guide = warmGuide;
                        }
                    }
                }
                Runnable applyWarm =
                        () -> {
                            if (a.isFinishing()) return;
                            LiveEpgService.applyGuideToCatalog(
                                    catalog, warmGuide, System.currentTimeMillis());
                            if (a.liveSession != null && a.liveSession.catalog == catalog) {
                                a.liveSession.epgGuide = warmGuide;
                            }
                            if (onUiUpdated != null) onUiUpdated.run();
                        };
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    applyWarm.run();
                } else {
                    a.ui.post(applyWarm);
                }
            }
            return;
        }
        if (LiveEpgService.isRecentlyFailed(epgUrl, now)) {
            return;
        }
        EPG_EXECUTOR.execute(
                () -> {
                    try {
                        long fetchNow = System.currentTimeMillis();
                        final LiveEpgService.Guide guide =
                                LiveEpgService.loadWithCooldown(epgUrl, fetchNow);
                        if (guide == null || guide.isEmpty() || a.isFinishing()) return;
                        if (source != null) {
                            String key = catalogCacheKey(a, source);
                            synchronized (CATALOG_CACHE) {
                                CachedCatalog hit = CATALOG_CACHE.get(key);
                                if (hit != null && hit.catalog == catalog) {
                                    hit.guide = guide;
                                }
                            }
                        }
                        a.ui.post(
                                () -> {
                                    if (a.isFinishing()) return;
                                    LiveEpgService.applyGuideToCatalog(
                                            catalog, guide, System.currentTimeMillis());
                                    if (a.liveSession != null && a.liveSession.catalog == catalog) {
                                        a.liveSession.epgGuide = guide;
                                    }
                                    if (onUiUpdated != null) onUiUpdated.run();
                                });
                    } catch (Exception ignored) {
                        // Best-effort async enrichment; never surfaces intrusive errors.
                    }
                });
    }

    /**
     * Quietly pre-warms the default/remembered Live TV catalog on idle after startup so tapping the
     * {@code 直播} tab renders channels in 0 ms from warm RAM.
     */
    static void prewarmDefaultCatalogAsync(final MainActivity a) {
        if (a == null || a.privateMode || a.isFinishing()) return;
        final List<LiveCatalog.Source> sources = sourcesFor(a);
        if (sources.isEmpty()) return;
        String lastUrl = a.prefs != null ? a.prefs.getString(Prefs.LIVE_LAST_SOURCE_URL, "") : "";
        LiveCatalog.Source chosen = sources.get(0);
        if (lastUrl != null && !lastUrl.isEmpty()) {
            for (LiveCatalog.Source s : sources) {
                if (s != null && lastUrl.equals(s.url)) {
                    chosen = s;
                    break;
                }
            }
        }
        if (peekCachedCatalog(a, chosen) != null) return;
        if (!PREWARM_IN_FLIGHT.compareAndSet(false, true)) return;
        final LiveCatalog.Source target = chosen;
        LIVE_EXECUTOR.execute(
                () -> {
                    try {
                        if (a.isFinishing() || a.privateMode) return;
                        File snap = snapshotFileFor(a, target);
                        long now = System.currentTimeMillis();
                        if (snap != null
                                && snap.isFile()
                                && (now - snap.lastModified()) <= PREWARM_DISK_FRESH_MS) {
                            LiveCatalog.Catalog fromDisk = readDiskSnapshot(a, target);
                            if (fromDisk != null) return;
                        }
                        LiveCatalog.Catalog loaded = loadCatalogProgressive(a, target, false, null);
                        enrichCatalogWithEpgAsync(a, target, loaded, null);
                    } catch (Exception ignored) {
                    } finally {
                        PREWARM_IN_FLIGHT.set(false);
                    }
                });
    }

    /**
     * Resolves an inline preview-playable stream for {@link MobileLivePage}, rewriting {@code
     * rtp://}/{@code udp://} multicast URLs through {@code udpxy} when configured or falling back
     * to a unicast HTTP sibling stream instead of stalling ExoPlayer on raw multicast.
     */
    static PreviewTarget resolvePreviewStream(
            MainActivity a, LiveCatalog.Channel channel, LiveCatalog.Stream preferred) {
        if (channel == null || channel.streams == null || channel.streams.isEmpty()) {
            return null;
        }
        String udpxy =
                a != null && a.prefs != null ? a.prefs.getString(Prefs.LIVE_UDPXY_URL, "") : "";
        if (a != null && a.config != null) {
            try {
                a.ensureProxy(a.config);
            } catch (Exception ignored) {
            }
        }
        LiveCatalog.Stream chosen = preferred != null ? preferred : channel.streams.get(0);
        if (preferred == null && channel.streams.size() > 1) {
            List<FastStreamRacer.Candidate> raceCands =
                    buildFastRaceCandidatesForChannel(channel, udpxy);
            if (!raceCands.isEmpty()) {
                int bestIdx =
                        FastStreamRacer.selectInstantBestCandidateIndex(
                                raceCands, 0, android.os.SystemClock.elapsedRealtime());
                if (bestIdx >= 0 && bestIdx < channel.streams.size()) {
                    chosen = channel.streams.get(bestIdx);
                }
            }
        }
        if (MobileWebLivePlayer.isWebLiveStream(channel, chosen)) {
            if (preferred != null) {
                return new PreviewTarget(chosen, "", false);
            }
            for (LiveCatalog.Stream candidate : channel.streams) {
                if (candidate != null
                        && !MobileWebLivePlayer.isWebLiveStream(channel, candidate)
                        && isDirectExoLiveUrl(candidate.url)) {
                    chosen = candidate;
                    break;
                }
            }
            if (MobileWebLivePlayer.isWebLiveStream(channel, chosen)) {
                return new PreviewTarget(chosen, "", false);
            }
        }
        if (!isDirectExoLiveUrl(chosen.url)) {
            for (LiveCatalog.Stream candidate : channel.streams) {
                if (candidate != null
                        && !MobileWebLivePlayer.isWebLiveStream(channel, candidate)
                        && isDirectExoLiveUrl(candidate.url)) {
                    chosen = candidate;
                    break;
                }
            }
        }
        String effectiveUrl = LiveQualityPolicy.rewriteMulticastUrl(chosen.url, udpxy);
        if (LiveQualityPolicy.isMulticastUrl(effectiveUrl)) {
            LiveCatalog.Stream embyFallback = null;
            for (LiveCatalog.Stream cand : channel.streams) {
                if (cand == null) continue;
                String rw = LiveQualityPolicy.rewriteMulticastUrl(cand.url, udpxy);
                if (!rw.isEmpty()
                        && !LiveQualityPolicy.isMulticastUrl(rw)
                        && isDirectExoLiveUrl(rw)) {
                    if (LiveQualityPolicy.isEmbyLiveUrl(rw)) {
                        if (embyFallback == null) embyFallback = cand;
                        continue;
                    }
                    return new PreviewTarget(cand, LocalProxy.rewrite(rw), false);
                }
            }
            if (embyFallback != null) {
                return new PreviewTarget(embyFallback, "", false);
            }
            return new PreviewTarget(chosen, "", true);
        }
        if (LiveQualityPolicy.isEmbyLiveUrl(effectiveUrl)) {
            // Emby Live TV requires openStream POST handshake in fullscreen PlaybackController;
            // skip raw mmemby:// scheme in lightweight inline MoviePlayer preview.
            return new PreviewTarget(chosen, "", false);
        }
        return new PreviewTarget(chosen, LocalProxy.rewrite(effectiveUrl), false);
    }

    static void liveChannels(
            MainActivity a, LiveCatalog.Source source, LiveCatalog.Group group, int page) {
        a.renderPage(group.name, "LIVE CHANNELS");
        int pageSize = 40;
        int start = page * pageSize, end = Math.min(group.channels.size(), start + pageSize);
        int cols = 4;
        LinearLayout row = null;
        for (int i = start; i < end; i++) {
            int offset = i - start;
            if (offset % cols == 0) {
                row = a.row();
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                rlp.bottomMargin = a.dp(10);
                a.body.addView(row, rlp);
            }
            LiveCatalog.Channel channel = group.channels.get(i);
            String epg = channel.options.get("epg");
            String label =
                    channel.streams.size() > 1
                            ? channel.name + "  ·  " + channel.streams.size() + "源"
                            : channel.name;
            if (epg != null && !epg.trim().isEmpty()) {
                String shortEpg = epg.trim();
                if (shortEpg.length() > 14) shortEpg = shortEpg.substring(0, 14) + "…";
                label = label + "\n" + shortEpg;
            }
            TextView btn =
                    a.button(
                            label,
                            "channel:" + i,
                            () -> {
                                if (channel.streams.size() == 1)
                                    playLive(a, source, channel, channel.streams.get(0));
                                else {
                                    String[] names = streamLabelsFor(a, channel);
                                    new AppDialog.Builder(a)
                                            .setTitle(channel.name)
                                            .setItems(
                                                    names,
                                                    (dialog, n) ->
                                                            playLive(
                                                                    a,
                                                                    source,
                                                                    channel,
                                                                    channel.streams.get(n)))
                                            .show();
                                }
                            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (offset % cols != cols - 1) blp.rightMargin = a.dp(10);
            row.addView(btn, blp);
        }
        LinearLayout pages = a.row();
        if (page > 0)
            a.addButton(
                    pages,
                    a.button(
                            "上一页",
                            "previous",
                            () ->
                                    a.open(
                                            new MainActivity.Screen(
                                                    () -> liveChannels(a, source, group, page - 1)),
                                            true)));
        if (end < group.channels.size())
            a.addButton(
                    pages,
                    a.button(
                            "下一页",
                            "next",
                            () ->
                                    a.open(
                                            new MainActivity.Screen(
                                                    () -> liveChannels(a, source, group, page + 1)),
                                            true)));
        a.body.addView(pages);
    }

    static List<FastStreamRacer.Candidate> buildFastRaceCandidatesForChannel(
            LiveCatalog.Channel channel, String udpxy) {
        if (channel == null || channel.streams == null || channel.streams.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        List<FastStreamRacer.Candidate> out = new java.util.ArrayList<>();
        for (int i = 0; i < channel.streams.size(); i++) {
            LiveCatalog.Stream st = channel.streams.get(i);
            if (st == null || st.url == null || st.url.trim().isEmpty()) continue;
            if (MobileWebLivePlayer.isWebLiveStream(channel, st)) continue;
            String rw = LiveQualityPolicy.rewriteMulticastUrl(st.url, udpxy);
            if (rw.isEmpty()
                    || LiveQualityPolicy.isMulticastUrl(rw)
                    || LiveQualityPolicy.isEmbyLiveUrl(rw)) {
                continue;
            }
            String clean = LocalProxy.rewrite(rw);
            if (Cms.isHttp(clean)) {
                out.add(new FastStreamRacer.Candidate(i, clean, st.headers));
            }
        }
        return out;
    }

    private static boolean isPlayableLiveUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        String u = rawUrl.trim();
        if (MobileWebLivePlayer.isWebLiveStream(u, null, null)) return true;
        if (LiveQualityPolicy.isEmbyLiveUrl(u)) return true;
        return Cms.isMedia(LocalProxy.rewrite(u));
    }

    private static boolean isDirectExoLiveUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        if (LiveQualityPolicy.isEmbyLiveUrl(rawUrl)) return true;
        String rewritten = LocalProxy.rewrite(rawUrl.trim());
        if (rewritten == null) return false;
        String lower = rewritten.trim().toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("http://")
                || lower.startsWith("https://")
                || lower.startsWith("rtsp://")
                || lower.startsWith("rtsps://")
                || lower.startsWith("rtmp://")
                || lower.startsWith("rtmps://")
                || lower.startsWith("mms://")
                || lower.startsWith("mmsh://")
                || lower.startsWith("srt://")
                || lower.startsWith("rist://")
                || lower.startsWith("udp://")
                || lower.startsWith("rtp://");
    }

    private static int resolveLivePlayerType(
            LiveCatalog.Source source, LiveCatalog.Channel channel, LiveCatalog.Stream stream) {
        String[] candidates =
                new String[] {
                    stream != null ? stream.options.get("playerType") : null,
                    channel != null ? channel.options.get("playerType") : null,
                    source != null ? source.options.get("playerType") : null
                };
        for (String val : candidates) {
            if (val != null && !val.trim().isEmpty()) {
                try {
                    return Integer.parseInt(val.trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return 0;
    }

    static void playLive(
            MainActivity a,
            LiveCatalog.Source source,
            LiveCatalog.Channel channel,
            LiveCatalog.Stream stream) {
        MobileFloatingMiniPlayer.closeIfActive(a, true);
        String udpxy = a.prefs != null ? a.prefs.getString(Prefs.LIVE_UDPXY_URL, "") : "";
        boolean preferHq = a.prefs == null || a.prefs.getBoolean(Prefs.LIVE_HIGH_QUALITY, true);
        if (a.liveSession != null && a.liveSession.source == source) {
            a.liveSession.index = a.liveSession.channels.indexOf(channel);
            int gIdx = a.liveSession.findGroupIndexForChannel(channel);
            if (gIdx >= 0
                    && a.liveSession.catalog != null
                    && gIdx < a.liveSession.catalog.groups.size()) {
                a.liveSession.currentGroupIndex = gIdx;
                LiveCatalog.Group g = a.liveSession.catalog.groups.get(gIdx);
                a.liveSession.currentGroupName = g != null && g.name != null ? g.name : "";
            }
        }
        if (a.config != null) {
            try {
                a.ensureProxy(a.config);
            } catch (Exception ignored) {
            }
        }
        LiveCatalog.Stream chosen = stream;
        boolean explicitWebLiveChoice =
                chosen != null && MobileWebLivePlayer.isWebLiveStream(channel, chosen);
        if (!explicitWebLiveChoice && channel != null && !channel.streams.isEmpty()) {
            if (chosen == null) {
                List<FastStreamRacer.Candidate> raceCands =
                        buildFastRaceCandidatesForChannel(channel, udpxy);
                int bestIdx =
                        raceCands.isEmpty()
                                ? -1
                                : FastStreamRacer.selectInstantBestCandidateIndex(
                                        raceCands, 0, android.os.SystemClock.elapsedRealtime());
                if (bestIdx >= 0 && bestIdx < channel.streams.size()) {
                    chosen = channel.streams.get(bestIdx);
                }
            }
            if (chosen == null
                    || (!isDirectExoLiveUrl(chosen.url)
                            && !MobileWebLivePlayer.isWebLiveStream(channel, chosen))) {
                for (LiveCatalog.Stream candidate : channel.streams) {
                    if (candidate != null
                            && !MobileWebLivePlayer.isWebLiveStream(channel, candidate)
                            && isDirectExoLiveUrl(candidate.url)) {
                        chosen = candidate;
                        break;
                    }
                }
                if (chosen == null || !isPlayableLiveUrl(chosen.url)) {
                    for (LiveCatalog.Stream candidate : channel.streams) {
                        if (candidate != null && isPlayableLiveUrl(candidate.url)) {
                            chosen = candidate;
                            break;
                        }
                    }
                }
                if (chosen == null) chosen = channel.streams.get(0);
            }
        }
        if (chosen != null && MobileWebLivePlayer.isWebLiveStream(channel, chosen)) {
            releaseUnusedPendingLiveHandoff(a);
            if (a.liveSession != null && a.liveSession.source == source) {
                a.liveSession.currentStreamUrl = chosen.url != null ? chosen.url : "";
                a.liveSession.currentStreamIndex =
                        channel != null ? Math.max(0, channel.streams.indexOf(chosen)) : 0;
            }
            LiveCatalog.Group webOwningGroup = null;
            int webOwningGroupIdx = -1;
            if (a.liveSession != null
                    && a.liveSession.catalog != null
                    && a.liveSession.currentGroupIndex >= 0
                    && a.liveSession.currentGroupIndex < a.liveSession.catalog.groups.size()) {
                webOwningGroupIdx = a.liveSession.currentGroupIndex;
                webOwningGroup = a.liveSession.catalog.groups.get(webOwningGroupIdx);
            }
            MobileLivePage.saveLastChannel(
                    a, source, webOwningGroup, webOwningGroupIdx, channel, chosen);
            MobileWebLivePlayer.open(a, source, channel, chosen);
            return;
        }

        String effectiveUrl = LiveQualityPolicy.rewriteMulticastUrl(chosen.url, udpxy);
        if (LiveQualityPolicy.isMulticastUrl(effectiveUrl)) {
            LiveCatalog.Stream fallback = null;
            if (channel != null && channel.streams.indexOf(chosen) == 0) {
                for (LiveCatalog.Stream cand : channel.streams) {
                    String rw = LiveQualityPolicy.rewriteMulticastUrl(cand.url, udpxy);
                    if (!rw.isEmpty() && !LiveQualityPolicy.isMulticastUrl(rw)) {
                        fallback = cand;
                        effectiveUrl = rw;
                        break;
                    }
                }
            }
            if (fallback != null) {
                chosen = fallback;
            } else {
                releaseUnusedPendingLiveHandoff(a);
                a.toast("此频道为运营商组播源，请在设置或直播管理中配置路由器 udpxy 网关地址");
                return;
            }
        }

        if (a.liveSession != null && a.liveSession.source == source) {
            a.liveSession.currentStreamUrl = chosen.url != null ? chosen.url : "";
            a.liveSession.currentStreamIndex =
                    channel != null ? Math.max(0, channel.streams.indexOf(chosen)) : 0;
        }
        LiveCatalog.Group owningGroup = null;
        int owningGroupIdx = -1;
        if (a.liveSession != null
                && a.liveSession.catalog != null
                && a.liveSession.currentGroupIndex >= 0
                && a.liveSession.currentGroupIndex < a.liveSession.catalog.groups.size()) {
            owningGroupIdx = a.liveSession.currentGroupIndex;
            owningGroup = a.liveSession.catalog.groups.get(owningGroupIdx);
        }
        MobileLivePage.saveLastChannel(a, source, owningGroup, owningGroupIdx, channel, chosen);

        a.activeLine = null;
        a.activeEpisode = null;
        a.resumeAt = 0;
        String resolvedUrl =
                LiveQualityPolicy.isEmbyLiveUrl(effectiveUrl)
                        ? effectiveUrl
                        : LocalProxy.rewrite(effectiveUrl);
        Cms.Site site = new Cms.Site();
        site.key = "live";
        site.name = source.name;
        site.api = resolvedUrl;
        site.type = 1;
        site.playUrl = "";
        site.headers.putAll(chosen.headers);
        Cms.Video video = new Cms.Video();
        video.title = channel.name;
        Cms.Episode ep = new Cms.Episode();
        ep.name =
                chosen.label != null && !chosen.label.trim().isEmpty() ? chosen.label.trim() : "直播";
        ep.url = resolvedUrl;
        ep.headers.putAll(chosen.headers);
        try {
            ep.media.put("live", true);
            ep.media.put("livePreferHighQuality", preferHq);
            int playerType = resolveLivePlayerType(source, channel, chosen);
            if (playerType > 0) {
                ep.media.put("playerType", playerType);
            }
            String kodiMime = LiveQualityPolicy.mimeFromKodiProps(chosen.options);
            if (!kodiMime.isEmpty()) ep.media.put("mimeType", kodiMime);
            org.json.JSONObject kodiDrm = LiveQualityPolicy.buildDrmFromKodiProps(chosen.options);
            if (kodiDrm != null) ep.media.put("drm", kodiDrm);
            if (channel != null && channel.streams.size() > 1) {
                String[] displayLabels = streamLabelsFor(a, channel);
                org.json.JSONArray qualities = new org.json.JSONArray();
                int activeQualityIdx = 0;
                for (int i = 0; i < channel.streams.size(); i++) {
                    LiveCatalog.Stream cand = channel.streams.get(i);
                    String candUrl = LiveQualityPolicy.rewriteMulticastUrl(cand.url, udpxy);
                    if (candUrl.isEmpty()
                            || LiveQualityPolicy.isMulticastUrl(candUrl)
                            || MobileWebLivePlayer.isWebLiveStream(channel, cand)) continue;
                    if (!isDirectExoLiveUrl(candUrl)) continue;
                    if (cand == chosen) activeQualityIdx = qualities.length();
                    org.json.JSONObject qObj = new org.json.JSONObject();
                    qObj.put("name", i < displayLabels.length ? displayLabels[i] : "线路 " + (i + 1));
                    qObj.put(
                            "url",
                            LiveQualityPolicy.isEmbyLiveUrl(candUrl)
                                    ? candUrl
                                    : LocalProxy.rewrite(candUrl));
                    if (!cand.headers.isEmpty()) {
                        qObj.put("headers", new org.json.JSONObject(cand.headers));
                    }
                    String cMime = LiveQualityPolicy.mimeFromKodiProps(cand.options);
                    if (!cMime.isEmpty()) qObj.put("mimeType", cMime);
                    org.json.JSONObject cDrm =
                            LiveQualityPolicy.buildDrmFromKodiProps(cand.options);
                    if (cDrm != null) qObj.put("drm", cDrm);
                    qualities.put(qObj);
                }
                if (qualities.length() > 1) {
                    ep.media.put("qualities", qualities);
                    ep.media.put("_qualityIdx", activeQualityIdx);
                }
            }
        } catch (Exception ignored) {
        }
        if (resolvedUrl != null && resolvedUrl.regionMatches(true, 0, "webview://", 0, 10)) {
            releaseUnusedPendingLiveHandoff(a);
            ep.url = resolvedUrl.substring(10).trim();
            site.api = ep.url;
            PlaybackController.resolveWebPage(a, site, video, ep, "");
            return;
        }
        if (LiveQualityPolicy.isEmbyLiveUrl(resolvedUrl)) {
            releaseUnusedPendingLiveHandoff(a);
            playEmbyLiveAsync(a, site, video, ep, resolvedUrl);
            return;
        }
        openLivePlayerScreen(a, site, video, ep);
    }

    private static void releaseUnusedPendingLiveHandoff(MainActivity a) {
        if (a == null || a.pendingLiveHandoff == null) return;
        PlaybackController.LivePlayerHandoff stale = a.pendingLiveHandoff;
        a.pendingLiveHandoff = null;
        try {
            if (stale.player != null) stale.player.release();
        } catch (Throwable ignored) {
        }
        if (stale.retainedSurface != null) {
            stale.retainedSurface.releaseIfUnconsumed();
        }
    }

    static void openLivePlayerScreen(
            MainActivity a, Cms.Site site, Cms.Video video, Cms.Episode ep) {
        if (a.current != null && a.current.player) {
            if (!Cms.isMedia(ep.url)) {
                PlaybackController.openPlayer(a, site, video, ep);
                return;
            }
            MainActivity.Screen next =
                    new MainActivity.Screen(
                            () -> PlaybackController.playerPage(a, site, video, ep));
            next.player = true;
            a.current = next;
            next.render.run();
        } else a.openPlayer(site, video, ep);
    }

    static void playEmbyLiveAsync(
            MainActivity a, Cms.Site site, Cms.Video video, Cms.Episode ep, String embyLiveUrl) {
        final String acct = MobileEmbyLibrary.parseLiveAccount(embyLiveUrl);
        if (acct.isEmpty()) {
            if (PlaybackController.tryAdvanceQualityOrLiveStream(
                    a, a.generation, a.fullscreenPlaybackSession, site, video, ep)) {
                return;
            }
            a.toast("Emby 直播频道账户无效");
            return;
        }
        final int ticket = a.generation;
        final int resolveSerial = ++a.playbackResolveSerial;
        if (a.playStatus != null && a.current != null && a.current.player) {
            a.playStatus.setText("正在打开 Emby 直播流…");
        } else {
            a.toast("正在打开 Emby 直播流…");
        }
        a.worker.execute(
                () -> {
                    try {
                        MobileEmbyLibrary lib =
                                MobileEmbyAccounts.open(a, MobileEmbyLibrary.PREFIX + acct);
                        org.json.JSONObject resolved = lib.resolveLiveChannel(embyLiveUrl, false);
                        String streamUrl = resolved.optString("url", "").trim();
                        if (streamUrl.isEmpty()) {
                            throw new IOException("Emby 未返回直播流地址");
                        }
                        org.json.JSONObject embySession = resolved.optJSONObject("embySession");
                        org.json.JSONObject headerObj = resolved.optJSONObject("header");
                        a.ui.post(
                                () -> {
                                    if (a.isFinishing()
                                            || ticket != a.generation
                                            || resolveSerial != a.playbackResolveSerial) {
                                        if (embySession != null) {
                                            try {
                                                lib.track(embySession).stop(0);
                                            } catch (Exception ignored) {
                                            }
                                        }
                                        return;
                                    }
                                    site.api = MobileEmbyLibrary.PREFIX + acct;
                                    ep.url = streamUrl;
                                    ep.headers.clear();
                                    if (headerObj != null) {
                                        java.util.Iterator<String> keys = headerObj.keys();
                                        while (keys.hasNext()) {
                                            String k = keys.next();
                                            String val = headerObj.optString(k, "");
                                            if (!val.isEmpty()) ep.headers.put(k, val);
                                        }
                                    }
                                    site.headers.clear();
                                    site.headers.putAll(ep.headers);
                                    try {
                                        if (embySession != null) {
                                            ep.media.put("embySession", embySession);
                                        } else {
                                            ep.media.remove("embySession");
                                        }
                                    } catch (Exception ignored) {
                                    }
                                    openLivePlayerScreen(a, site, video, ep);
                                });
                    } catch (Exception ex) {
                        AppLog.w("LiveController", "resolve Emby live failed", ex);
                        a.ui.post(
                                () -> {
                                    if (a.isFinishing()
                                            || ticket != a.generation
                                            || resolveSerial != a.playbackResolveSerial) return;
                                    if (!PlaybackController.tryAdvanceQualityOrLiveStream(
                                            a, ticket, site, video, ep)) {
                                        a.toast("Emby 直播打开失败：" + a.message(ex));
                                    }
                                });
                    }
                });
    }

    static boolean isLive(MainActivity a) {
        return a.playbackControls != null && "live".equals(a.playbackControls.site.key);
    }

    static boolean liveStep(MainActivity a, int direction) {
        if (a.liveSession == null || a.liveSession.channels.isEmpty()) return false;
        tuneLive(a, a.liveSession.step(direction), 0);
        return true;
    }

    static void tuneLive(MainActivity a, int index, int stream) {
        if (a.liveSession == null || index < 0 || index >= a.liveSession.channels.size()) return;
        LiveCatalog.Channel channel = a.liveSession.channels.get(index);
        playLive(
                a,
                a.liveSession.source,
                channel,
                channel.streams.get(Math.min(stream, channel.streams.size() - 1)));
    }

    static void chooseLiveChannel(MainActivity a) {
        if (a == null || a.liveSession == null || a.liveSession.channels.isEmpty()) return;
        if (!a.isTvDevice()) {
            showMobileVirtualizedLiveChannelDrawer(a);
            return;
        }
        String[] labels = new String[a.liveSession.channels.size()];
        for (int i = 0; i < labels.length; i++)
            labels[i] = (i + 1) + " · " + a.liveSession.channels.get(i).name;
        a.playbackControls.choose("选择频道", labels, a.liveSession.index, i -> tuneLive(a, i, 0));
    }

    /**
     * Zero-jank O(1)-view recycled two-pane Live TV channel drawer for fullscreen mobile playback.
     * Eliminates inflating thousands of channel views on the UI thread when opening the channel bar.
     */
    private static void showMobileVirtualizedLiveChannelDrawer(final MainActivity a) {
        final LiveSession session = a.liveSession;
        if (session == null || session.channels.isEmpty()) return;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final int accent = p.accent;
        final java.util.IdentityHashMap<LiveCatalog.Channel, Integer> globalIdxMap =
                new java.util.IdentityHashMap<>(session.channels.size());
        for (int i = 0; i < session.channels.size(); i++) {
            globalIdxMap.put(session.channels.get(i), i);
        }

        final java.util.List<String> groupNames = new java.util.ArrayList<>();
        final java.util.List<java.util.List<LiveCatalog.Channel>> groupLists =
                new java.util.ArrayList<>();
        if (session.catalog != null && session.catalog.groups != null) {
            for (int gi = 0; gi < session.catalog.groups.size(); gi++) {
                LiveCatalog.Group g = session.catalog.groups.get(gi);
                if (g == null || g.channels == null || g.channels.isEmpty()) continue;
                java.util.List<LiveCatalog.Channel> playable =
                        new java.util.ArrayList<>(g.channels.size());
                for (int ci = 0; ci < g.channels.size(); ci++) {
                    LiveCatalog.Channel ch = g.channels.get(ci);
                    if (ch != null && !ch.streams.isEmpty()) playable.add(ch);
                }
                if (!playable.isEmpty()) {
                    String gn = (g.name == null || g.name.trim().isEmpty()) ? "默认分组" : g.name.trim();
                    groupNames.add(gn);
                    groupLists.add(playable);
                }
            }
        }
        if (groupLists.isEmpty()) {
            groupNames.add("全部频道");
            groupLists.add(session.channels);
        }

        final LiveCatalog.Channel activeCh = session.activeChannel();
        int initialGroup = 0;
        int initialPosInGroup = 0;
        if (activeCh != null) {
            for (int gi = 0; gi < groupLists.size(); gi++) {
                int idx = groupLists.get(gi).indexOf(activeCh);
                if (idx >= 0) {
                    initialGroup = gi;
                    initialPosInGroup = idx;
                    break;
                }
            }
        }
        final int[] selectedGroup = {initialGroup};
        final MobileBottomSheet.SheetHandle[] handleRef = new MobileBottomSheet.SheetHandle[1];

        LinearLayout root = a.row();
        root.setTag("virtualized-sheet-panel");
        int portraitH =
                Math.max(a.dp(260), Math.min(a.dp(440), Math.round(a.windowHeight() * 0.58f)));
        root.setLayoutParams(
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        a.isPortrait() ? portraitH : ViewGroup.LayoutParams.MATCH_PARENT));

        final ListView groupLv = new ListView(a);
        groupLv.setDivider(null);
        groupLv.setDividerHeight(0);
        groupLv.setVerticalScrollBarEnabled(false);
        groupLv.setSelector(new ColorDrawable(Color.TRANSPARENT));
        groupLv.setCacheColorHint(Color.TRANSPARENT);
        groupLv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        final ListView channelLv = new ListView(a);
        channelLv.setDivider(null);
        channelLv.setDividerHeight(0);
        channelLv.setVerticalScrollBarEnabled(false);
        channelLv.setSelector(new ColorDrawable(Color.TRANSPARENT));
        channelLv.setCacheColorHint(Color.TRANSPARENT);
        channelLv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        final LiveEpgService.Guide guide = session.epgGuide;
        final long nowMs = System.currentTimeMillis();

        final BaseAdapter channelAdapter =
                new BaseAdapter() {
                    @Override
                    public int getCount() {
                        return groupLists.get(selectedGroup[0]).size();
                    }

                    @Override
                    public Object getItem(int position) {
                        return groupLists.get(selectedGroup[0]).get(position);
                    }

                    @Override
                    public long getItemId(int position) {
                        return position;
                    }

                    @Override
                    public View getView(int position, View convertView, ViewGroup parent) {
                        LinearLayout row;
                        TextView numTv;
                        TextView nameTv;
                        TextView subTv;
                        TextView badgeTv;
                        if (convertView instanceof LinearLayout
                                && "live-ch-vrow".equals(convertView.getTag())) {
                            row = (LinearLayout) convertView;
                            numTv = (TextView) row.getChildAt(0);
                            LinearLayout mid = (LinearLayout) row.getChildAt(1);
                            nameTv = (TextView) mid.getChildAt(0);
                            subTv = (TextView) mid.getChildAt(1);
                            badgeTv = (TextView) row.getChildAt(2);
                        } else {
                            row = a.row();
                            row.setTag("live-ch-vrow");
                            row.setGravity(Gravity.CENTER_VERTICAL);
                            row.setMinimumHeight(a.dp(48));
                            row.setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8));

                            numTv = a.text("", 12f, 0x99F3F5F9);
                            numTv.setSingleLine(true);
                            numTv.setMinWidth(a.dp(30));
                            row.addView(numTv, new LinearLayout.LayoutParams(-2, -2));

                            LinearLayout mid = a.vertical();
                            nameTv = a.text("", 14f, 0xFFF3F5F9);
                            nameTv.setSingleLine(true);
                            nameTv.setEllipsize(TextUtils.TruncateAt.END);
                            mid.addView(nameTv);

                            subTv = a.text("", 11f, 0x99D1D5DB);
                            subTv.setSingleLine(true);
                            subTv.setEllipsize(TextUtils.TruncateAt.END);
                            subTv.setPadding(0, a.dp(2), 0, 0);
                            mid.addView(subTv);

                            LinearLayout.LayoutParams mlp =
                                    new LinearLayout.LayoutParams(0, -2, 1f);
                            mlp.leftMargin = a.dp(6);
                            mlp.rightMargin = a.dp(6);
                            row.addView(mid, mlp);

                            badgeTv = a.text("", 10.5f, 0xB8F3F5F9);
                            badgeTv.setSingleLine(true);
                            badgeTv.setPadding(a.dp(7), a.dp(2), a.dp(7), a.dp(2));
                            row.addView(badgeTv, new LinearLayout.LayoutParams(-2, -2));
                        }

                        LiveCatalog.Channel ch = groupLists.get(selectedGroup[0]).get(position);
                        Integer gIdxObj = globalIdxMap.get(ch);
                        int gIdx = gIdxObj != null ? gIdxObj : position;
                        boolean active = (gIdx == session.index);

                        numTv.setText(String.valueOf(gIdx + 1));
                        numTv.setTextColor(active ? accent : 0x8CF3F5F9);
                        numTv.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);

                        nameTv.setText(ch.name == null ? "" : ch.name);
                        nameTv.setTextColor(active ? Color.WHITE : 0xFFF3F5F9);
                        nameTv.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);

                        String epgText = "";
                        if (guide != null) {
                            LiveEpgService.Program prog =
                                    guide.currentProgram(
                                            ch.id, ch.options.get("tvg-name"), ch.name, nowMs);
                            if (prog != null && prog.title != null) epgText = prog.title.trim();
                        }
                        if (epgText.isEmpty() && ch.options.get("epg") != null) {
                            epgText = ch.options.get("epg").trim();
                        }
                        if (!epgText.isEmpty()) {
                            subTv.setText(epgText);
                            subTv.setVisibility(View.VISIBLE);
                        } else {
                            subTv.setVisibility(View.GONE);
                        }

                        if (active) {
                            badgeTv.setText("播放中");
                            badgeTv.setTextColor(accent);
                            GradientDrawable pill = new GradientDrawable();
                            pill.setColor(MobileTheme.withAlpha(accent, 0x33));
                            pill.setCornerRadius(a.dp(999f));
                            badgeTv.setBackground(pill);
                            badgeTv.setVisibility(View.VISIBLE);
                        } else if (ch.streams.size() > 1) {
                            badgeTv.setText(ch.streams.size() + "源");
                            badgeTv.setTextColor(0x99F3F5F9);
                            GradientDrawable pill = new GradientDrawable();
                            pill.setColor(0x18FFFFFF);
                            pill.setCornerRadius(a.dp(999f));
                            badgeTv.setBackground(pill);
                            badgeTv.setVisibility(View.VISIBLE);
                        } else {
                            badgeTv.setVisibility(View.GONE);
                        }

                        if (active) {
                            GradientDrawable activeBg = new GradientDrawable();
                            activeBg.setColor(MobileTheme.withAlpha(accent, 0x26));
                            activeBg.setCornerRadius(a.dp(12f));
                            activeBg.setStroke(
                                    MobileTheme.hairlinePx(a),
                                    MobileTheme.withAlpha(accent, 0x72));
                            row.setBackground(activeBg);
                        } else {
                            row.setBackground(null);
                        }
                        return row;
                    }
                };

        final BaseAdapter groupAdapter =
                new BaseAdapter() {
                    @Override
                    public int getCount() {
                        return groupNames.size();
                    }

                    @Override
                    public Object getItem(int position) {
                        return groupNames.get(position);
                    }

                    @Override
                    public long getItemId(int position) {
                        return position;
                    }

                    @Override
                    public View getView(int position, View convertView, ViewGroup parent) {
                        TextView tv;
                        if (convertView instanceof TextView) {
                            tv = (TextView) convertView;
                        } else {
                            tv = a.text("", 12.8f, 0xCCF3F5F9);
                            tv.setSingleLine(true);
                            tv.setEllipsize(TextUtils.TruncateAt.END);
                            tv.setGravity(Gravity.CENTER_VERTICAL);
                            tv.setMinimumHeight(a.dp(42));
                            tv.setPadding(a.dp(10), a.dp(8), a.dp(8), a.dp(8));
                        }
                        boolean sel = (position == selectedGroup[0]);
                        tv.setText(groupNames.get(position));
                        tv.setTextColor(sel ? Color.WHITE : 0xA8F3F5F9);
                        tv.setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
                        if (sel) {
                            GradientDrawable bg = new GradientDrawable();
                            bg.setColor(MobileTheme.withAlpha(accent, 0x36));
                            bg.setCornerRadius(a.dp(11f));
                            tv.setBackground(bg);
                        } else {
                            tv.setBackground(null);
                        }
                        return tv;
                    }
                };

        groupLv.setAdapter(groupAdapter);
        channelLv.setAdapter(channelAdapter);

        groupLv.setOnItemClickListener(
                (parent, view, position, id) -> {
                    if (selectedGroup[0] == position) return;
                    selectedGroup[0] = position;
                    groupAdapter.notifyDataSetChanged();
                    channelAdapter.notifyDataSetChanged();
                    channelLv.setSelection(0);
                });
        channelLv.setOnItemClickListener(
                (parent, view, position, id) -> {
                    LiveCatalog.Channel ch = groupLists.get(selectedGroup[0]).get(position);
                    Integer gIdx = globalIdxMap.get(ch);
                    if (handleRef[0] != null) handleRef[0].dismiss();
                    if (gIdx != null) tuneLive(a, gIdx, 0);
                });

        if (groupLists.size() > 1) {
            root.addView(
                    groupLv,
                    new LinearLayout.LayoutParams(
                            a.dp(96), ViewGroup.LayoutParams.MATCH_PARENT));
            View sep = new View(a);
            sep.setBackgroundColor(0x1EFFFFFF);
            LinearLayout.LayoutParams slp =
                    new LinearLayout.LayoutParams(
                            MobileTheme.hairlinePx(a), ViewGroup.LayoutParams.MATCH_PARENT);
            slp.leftMargin = a.dp(6);
            slp.rightMargin = a.dp(6);
            root.addView(sep, slp);
        }
        root.addView(
                channelLv,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        final int scrollGrp = initialGroup;
        final int scrollCh = initialPosInGroup;
        handleRef[0] =
                MobileBottomSheet.showPlayerHandle(
                        a, "选择频道 (" + session.channels.size() + ")", root, true);
        if (groupLists.size() > 1 && scrollGrp > 0) {
            groupLv.post(() -> groupLv.setSelection(Math.max(0, scrollGrp - 2)));
        }
        if (scrollCh > 0) {
            channelLv.post(() -> channelLv.setSelection(Math.max(0, scrollCh - 2)));
        }
    }

    static void chooseLiveStream(MainActivity a) {
        if (a.liveSession == null || a.liveSession.index < 0) return;
        LiveCatalog.Channel c = a.liveSession.channels.get(a.liveSession.index);
        String[] labels = streamLabelsFor(a, c);
        a.playbackControls.choose("直播线路", labels, -1, i -> tuneLive(a, a.liveSession.index, i));
    }

    static void showEpgAndCatchupDialog(MainActivity a) {
        if (a == null || a.liveSession == null || a.liveSession.index < 0) {
            if (a != null) a.toast("当前没有可查询节目单的直播频道");
            return;
        }
        final LiveCatalog.Channel channel = a.liveSession.channels.get(a.liveSession.index);
        final String userEpg = a.prefs != null ? a.prefs.getString(Prefs.LIVE_EPG_URL, "") : "";
        final String epgUrl = LiveEpgService.firstEpgUrl(a.liveSession.catalog, userEpg);
        if (a.liveSession.epgGuide != null) {
            presentEpgDialog(a, channel, a.liveSession.epgGuide);
            return;
        }
        if (epgUrl.isEmpty()) {
            String inlineEpg = channel.options.get("epg");
            if (inlineEpg != null && !inlineEpg.trim().isEmpty()) {
                a.toast("当前正在播出：" + inlineEpg.trim());
            } else {
                a.toast("未找到节目单，请在设置或直播管理中配置 XMLTV EPG 地址");
            }
            return;
        }
        a.toast("正在加载节目单…");
        a.worker.execute(
                () -> {
                    try {
                        LiveEpgService.Guide guide = LiveEpgService.load(epgUrl);
                        a.liveSession.epgGuide = guide;
                        a.ui.post(() -> presentEpgDialog(a, channel, guide));
                    } catch (Exception ex) {
                        a.ui.post(() -> a.toast("节目单加载失败：" + a.message(ex)));
                    }
                });
    }

    private static void presentEpgDialog(
            MainActivity a, LiveCatalog.Channel channel, LiveEpgService.Guide guide) {
        if (a.isFinishing() || a.playbackControls == null) return;
        long nowMs = System.currentTimeMillis();
        String tvgName = channel.options.get("tvg-name");
        LiveEpgService.Program current =
                guide.currentProgram(channel.id, tvgName, channel.name, nowMs);
        List<LiveEpgService.Program> upcoming =
                guide.upcomingPrograms(channel.id, tvgName, channel.name, nowMs, 6);
        boolean canCatchup = LiveEpgService.supportsCatchup(channel);
        int days = LiveEpgService.catchupDays(channel);
        List<LiveEpgService.Program> past =
                guide.pastPrograms(channel.id, tvgName, channel.name, nowMs, days);
        if (past.size() > 24) past = past.subList(0, 24);

        List<String> labels = new java.util.ArrayList<>();
        final List<LiveEpgService.Program> actionPrograms = new java.util.ArrayList<>();
        labels.add("返回实时直播 · " + channel.name);
        actionPrograms.add(null);
        if (current != null) {
            labels.add("正在播出 · " + current.timeRangeLabel() + "  " + current.title);
            actionPrograms.add(null);
        }
        for (LiveEpgService.Program p : upcoming) {
            labels.add("预告 · " + p.timeRangeLabel() + "  " + p.title);
            actionPrograms.add(null);
        }
        for (LiveEpgService.Program p : past) {
            labels.add((canCatchup ? "回看 · " : "已播 · ") + p.dayAndTimeLabel() + "  " + p.title);
            actionPrograms.add(canCatchup ? p : null);
        }
        if (labels.size() <= 1) {
            a.toast("该频道暂无匹配的 XMLTV 节目单记录");
            return;
        }
        a.playbackControls.choose(
                channel.name + (canCatchup ? " · 节目单与回看" : " · 节目单"),
                labels.toArray(new String[0]),
                current != null ? 1 : 0,
                idx -> {
                    if (idx == 0) {
                        tuneLive(a, a.liveSession.index, 0);
                        return;
                    }
                    LiveEpgService.Program chosen =
                            idx >= 0 && idx < actionPrograms.size()
                                    ? actionPrograms.get(idx)
                                    : null;
                    if (chosen == null) return;
                    playCatchupProgram(a, channel, chosen);
                });
    }

    private static void playCatchupProgram(
            MainActivity a, LiveCatalog.Channel channel, LiveEpgService.Program program) {
        if (channel.streams.isEmpty()) return;
        String udpxy = a.prefs != null ? a.prefs.getString(Prefs.LIVE_UDPXY_URL, "") : "";
        LiveCatalog.Stream stream = channel.streams.get(0);
        String baseUrl = LiveQualityPolicy.rewriteMulticastUrl(stream.url, udpxy);
        String mode = LiveEpgService.optionIgnoreCase(channel.options, "catchup");
        String src = LiveEpgService.optionIgnoreCase(channel.options, "catchup-source");
        String catchupUrl =
                LiveEpgService.buildCatchupUrl(
                        baseUrl, mode, src, program.startMs, program.stopMs, null);
        if (catchupUrl.isEmpty()) {
            a.toast("当前线路不支持回看模板拼接");
            return;
        }
        Cms.Site site = new Cms.Site();
        site.key = "live";
        site.name = "回看";
        site.api = catchupUrl;
        site.type = 1;
        site.headers.putAll(stream.headers);
        Cms.Video video = new Cms.Video();
        video.title = channel.name + " · 回看：" + program.title;
        Cms.Episode ep = new Cms.Episode();
        ep.name = program.title;
        ep.url = catchupUrl;
        ep.headers.putAll(stream.headers);
        try {
            ep.media.put("live", false);
            ep.media.put("catchupReplay", true);
        } catch (Exception ignored) {
        }
        a.resumeAt = 0;
        openLivePlayerScreen(a, site, video, ep);
    }

    static void clearLiveNumber(MainActivity a) {
        a.ui.removeCallbacks(a.tuneLiveNumber);
        if (a.liveSession != null) a.liveSession.clear();
        if (a.root != null) {
            View old = a.root.findViewWithTag("live-number");
            if (old != null) a.root.removeView(old);
        }
    }

    static void commitLiveNumber(MainActivity a) {
        if (!isLive(a) || a.liveSession == null) {
            clearLiveNumber(a);
            return;
        }
        int index = a.liveSession.selectedNumber();
        clearLiveNumber(a);
        if (index >= 0) tuneLive(a, index, 0);
        else a.toast("没有这个频道号");
    }

    static boolean liveKey(MainActivity a, KeyEvent event) {
        if (!isLive(a) || a.miniMode || a.liveSession == null || a.playbackControls.dialogOpen)
            return false;
        int key = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        int digit =
                key >= KeyEvent.KEYCODE_0 && key <= KeyEvent.KEYCODE_9
                        ? key - KeyEvent.KEYCODE_0
                        : key >= KeyEvent.KEYCODE_NUMPAD_0 && key <= KeyEvent.KEYCODE_NUMPAD_9
                                ? key - KeyEvent.KEYCODE_NUMPAD_0
                                : -1;
        if (digit >= 0) {
            if (down && event.getRepeatCount() == 0) {
                a.liveSession.digit(digit);
                TextView label = (TextView) a.root.findViewWithTag("live-number");
                if (label == null) {
                    label = a.text("", 30, MainActivity.WHITE);
                    label.setTag("live-number");
                    label.setPadding(a.dp(18), a.dp(10), a.dp(18), a.dp(10));
                    label.setBackground(a.bg(0xee25252b, 18));
                    FrameLayout.LayoutParams size =
                            new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.RIGHT);
                    size.setMargins(0, a.dp(30), a.dp(40), 0);
                    a.root.addView(label, size);
                }
                label.setText(a.liveSession.digits);
                a.ui.removeCallbacks(a.tuneLiveNumber);
                a.ui.postDelayed(a.tuneLiveNumber, 1200);
            }
            return true;
        }
        if (!a.liveSession.digits.isEmpty()
                && (key == KeyEvent.KEYCODE_DPAD_CENTER
                        || key == KeyEvent.KEYCODE_ENTER
                        || key == KeyEvent.KEYCODE_BACK)) {
            if (down && event.getRepeatCount() == 0) {
                if (key == KeyEvent.KEYCODE_BACK) clearLiveNumber(a);
                else commitLiveNumber(a);
            }
            return true;
        }
        boolean up =
                key == KeyEvent.KEYCODE_CHANNEL_UP
                        || !a.controlsVisible && key == KeyEvent.KEYCODE_DPAD_UP;
        boolean lower =
                key == KeyEvent.KEYCODE_CHANNEL_DOWN
                        || !a.controlsVisible && key == KeyEvent.KEYCODE_DPAD_DOWN;
        if (up || lower) {
            if (down && event.getRepeatCount() == 0) {
                clearLiveNumber(a);
                liveStep(
                        a,
                        key == KeyEvent.KEYCODE_CHANNEL_UP
                                ? 1
                                : key == KeyEvent.KEYCODE_CHANNEL_DOWN ? -1 : up ? -1 : 1);
            }
            return true;
        }
        return false;
    }
}
