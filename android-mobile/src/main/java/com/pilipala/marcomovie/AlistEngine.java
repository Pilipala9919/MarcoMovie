package com.pilipala.marcomovie;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Native AList v3 media library {@link SourceEngine}.
 *
 * <p>Supports public/guest mounts, username+password JWT auth (with automatic 401 refresh), static
 * token auth, folder passwords, recursive folder browsing via Marco Movie's {@code folder} route,
 * natural-sorted multi-episode folder grouping, automatic sibling subtitle discovery, direct stream
 * resolution, and AList search.
 */
final class AlistEngine implements SourceEngine {
    static final String PREFIX = "alist://mount/";
    static final String WALL_ALL = "__poster_wall__:all";
    static final String WALL_MOVIE = "__poster_wall__:movie";
    static final String WALL_SERIES = "__poster_wall__:series";
    static final String MEDIA_DIR_PREFIX = "__media_dir__:";
    static final String SERIES_GROUP_PREFIX = "__series_group__:";
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final long WALL_CACHE_TTL_MS = 5L * 60_000L;

    private static final ExecutorService SCAN_POOL =
            Executors.newFixedThreadPool(
                    4,
                    r -> {
                        Thread t = new Thread(r, "openlist-wall-scan");
                        t.setDaemon(true);
                        return t;
                    });
    private static final Map<String, CachedWall> WALL_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, ScrapedMeta> SCRAPE_META_CACHE =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, ScrapedMeta>(256, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, ScrapedMeta> eldest) {
                            return size() > 600;
                        }
                    });

    private static final Pattern YEAR_TOKEN_RE =
            Pattern.compile("(?:^|[.\\s_\\-\\(\\[（【])((?:19[5-9]\\d|20[0-3]\\d))(?:$|[.\\s_\\-\\)\\]）】])");
    private static final Pattern RELEASE_JUNK_TAIL_RE =
            Pattern.compile(
                    "(?i)[.\\s_\\-\\(\\[（【]*(?:2160p|1080p|720p|4k|8k|uhd|hdr10\\+?|hdr|dovi|dolby[.\\s_-]*vision|dv|hevc|h\\.?265|x265|avc|h\\.?264|x264|web-?dl|webrip|bluray|blu-ray|bdrip|remux|hq|60fps|120fps|10bit|aac|ddp|atmos|truehd|dts|国语|粤语|中字|双语|内封|外挂|高码|臻彩|原画).*$");
    private static final Pattern LEADING_BRACKET_TAG_RE =
            Pattern.compile("^(?:\\[[^\\]]{1,18}\\]|【[^】]{1,18}】)\\s*");
    private static final Pattern SEASON_SUBDIR_RE =
            Pattern.compile(
                    "(?i)^(?:season\\s*\\d+|s\\d{1,2}|第[一二三四五六七八九十百0-9]+季|specials?|sp)$");
    private static final Pattern BILINGUAL_CJK_LEAD_RE =
            Pattern.compile(
                    "^([\\u4e00-\\u9fff0-9：:·\\s]{2,24}?)(?:\\s+[A-Za-z][A-Za-z0-9'\\s.:-]{2,})$");
    private static final Pattern EPISODIC_STEM_RE =
            Pattern.compile("(?i)(?:S\\d{1,2}E\\d{1,4}|(?:EP?|第)\\s*\\d{1,4})");
    private static final Pattern SERIES_SE_TAIL_RE =
            Pattern.compile("(?i)[.\\s_\\-]*S\\d{1,2}E\\d{1,4}.*$");
    private static final Pattern SERIES_EP_TAIL_RE =
            Pattern.compile("(?i)[.\\s_\\-]*(?:EP?|第)\\s*\\d{1,4}\\s*[集话期]?.*$");
    private static final Set<String> GENERIC_CONTAINER_DIRS =
            new HashSet<>(
                    java.util.Arrays.asList(
                            "夸克",
                            "夸克网盘",
                            "阿里",
                            "阿里云盘",
                            "百度",
                            "百度网盘",
                            "uc",
                            "uc网盘",
                            "115",
                            "115网盘",
                            "天翼",
                            "移动云盘",
                            "网盘",
                            "云盘",
                            "我的云盘",
                            "我的网盘",
                            "我的转存",
                            "来自：分享",
                            "来自分享",
                            "分享",
                            "电影",
                            "剧集",
                            "电视剧",
                            "连续剧",
                            "动漫",
                            "动画",
                            "番剧",
                            "综艺",
                            "纪录片",
                            "短剧",
                            "美剧",
                            "韩剧",
                            "日剧",
                            "国产剧",
                            "港剧",
                            "台剧",
                            "英剧",
                            "华语电影",
                            "欧美电影",
                            "4k",
                            "4k影视",
                            "hdr",
                            "杜比",
                            "影视",
                            "视频",
                            "媒体库",
                            "资源库",
                            "movies",
                            "movie",
                            "tv",
                            "tvshows",
                            "tv shows",
                            "series",
                            "anime",
                            "video",
                            "videos",
                            "media",
                            "share",
                            "downloads"));

    static final class CleanedMediaName {
        final String title;
        final String year;
        final String qualityBadge;

        CleanedMediaName(String title, String year, String qualityBadge) {
            this.title = title == null ? "" : title.trim();
            this.year = year == null ? "" : year.trim();
            this.qualityBadge = qualityBadge == null ? "" : qualityBadge.trim();
        }
    }

    static final class ScrapedMeta {
        final String posterUrl;
        final String year;
        final String rating;
        final String overview;
        final boolean isSeriesHint;

        ScrapedMeta(
                String posterUrl,
                String year,
                String rating,
                String overview,
                boolean isSeriesHint) {
            this.posterUrl = posterUrl == null ? "" : posterUrl.trim();
            this.year = year == null ? "" : year.trim();
            this.rating = rating == null ? "" : rating.trim();
            this.overview = overview == null ? "" : overview.trim();
            this.isSeriesHint = isSeriesHint;
        }
    }

    static final class WallEntry {
        final String vodId;
        final String cleanTitle;
        final String rawName;
        final String year;
        final String qualityBadge;
        final boolean isSeries;
        final int episodeCount;
        final long totalBytes;
        final String localCover;
        ScrapedMeta scraped;

        WallEntry(
                String vodId,
                String cleanTitle,
                String rawName,
                String year,
                String qualityBadge,
                boolean isSeries,
                int episodeCount,
                long totalBytes,
                String localCover) {
            this.vodId = vodId;
            this.cleanTitle = cleanTitle;
            this.rawName = rawName;
            this.year = year;
            this.qualityBadge = qualityBadge;
            this.isSeries = isSeries;
            this.episodeCount = episodeCount;
            this.totalBytes = totalBytes;
            this.localCover = localCover == null ? "" : localCover.trim();
        }
    }

    private static final class CachedWall {
        final List<WallEntry> entries;
        final long expiresAtMs;

        CachedWall(List<WallEntry> entries, long expiresAtMs) {
            this.entries = entries;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final String[] VIDEO_EXTS = {
        ".mp4", ".mkv", ".m4v", ".webm", ".avi", ".mov", ".flv", ".ts", ".m2ts", ".rmvb", ".wmv",
        ".mpg", ".mpeg", ".3gp", ".m3u8", ".iso"
    };
    private static final String[] SUBTITLE_EXTS = {".srt", ".ass", ".ssa", ".vtt"};
    private static final String[] COVER_NAMES = {
        "poster.jpg",
        "poster.png",
        "poster.webp",
        "cover.jpg",
        "cover.png",
        "folder.jpg",
        "folder.png",
        "fanart.jpg",
        "backdrop.jpg"
    };

    static final class MountConfig {
        final String id;
        final String name;
        final String baseUrl;
        final String rootPath;
        final String username;
        final String password;
        final String token;
        final String folderPassword;

        MountConfig(
                String id,
                String name,
                String baseUrl,
                String rootPath,
                String username,
                String password,
                String token,
                String folderPassword) {
            this.baseUrl = normalizeBaseUrl(baseUrl);
            this.rootPath = normalizePath(rootPath);
            this.username = username == null ? "" : username.trim();
            this.id =
                    id != null && !id.trim().isEmpty()
                            ? id.trim()
                            : generateMountId(this.baseUrl, this.rootPath, this.username);
            String cleanName = name == null ? "" : name.trim();
            this.name = cleanName.isEmpty() ? defaultNameForUrl(this.baseUrl) : cleanName;
            this.password = password == null ? "" : password;
            this.token = token == null ? "" : token.trim();
            this.folderPassword = folderPassword == null ? "" : folderPassword;
        }

        String apiUri() {
            return PREFIX + id;
        }

        String siteKey() {
            return "alist_" + id;
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("baseUrl", baseUrl);
            o.put("rootPath", rootPath);
            o.put("username", username);
            o.put("password", password);
            o.put("token", token);
            o.put("folderPassword", folderPassword);
            return o;
        }

        static MountConfig fromJson(JSONObject o) {
            if (o == null) return null;
            String url = Cms.optSafeString(o, "baseUrl");
            if (url.trim().isEmpty()) return null;
            return new MountConfig(
                    Cms.optSafeString(o, "id"),
                    Cms.optSafeString(o, "name"),
                    url,
                    Cms.optSafeString(o, "rootPath", "/"),
                    Cms.optSafeString(o, "username"),
                    Cms.optSafeString(o, "password"),
                    Cms.optSafeString(o, "token"),
                    Cms.optSafeString(o, "folderPassword"));
        }
    }

    static final class FsItem {
        final String name;
        final String path;
        final boolean isDir;
        final long size;
        final String thumb;
        final String sign;
        final String rawUrl;
        final Map<String, String> headers;

        FsItem(
                String name,
                String path,
                boolean isDir,
                long size,
                String thumb,
                String sign,
                String rawUrl) {
            this(name, path, isDir, size, thumb, sign, rawUrl, null);
        }

        FsItem(
                String name,
                String path,
                boolean isDir,
                long size,
                String thumb,
                String sign,
                String rawUrl,
                Map<String, String> headers) {
            this.name = name == null ? "" : name;
            this.path = normalizePath(path);
            this.isDir = isDir;
            this.size = Math.max(0L, size);
            this.thumb = thumb == null ? "" : thumb.trim();
            this.sign = sign == null ? "" : sign.trim();
            this.rawUrl = rawUrl == null ? "" : rawUrl.trim();
            this.headers =
                    headers == null || headers.isEmpty()
                            ? Collections.<String, String>emptyMap()
                            : Collections.unmodifiableMap(
                                    new LinkedHashMap<String, String>(headers));
        }
    }

    static final class ListResult {
        final List<FsItem> items;
        final int total;

        ListResult(List<FsItem> items, int total) {
            this.items = items;
            this.total = Math.max(items.size(), total);
        }
    }

    private final Client client;
    private final MainActivity activity;

    AlistEngine(MainActivity activity, Cms.Site site) throws Exception {
        MountConfig cfg = AlistAccounts.find(activity, site != null ? site.api : "");
        if (cfg == null) {
            throw new IOException("未找到对应的 OpenList / AList 挂载配置，请在「资源库 → 挂载 OpenList / AList」重新添加");
        }
        this.activity = activity;
        this.client = new Client(cfg);
    }

    AlistEngine(MountConfig config) {
        this.activity = null;
        this.client = new Client(config);
    }

    static String parseMountId(String api) {
        if (api == null) return "";
        if (api.startsWith(PREFIX)) {
            return api.substring(PREFIX.length()).trim();
        }
        return api.trim();
    }

    static String generateMountId(String baseUrl, String rootPath) {
        return generateMountId(baseUrl, rootPath, "");
    }

    static String generateMountId(String baseUrl, String rootPath, String username) {
        String user = username == null ? "" : username.trim();
        String seed =
                normalizeBaseUrl(baseUrl)
                        + "|"
                        + normalizePath(rootPath)
                        + (user.isEmpty() ? "" : "|" + user);
        return NetdiskStore.sha256Hex(seed).substring(0, 16);
    }

    static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (!s.regionMatches(true, 0, "http://", 0, 7)
                && !s.regionMatches(true, 0, "https://", 0, 8)) {
            s = "http://" + s;
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    static String defaultNameForUrl(String baseUrl) {
        try {
            URI u = URI.create(baseUrl);
            String host = u.getHost();
            if (host != null && !host.isEmpty()) {
                return u.getPort() > 0 ? host + ":" + u.getPort() : host;
            }
        } catch (Exception ignored) {
        }
        return "AList";
    }

    static String normalizePath(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "/";
        String s = raw.trim().replace('\\', '/');
        while (s.contains("//")) {
            s = s.replace("//", "/");
        }
        if (!s.startsWith("/")) s = "/" + s;
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    static String joinPath(String parent, String child) {
        String p = normalizePath(parent);
        String c = child == null ? "" : child.trim().replace('\\', '/');
        while (c.startsWith("/")) c = c.substring(1);
        if (c.isEmpty()) return p;
        return "/".equals(p) ? "/" + c : p + "/" + c;
    }

    static String parentPath(String path) {
        String p = normalizePath(path);
        int slash = p.lastIndexOf('/');
        if (slash <= 0) return "/";
        return p.substring(0, slash);
    }

    static String fileName(String path) {
        String p = normalizePath(path);
        int slash = p.lastIndexOf('/');
        return slash >= 0 && slash + 1 < p.length() ? p.substring(slash + 1) : p;
    }

    static String stripExtension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        if (dot > 0 && name.length() - dot <= 6) {
            return name.substring(0, dot);
        }
        return name;
    }

    static boolean isVideoFile(String name) {
        if (name == null || name.isEmpty()) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String ext : VIDEO_EXTS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    static boolean isSubtitleFile(String name) {
        if (name == null || name.isEmpty()) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String ext : SUBTITLE_EXTS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    static boolean isCoverImage(String name) {
        if (name == null || name.isEmpty()) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String cover : COVER_NAMES) {
            if (lower.equals(cover)) return true;
        }
        return false;
    }

    static String encodePathSegments(String path) {
        String norm = normalizePath(path);
        if ("/".equals(norm)) return "/";
        String[] parts = norm.substring(1).split("/");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            sb.append('/');
            try {
                sb.append(URLEncoder.encode(part, "UTF-8").replace("+", "%20"));
            } catch (Exception ignored) {
                sb.append(part);
            }
        }
        return sb.toString();
    }

    static String buildDirectDownloadUrl(String baseUrl, String path, String sign) {
        String base = normalizeBaseUrl(baseUrl);
        if (base.isEmpty()) return "";
        String url = base + "/d" + encodePathSegments(path);
        if (sign != null && !sign.trim().isEmpty()) {
            try {
                url += "?sign=" + URLEncoder.encode(sign.trim(), "UTF-8");
            } catch (Exception ignored) {
                url += "?sign=" + sign.trim();
            }
        }
        return url;
    }

    static String formatFileSize(long bytes) {
        if (bytes <= 0) return "";
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return (bytes / 1024L) + " KB";
    }

    /** Natural numeric-aware comparator so S01E2 sorts before S01E10. */
    static int naturalCompare(String a, String b) {
        String sa = a == null ? "" : a;
        String sb = b == null ? "" : b;
        int ia = 0, ib = 0;
        int na = sa.length(), nb = sb.length();
        while (ia < na && ib < nb) {
            char ca = sa.charAt(ia);
            char cb = sb.charAt(ib);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int za = ia;
                while (za < na && sa.charAt(za) == '0') za++;
                int zb = ib;
                while (zb < nb && sb.charAt(zb) == '0') zb++;
                int ea = za;
                while (ea < na && Character.isDigit(sa.charAt(ea))) ea++;
                int eb = zb;
                while (eb < nb && Character.isDigit(sb.charAt(eb))) eb++;
                int lenDiff = (ea - za) - (eb - zb);
                if (lenDiff != 0) return lenDiff;
                for (int k = 0; k < ea - za; k++) {
                    int diff = sa.charAt(za + k) - sb.charAt(zb + k);
                    if (diff != 0) return diff;
                }
                ia = ea;
                ib = eb;
            } else {
                int diff = Character.toLowerCase(ca) - Character.toLowerCase(cb);
                if (diff != 0) return diff;
                ia++;
                ib++;
            }
        }
        return (na - ia) - (nb - ib);
    }

    static List<FsItem> matchSiblingSubtitles(String videoName, List<FsItem> siblings) {
        List<FsItem> matched = new ArrayList<>();
        if (videoName == null || siblings == null || siblings.isEmpty()) return matched;
        String stem = stripExtension(videoName).toLowerCase(Locale.ROOT);
        int videoEp = HistoryResumeMatcher.extractEpisodeNumber(videoName);
        int videoCount = 0;
        List<FsItem> allSubs = new ArrayList<>();
        for (FsItem item : siblings) {
            if (item == null || item.isDir) continue;
            if (isVideoFile(item.name)) videoCount++;
            else if (isSubtitleFile(item.name)) allSubs.add(item);
        }
        if (allSubs.isEmpty()) return matched;
        for (FsItem sub : allSubs) {
            String subStem = stripExtension(sub.name).toLowerCase(Locale.ROOT);
            boolean stemMatch =
                    !stem.isEmpty() && (subStem.equals(stem) || subStem.startsWith(stem + "."));
            boolean epMatch =
                    videoEp > 0 && HistoryResumeMatcher.extractEpisodeNumber(sub.name) == videoEp;
            boolean singleMovieSub = videoCount <= 1;
            if (stemMatch || epMatch || singleMovieSub) {
                matched.add(sub);
            }
        }
        Collections.sort(
                matched,
                new Comparator<FsItem>() {
                    @Override
                    public int compare(FsItem x, FsItem y) {
                        int sx = subtitleSortWeight(x.name);
                        int sy = subtitleSortWeight(y.name);
                        if (sx != sy) return Integer.compare(sy, sx);
                        return naturalCompare(x.name, y.name);
                    }
                });
        return matched;
    }

    private static int subtitleSortWeight(String name) {
        String bucket = SubtitlePreferenceStore.detectLangBucket(name);
        if ("zh-hans-bi".equals(bucket)) return 5;
        if ("zh-hans".equals(bucket)) return 4;
        if ("zh".equals(bucket)) return 3;
        if ("zh-hant-bi".equals(bucket) || "zh-hant".equals(bucket)) return 2;
        return 1;
    }

    static final class Client {
        final MountConfig config;
        private volatile String activeToken;
        private final Map<String, List<FsItem>> dirCache = new ConcurrentHashMap<>();

        Client(MountConfig config) {
            this.config = config;
            this.activeToken = config.token;
        }

        private synchronized String ensureToken(boolean forceRefresh) throws IOException {
            if (!forceRefresh && activeToken != null && !activeToken.isEmpty()) {
                return activeToken;
            }
            if ((!forceRefresh || config.username.isEmpty()) && !config.token.isEmpty()) {
                activeToken = config.token;
                return activeToken;
            }
            if (config.username.isEmpty()) {
                return "";
            }
            try {
                JSONObject body =
                        new JSONObject()
                                .put("username", config.username)
                                .put("password", config.password);
                JSONObject resp = rawPost("/api/auth/login", body, "");
                int code = resp.optInt("code", -1);
                if (code != 200) {
                    String msg = Cms.optSafeString(resp, "message", "登录失败");
                    throw new IOException("AList 登录失败：" + msg);
                }
                JSONObject data = resp.optJSONObject("data");
                String tok = data != null ? Cms.optSafeString(data, "token") : "";
                if (tok.isEmpty()) {
                    throw new IOException("AList 未返回有效登录凭据");
                }
                activeToken = tok;
                return tok;
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("AList 认证失败：" + e.getMessage(), e);
            }
        }

        private static boolean isSameOriginUri(URI a, URI b) {
            if (a == null || b == null) return false;
            if (a.getScheme() == null || b.getScheme() == null) return false;
            if (a.getHost() == null || b.getHost() == null) return false;
            int pa =
                    a.getPort() > 0
                            ? a.getPort()
                            : ("https".equalsIgnoreCase(a.getScheme()) ? 443 : 80);
            int pb =
                    b.getPort() > 0
                            ? b.getPort()
                            : ("https".equalsIgnoreCase(b.getScheme()) ? 443 : 80);
            return a.getScheme().equalsIgnoreCase(b.getScheme())
                    && a.getHost().equalsIgnoreCase(b.getHost())
                    && pa == pb;
        }

        private JSONObject rawPost(String apiPath, JSONObject payload, String authToken)
                throws IOException {
            String target = config.baseUrl + apiPath;
            URI originUri = URI.create(config.baseUrl);
            byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            for (int hop = 0; hop < 6; hop++) {
                HttpURLConnection conn = null;
                try {
                    URL targetUrl = new URL(target);
                    String proto = targetUrl.getProtocol();
                    if (!("http".equalsIgnoreCase(proto) || "https".equalsIgnoreCase(proto))) {
                        throw new IOException("AList 请求协议无效");
                    }
                    URI curUri = targetUrl.toURI();
                    if (!isSameOriginUri(originUri, curUri)) {
                        throw new IOException("AList 拒绝跨源重定向以保护凭据");
                    }
                    conn = ProxyAddress.openHttpConnection(targetUrl);
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setDoOutput(true);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                    conn.setRequestProperty("Accept", "application/json");
                    conn.setRequestProperty("User-Agent", Cms.USER_AGENT);
                    if (authToken != null && !authToken.isEmpty()) {
                        conn.setRequestProperty("Authorization", authToken);
                    }
                    conn.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(bytes);
                    }
                    int status = conn.getResponseCode();
                    if (status == 301
                            || status == 302
                            || status == 303
                            || status == 307
                            || status == 308) {
                        String loc = conn.getHeaderField("Location");
                        if (loc == null || loc.trim().isEmpty()) {
                            throw new IOException("AList 重定向地址缺失（HTTP " + status + "）");
                        }
                        URL nextUrl = new URL(targetUrl, loc.trim());
                        String nextProto = nextUrl.getProtocol();
                        if (!("http".equalsIgnoreCase(nextProto)
                                || "https".equalsIgnoreCase(nextProto))) {
                            throw new IOException("AList 重定向协议无效");
                        }
                        if (!isSameOriginUri(originUri, nextUrl.toURI())) {
                            throw new IOException("AList 拒绝跨源重定向以保护凭据");
                        }
                        target = nextUrl.toExternalForm();
                        continue;
                    }
                    InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                    String text = readBoundedUtf8(in);
                    if (text.isEmpty()) {
                        if (status == 401 || status == 403) {
                            throw new IOException("AList 认证失败或无访问权限（HTTP " + status + "）");
                        }
                        throw new IOException("AList 服务返回空响应（HTTP " + status + "）");
                    }
                    try {
                        return new JSONObject(text);
                    } catch (Exception badJson) {
                        if (status == 401 || status == 403) {
                            throw new IOException("AList 认证失败或无访问权限（HTTP " + status + "）");
                        }
                        throw new IOException("AList 响应格式无效（非 JSON，HTTP " + status + "）", badJson);
                    }
                } catch (IOException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IOException("AList 响应解析失败：" + e.getMessage(), e);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
            throw new IOException("AList 重定向次数过多");
        }

        private JSONObject postApi(String apiPath, JSONObject payload) throws IOException {
            String tok = ensureToken(false);
            JSONObject resp = rawPost(apiPath, payload, tok);
            int code = resp.optInt("code", -1);
            if (code == 401 && !config.username.isEmpty()) {
                activeToken = "";
                tok = ensureToken(true);
                resp = rawPost(apiPath, payload, tok);
                code = resp.optInt("code", -1);
            }
            if (code == 401 || code == 403) {
                String msg = Cms.optSafeString(resp, "message", "认证失败或权限不足");
                throw new IOException("AList 认证失败：" + msg);
            }
            if (code != 200) {
                String msg = Cms.optSafeString(resp, "message", "错误码 " + code);
                throw new IOException("AList 接口异常：" + msg);
            }
            return resp;
        }

        ListResult listDirectory(String path, int page, int perPage) throws IOException {
            return listDirectory(path, page, perPage, false);
        }

        ListResult listDirectory(String path, int page, int perPage, boolean refresh)
                throws IOException {
            String norm = normalizePath(path);
            try {
                JSONObject payload =
                        new JSONObject()
                                .put("path", norm)
                                .put("password", config.folderPassword)
                                .put("page", Math.max(1, page))
                                .put("per_page", Math.max(1, perPage))
                                .put("refresh", refresh);
                JSONObject resp = postApi("/api/fs/list", payload);
                JSONObject data = resp.optJSONObject("data");
                if (data == null) {
                    throw new IOException("AList 目录接口响应缺少 data 字段，请确认地址是否为 AList 服务");
                }
                if (!data.has("content")) {
                    throw new IOException("AList 目录接口响应缺少 content 字段，请确认地址是否为有效 AList 服务");
                }
                if (data.isNull("content")) {
                    if (!data.has("total") || data.optInt("total", -1) != 0) {
                        throw new IOException("AList 目录接口响应格式无效（content 为空且缺少合法 total）");
                    }
                } else if (data.optJSONArray("content") == null) {
                    throw new IOException("AList 目录接口响应格式无效（content 非数组）");
                }
                List<FsItem> items = new ArrayList<>();
                int total = data.optInt("total", 0);
                JSONArray content = data.optJSONArray("content");
                if (content != null) {
                    for (int i = 0; i < content.length(); i++) {
                        JSONObject o = content.optJSONObject(i);
                        if (o == null) continue;
                        String name = Cms.optSafeString(o, "name");
                        if (name.isEmpty()) continue;
                        boolean isDir = o.optBoolean("is_dir", false);
                        long size = o.optLong("size", 0L);
                        String thumb = Cms.optSafeString(o, "thumb");
                        String sign = Cms.optSafeString(o, "sign");
                        String rawUrl = Cms.optSafeString(o, "raw_url");
                        items.add(
                                new FsItem(
                                        name,
                                        joinPath(norm, name),
                                        isDir,
                                        size,
                                        thumb,
                                        sign,
                                        rawUrl));
                    }
                }
                if (page == 1 && !items.isEmpty()) {
                    dirCache.put(norm, items);
                }
                return new ListResult(items, total);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("读取 AList 目录失败：" + e.getMessage(), e);
            }
        }

        FsItem getFile(String path) throws IOException {
            String norm = normalizePath(path);
            try {
                JSONObject payload =
                        new JSONObject().put("path", norm).put("password", config.folderPassword);
                JSONObject resp = postApi("/api/fs/get", payload);
                JSONObject data = resp.optJSONObject("data");
                if (data == null) throw new IOException("AList 未返回文件详情");
                String name = Cms.optSafeString(data, "name", fileName(norm));
                boolean isDir = data.optBoolean("is_dir", false);
                long size = data.optLong("size", 0L);
                String thumb = Cms.optSafeString(data, "thumb");
                String sign = Cms.optSafeString(data, "sign");
                String rawUrl = Cms.optSafeString(data, "raw_url");
                Map<String, String> itemHeaders = new LinkedHashMap<>();
                JSONObject hdrObj = data.optJSONObject("header");
                if (hdrObj != null) {
                    java.util.Iterator<String> keys = hdrObj.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        String v = Cms.optSafeString(hdrObj, k);
                        if (!k.isEmpty() && !v.isEmpty()) itemHeaders.put(k, v);
                    }
                }
                return new FsItem(name, norm, isDir, size, thumb, sign, rawUrl, itemHeaders);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("获取 AList 文件地址失败：" + e.getMessage(), e);
            }
        }

        void mkdir(String path) throws IOException {
            String norm = normalizePath(path);
            try {
                JSONObject payload = new JSONObject().put("path", norm);
                postApi("/api/fs/mkdir", payload);
            } catch (IOException e) {
                // Ignore already-exists error so mkdir is idempotent.
                String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
                if (!msg.contains("exist") && !msg.contains("已存在")) throw e;
            } catch (Exception e) {
                throw new IOException("创建 AList 目录失败：" + e.getMessage(), e);
            }
        }

        void uploadBytes(String path, byte[] data) throws IOException {
            if (data == null || data.length == 0) throw new IOException("上传内容为空");
            String norm = normalizePath(path);
            String tok = ensureToken(false);
            URI originUri = URI.create(config.baseUrl);
            String target = config.baseUrl + "/api/fs/put";
            for (int attempt = 0; attempt < 3; attempt++) {
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(target);
                    if (!isSameOriginUri(originUri, url.toURI())) {
                        throw new IOException("AList 拒绝跨源重定向以保护凭据");
                    }
                    conn = ProxyAddress.openHttpConnection(url);
                    conn.setRequestMethod("PUT");
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setDoOutput(true);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("Content-Type", "application/octet-stream");
                    conn.setRequestProperty(
                            "File-Path", URLEncoder.encode(norm, "UTF-8").replace("+", "%20"));
                    conn.setRequestProperty("As-Task", "false");
                    conn.setRequestProperty("User-Agent", Cms.USER_AGENT);
                    if (config.folderPassword != null && !config.folderPassword.isEmpty()) {
                        conn.setRequestProperty("Password", config.folderPassword);
                    }
                    if (tok != null && !tok.isEmpty()) {
                        conn.setRequestProperty("Authorization", tok);
                    }
                    conn.setFixedLengthStreamingMode(data.length);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(data);
                    }
                    int status = conn.getResponseCode();
                    if ((status == 307 || status == 308) && attempt < 2) {
                        String loc = conn.getHeaderField("Location");
                        if (loc != null && !loc.trim().isEmpty()) {
                            URL nextUrl = new URL(url, loc.trim());
                            if (!isSameOriginUri(originUri, nextUrl.toURI())) {
                                throw new IOException("AList 拒绝跨源重定向以保护凭据");
                            }
                            target = nextUrl.toExternalForm();
                            continue;
                        }
                    }
                    InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                    String text = readBoundedUtf8(in);
                    if (!text.trim().startsWith("{")) {
                        throw new IOException("AList 上传响应非 JSON（HTTP " + status + "）");
                    }
                    JSONObject resp = new JSONObject(text);
                    int code = resp.optInt("code", -1);
                    if (code == 401 && attempt == 0 && !config.username.isEmpty()) {
                        activeToken = "";
                        tok = ensureToken(true);
                        continue;
                    }
                    if (status >= 200 && status < 300 && code == 200) {
                        return;
                    }
                    throw new IOException(
                            "AList 上传失败：" + Cms.optSafeString(resp, "message", "HTTP " + status));
                } catch (IOException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IOException("AList 上传失败：" + e.getMessage(), e);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
            throw new IOException("AList 上传失败：重定向次数过多");
        }

        String downloadText(String path, int maxBytes) throws IOException {
            FsItem item = getFile(path);
            String downloadUrl = resolvePlayableUrl(item);
            if (downloadUrl == null || downloadUrl.isEmpty()) {
                throw new IOException("AList 未返回有效下载地址");
            }
            int limit =
                    Math.max(4096, Math.min(Cms.MAX_JSON, maxBytes > 0 ? maxBytes : Cms.MAX_JSON));
            String current = downloadUrl;
            String tok = currentAuthToken();
            for (int hop = 0; hop < 8; hop++) {
                HttpURLConnection conn = ProxyAddress.openHttpConnection(new URL(current));
                try {
                    conn.setRequestMethod("GET");
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setInstanceFollowRedirects(false);
                    Map<String, String> hdrs = new LinkedHashMap<>(item.headers);
                    if (!hdrs.containsKey("User-Agent")) hdrs.put("User-Agent", Cms.USER_AGENT);
                    boolean sameOrig = isSameOrigin(current);
                    if (sameOrig
                            && tok != null
                            && !tok.isEmpty()
                            && !hdrs.containsKey("Authorization")) {
                        hdrs.put("Authorization", tok);
                    }
                    if (sameOrig
                            && config.folderPassword != null
                            && !config.folderPassword.isEmpty()) {
                        hdrs.put("Password", config.folderPassword);
                    }
                    for (Map.Entry<String, String> e : hdrs.entrySet()) {
                        String k = e.getKey();
                        String v = e.getValue();
                        if (k == null || v == null) continue;
                        if (hop > 0
                                && !sameOrig
                                && ("Authorization".equalsIgnoreCase(k)
                                        || "Cookie".equalsIgnoreCase(k)
                                        || "Password".equalsIgnoreCase(k))) {
                            continue;
                        }
                        conn.setRequestProperty(k, v);
                    }
                    int status = conn.getResponseCode();
                    if (status == 301
                            || status == 302
                            || status == 303
                            || status == 307
                            || status == 308) {
                        String loc = conn.getHeaderField("Location");
                        if (loc == null || loc.trim().isEmpty()) {
                            throw new IOException("AList 下载重定向缺少地址（HTTP " + status + "）");
                        }
                        current = new URL(new URL(current), loc.trim()).toExternalForm();
                        continue;
                    }
                    if (status < 200 || status >= 300) {
                        throw new IOException("AList 下载失败（HTTP " + status + "）");
                    }
                    try (InputStream in = conn.getInputStream()) {
                        return Cms.read(in, limit);
                    }
                } finally {
                    conn.disconnect();
                }
            }
            throw new IOException("AList 下载重定向次数过多");
        }

        ListResult searchFiles(String keywords, int page, int perPage) throws IOException {
            String q = keywords == null ? "" : keywords.trim();
            if (q.isEmpty()) return new ListResult(Collections.<FsItem>emptyList(), 0);
            try {
                JSONObject resp;
                try {
                    resp = postSearch(q, 2, page, perPage);
                } catch (IOException scopeError) {
                    resp = postSearch(q, 0, page, perPage);
                }
                JSONObject data = resp.optJSONObject("data");
                List<FsItem> items = new ArrayList<>();
                int total = 0;
                if (data != null) {
                    total = data.optInt("total", 0);
                    JSONArray content = data.optJSONArray("content");
                    if (content != null) {
                        for (int i = 0; i < content.length(); i++) {
                            JSONObject o = content.optJSONObject(i);
                            if (o == null) continue;
                            String name = Cms.optSafeString(o, "name");
                            String parent = Cms.optSafeString(o, "parent", config.rootPath);
                            boolean isDir = o.optBoolean("is_dir", false);
                            if (name.isEmpty()) continue;
                            if (!isDir && !isVideoFile(name)) continue;
                            items.add(
                                    new FsItem(
                                            name,
                                            joinPath(parent, name),
                                            isDir,
                                            o.optLong("size", 0L),
                                            Cms.optSafeString(o, "thumb"),
                                            Cms.optSafeString(o, "sign"),
                                            Cms.optSafeString(o, "raw_url")));
                        }
                    }
                }
                return new ListResult(items, total);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("AList 搜索失败：" + e.getMessage(), e);
            }
        }

        private JSONObject postSearch(String keywords, int scope, int page, int perPage)
                throws Exception {
            JSONObject payload =
                    new JSONObject()
                            .put("parent", config.rootPath)
                            .put("keywords", keywords)
                            .put("scope", scope)
                            .put("page", Math.max(1, page))
                            .put("password", config.folderPassword)
                            .put("per_page", Math.max(1, perPage));
            return postApi("/api/fs/search", payload);
        }

        int testConnection() throws IOException {
            ListResult res = listDirectory(config.rootPath, 1, 20);
            return res.total;
        }

        List<FsItem> cachedSiblings(String dirPath) {
            return dirCache.get(normalizePath(dirPath));
        }

        String resolvePlayableUrl(FsItem item) {
            if (item == null) return "";
            if (!item.rawUrl.isEmpty()) {
                if (Cms.isHttp(item.rawUrl)) {
                    return item.rawUrl;
                }
                if (item.rawUrl.startsWith("//")) {
                    String scheme = config.baseUrl.startsWith("https://") ? "https:" : "http:";
                    return scheme + item.rawUrl;
                }
                if (item.rawUrl.startsWith("/")) {
                    try {
                        URI baseUri = URI.create(config.baseUrl);
                        String basePath = baseUri.getPath() == null ? "" : baseUri.getPath();
                        String rel = item.rawUrl;
                        if (!basePath.isEmpty() && !rel.startsWith(basePath + "/")) {
                            rel = basePath + rel;
                        }
                        return new URL(new URL(config.baseUrl + "/"), rel).toExternalForm();
                    } catch (Exception ignored) {
                    }
                }
            }
            return buildDirectDownloadUrl(config.baseUrl, item.path, item.sign);
        }

        boolean isSameOrigin(String url) {
            if (url == null || url.isEmpty()) return false;
            try {
                URI a = URI.create(config.baseUrl);
                URI b = URI.create(url);
                int pa =
                        a.getPort() > 0
                                ? a.getPort()
                                : ("https".equalsIgnoreCase(a.getScheme()) ? 443 : 80);
                int pb =
                        b.getPort() > 0
                                ? b.getPort()
                                : ("https".equalsIgnoreCase(b.getScheme()) ? 443 : 80);
                return a.getScheme() != null
                        && a.getScheme().equalsIgnoreCase(b.getScheme())
                        && a.getHost() != null
                        && a.getHost().equalsIgnoreCase(b.getHost())
                        && pa == pb;
            } catch (Exception ignored) {
                return false;
            }
        }

        String currentAuthToken() {
            return activeToken == null ? "" : activeToken;
        }

        String findFolderCover(List<FsItem> items) {
            if (items == null) return "";
            for (FsItem item : items) {
                if (item != null && !item.isDir && isCoverImage(item.name)) {
                    return resolvePlayableUrl(item);
                }
            }
            return "";
        }

        private static String readBoundedUtf8(InputStream in) throws IOException {
            if (in == null) return "";
            try (InputStream stream = in) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int total = 0;
                int n;
                while ((n = stream.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_RESPONSE_BYTES) {
                        throw new IOException("AList 响应体超过上限");
                    }
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        }
    }

    @Override
    public String home() throws Exception {
        ListResult res = client.listDirectory(client.config.rootPath, 1, 100);
        JSONArray classes = new JSONArray();
        classes.put(new JSONObject().put("type_id", WALL_ALL).put("type_name", "海报墙"));
        classes.put(new JSONObject().put("type_id", WALL_MOVIE).put("type_name", "电影"));
        classes.put(new JSONObject().put("type_id", WALL_SERIES).put("type_name", "剧集"));
        classes.put(
                new JSONObject()
                        .put("type_id", client.config.rootPath)
                        .put("type_name", "📁 根目录"));
        List<FsItem> dirs = new ArrayList<>();
        for (FsItem item : res.items) {
            if (item.isDir && !isNoiseDirName(item.name)) dirs.add(item);
        }
        Collections.sort(dirs, (a, b) -> naturalCompare(a.name, b.name));
        for (FsItem dir : dirs) {
            classes.put(
                    new JSONObject()
                            .put("type_id", dir.path)
                            .put("type_name", "📁 " + dir.name));
        }
        JSONArray initialWall = buildPosterWallPageJson(WALL_ALL, 1, 48, res.items);
        if (initialWall.length() == 0) {
            initialWall = toVodArray(res.items, client.findFolderCover(res.items));
        }
        JSONObject out = new JSONObject();
        out.put("class", classes);
        out.put("list", initialWall);
        return out.toString();
    }

    @Override
    public String homeVideos() throws Exception {
        return category(WALL_ALL, 1);
    }

    @Override
    public String category(String id, int page) throws Exception {
        int safePage = Math.max(1, page);
        if (id == null
                || id.trim().isEmpty()
                || WALL_ALL.equals(id)
                || WALL_MOVIE.equals(id)
                || WALL_SERIES.equals(id)) {
            String wallKind = (id == null || id.trim().isEmpty()) ? WALL_ALL : id.trim();
            int perPage = 48;
            List<WallEntry> filtered = filterWallEntries(ensurePosterWallScanned(null), wallKind);
            if (filtered.isEmpty() && WALL_ALL.equals(wallKind)) {
                ListResult fallback =
                        client.listDirectory(client.config.rootPath, safePage, 60);
                int fbPages = Math.max(1, (fallback.total + 59) / 60);
                return new JSONObject()
                        .put("page", safePage)
                        .put("pagecount", fbPages)
                        .put("limit", 60)
                        .put("total", fallback.total)
                        .put(
                                "list",
                                toVodArray(
                                        fallback.items, client.findFolderCover(fallback.items)))
                        .toString();
            }
            int total = filtered.size();
            int pageCount = Math.max(1, (total + perPage - 1) / perPage);
            int from = Math.min(total, (safePage - 1) * perPage);
            int to = Math.min(total, from + perPage);
            List<WallEntry> slice = filtered.subList(from, to);
            enrichWallEntriesMetadata(slice);
            JSONArray arr = new JSONArray();
            for (WallEntry e : slice) {
                arr.put(wallEntryToVodJson(e));
            }
            return new JSONObject()
                    .put("page", safePage)
                    .put("pagecount", pageCount)
                    .put("limit", perPage)
                    .put("total", total)
                    .put("list", arr)
                    .toString();
        }
        String targetPath = normalizePath(id);
        int perPage = 60;
        ListResult res = client.listDirectory(targetPath, safePage, perPage);
        String cover = client.findFolderCover(res.items);
        int pageCount = Math.max(1, (res.total + perPage - 1) / perPage);
        return new JSONObject()
                .put("page", safePage)
                .put("pagecount", pageCount)
                .put("limit", perPage)
                .put("total", res.total)
                .put("list", toVodArray(res.items, cover))
                .toString();
    }

    @Override
    public String search(String term, int page) throws Exception {
        int perPage = 30;
        ListResult res = client.searchFiles(term, Math.max(1, page), perPage);
        int pageCount = Math.max(1, (res.total + perPage - 1) / perPage);
        return new JSONObject()
                .put("page", Math.max(1, page))
                .put("pagecount", pageCount)
                .put("limit", perPage)
                .put("total", res.total)
                .put("list", toVodArray(res.items, ""))
                .toString();
    }

    @Override
    public String detail(String id) throws Exception {
        if (id != null && id.startsWith(MEDIA_DIR_PREFIX)) {
            String dirPath = normalizePath(id.substring(MEDIA_DIR_PREFIX.length()));
            return detailForMediaDirectory(id, dirPath);
        }
        if (id != null && id.startsWith(SERIES_GROUP_PREFIX)) {
            String payload = id.substring(SERIES_GROUP_PREFIX.length());
            int bar = payload.lastIndexOf('|');
            String dirPath = normalizePath(bar > 0 ? payload.substring(0, bar) : payload);
            String seriesKey = bar > 0 ? payload.substring(bar + 1) : "";
            return detailForSeriesGroup(id, dirPath, seriesKey);
        }
        String filePath = normalizePath(id);
        String parent = parentPath(filePath);
        List<FsItem> siblings = null;
        try {
            siblings = client.listDirectory(parent, 1, 200).items;
        } catch (Exception ignored) {
        }
        List<FsItem> videos = new ArrayList<>();
        String cover = "";
        if (siblings != null) {
            cover = client.findFolderCover(siblings);
            for (FsItem item : siblings) {
                if (!item.isDir && isVideoFile(item.name)) {
                    videos.add(item);
                }
            }
            Collections.sort(videos, (a, b) -> naturalCompare(a.name, b.name));
        }

        FsItem target = null;
        for (FsItem v : videos) {
            if (filePath.equals(v.path)) {
                target = v;
                break;
            }
        }
        if (target == null) {
            target = client.getFile(filePath);
            if (!target.isDir) {
                videos.add(0, target);
            }
        }

        String rawDisplayTitle;
        String remarks;
        if (videos.size() > 1 && !"/".equals(parent)) {
            rawDisplayTitle = fileName(parent);
            remarks = "共 " + videos.size() + " 集 · OpenList";
        } else {
            rawDisplayTitle = stripExtension(target.name);
            String sz = formatFileSize(target.size);
            remarks = sz.isEmpty() ? "OpenList 直连" : sz + " · OpenList";
        }
        CleanedMediaName cleaned = cleanMediaTitleAndYear(rawDisplayTitle);
        String vodName = cleaned.title.isEmpty() ? rawDisplayTitle : cleaned.title;
        ScrapedMeta meta = lookupOrScrapeMetadata(vodName, cleaned.year, videos.size() > 1);

        StringBuilder playUrl = new StringBuilder();
        for (int i = 0; i < videos.size(); i++) {
            FsItem ep = videos.get(i);
            if (i > 0) playUrl.append('#');
            String epLabel = stripExtension(ep.name).replace("$", " ").replace("#", " ").trim();
            if (epLabel.isEmpty()) epLabel = "第" + (i + 1) + "集";
            playUrl.append(epLabel).append('$').append(ep.path);
        }

        String pic =
                !target.thumb.isEmpty()
                        ? target.thumb
                        : (!cover.isEmpty() ? cover : (meta != null ? meta.posterUrl : ""));
        String desc =
                meta != null && !meta.overview.isEmpty()
                        ? meta.overview
                        : ("OpenList 路径：" + filePath);
        JSONObject vod =
                new JSONObject()
                        .put("vod_id", filePath)
                        .put("vod_name", vodName)
                        .put("vod_pic", pic)
                        .put("vod_year", meta != null && !meta.year.isEmpty() ? meta.year : cleaned.year)
                        .put("vod_remarks", remarks)
                        .put("vod_content", desc)
                        .put("vod_play_from", "OpenList 原画")
                        .put("vod_play_url", playUrl.toString());
        if (meta != null && !meta.rating.isEmpty()) {
            vod.put("vod_douban_score", meta.rating);
        }
        return new JSONObject().put("list", new JSONArray().put(vod)).toString();
    }

    private String detailForMediaDirectory(String vodId, String dirPath) throws Exception {
        ListResult top = client.listDirectory(dirPath, 1, 300);
        String cover = client.findFolderCover(top.items);
        List<FsItem> allVideos = new ArrayList<>();
        List<FsItem> seasonDirs = new ArrayList<>();
        for (FsItem item : top.items) {
            if (item == null) continue;
            if (!item.isDir && isVideoFile(item.name)) {
                allVideos.add(item);
            } else if (item.isDir && !isNoiseDirName(item.name)) {
                seasonDirs.add(item);
            }
        }
        if (allVideos.isEmpty() || hasSeasonSubdirs(seasonDirs)) {
            Collections.sort(seasonDirs, (a, b) -> naturalCompare(a.name, b.name));
            int cap = Math.min(12, seasonDirs.size());
            for (int i = 0; i < cap; i++) {
                FsItem sd = seasonDirs.get(i);
                try {
                    ListResult sub = client.listDirectory(sd.path, 1, 300);
                    if (cover.isEmpty()) cover = client.findFolderCover(sub.items);
                    for (FsItem sf : sub.items) {
                        if (sf != null && !sf.isDir && isVideoFile(sf.name)) {
                            allVideos.add(sf);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        Collections.sort(allVideos, (a, b) -> naturalCompare(a.path, b.path));
        String folderTitle = fileName(dirPath);
        CleanedMediaName cleaned = cleanMediaTitleAndYear(folderTitle);
        String vodName = cleaned.title.isEmpty() ? folderTitle : cleaned.title;
        boolean isSeries = allVideos.size() > 1;
        ScrapedMeta meta = lookupOrScrapeMetadata(vodName, cleaned.year, isSeries);
        StringBuilder playUrl = new StringBuilder();
        for (int i = 0; i < allVideos.size(); i++) {
            FsItem ep = allVideos.get(i);
            if (i > 0) playUrl.append('#');
            String epLabel = stripExtension(ep.name).replace("$", " ").replace("#", " ").trim();
            if (epLabel.isEmpty()) epLabel = "第" + (i + 1) + "集";
            playUrl.append(epLabel).append('$').append(ep.path);
        }
        String pic = !cover.isEmpty() ? cover : (meta != null ? meta.posterUrl : "");
        String remarks =
                isSeries
                        ? ("共 " + allVideos.size() + " 集 · OpenList")
                        : (allVideos.size() == 1
                                ? formatFileSize(allVideos.get(0).size) + " · OpenList"
                                : "OpenList");
        JSONObject vod =
                new JSONObject()
                        .put("vod_id", vodId)
                        .put("vod_name", vodName)
                        .put("vod_pic", pic)
                        .put("vod_year", meta != null && !meta.year.isEmpty() ? meta.year : cleaned.year)
                        .put("vod_remarks", remarks)
                        .put(
                                "vod_content",
                                meta != null && !meta.overview.isEmpty()
                                        ? meta.overview
                                        : ("OpenList 目录：" + dirPath))
                        .put("vod_play_from", "OpenList 原画")
                        .put("vod_play_url", playUrl.toString());
        if (meta != null && !meta.rating.isEmpty()) {
            vod.put("vod_douban_score", meta.rating);
        }
        return new JSONObject().put("list", new JSONArray().put(vod)).toString();
    }

    private String detailForSeriesGroup(String vodId, String dirPath, String seriesTitle)
            throws Exception {
        ListResult res = client.listDirectory(dirPath, 1, 300);
        String cover = client.findFolderCover(res.items);
        List<FsItem> matched = new ArrayList<>();
        for (FsItem item : res.items) {
            if (item == null || item.isDir || !isVideoFile(item.name)) continue;
            CleanedMediaName cn = cleanMediaTitleAndYear(stripExtension(item.name));
            if (seriesTitle.isEmpty() || seriesTitle.equalsIgnoreCase(cn.title)) {
                matched.add(item);
            }
        }
        Collections.sort(matched, (a, b) -> naturalCompare(a.name, b.name));
        ScrapedMeta meta = lookupOrScrapeMetadata(seriesTitle, "", true);
        StringBuilder playUrl = new StringBuilder();
        for (int i = 0; i < matched.size(); i++) {
            FsItem ep = matched.get(i);
            if (i > 0) playUrl.append('#');
            String epLabel = stripExtension(ep.name).replace("$", " ").replace("#", " ").trim();
            if (epLabel.isEmpty()) epLabel = "第" + (i + 1) + "集";
            playUrl.append(epLabel).append('$').append(ep.path);
        }
        String pic = !cover.isEmpty() ? cover : (meta != null ? meta.posterUrl : "");
        JSONObject vod =
                new JSONObject()
                        .put("vod_id", vodId)
                        .put("vod_name", seriesTitle)
                        .put("vod_pic", pic)
                        .put("vod_year", meta != null ? meta.year : "")
                        .put("vod_remarks", "共 " + matched.size() + " 集 · OpenList")
                        .put(
                                "vod_content",
                                meta != null && !meta.overview.isEmpty()
                                        ? meta.overview
                                        : ("OpenList 剧集目录：" + dirPath))
                        .put("vod_play_from", "OpenList 原画")
                        .put("vod_play_url", playUrl.toString());
        if (meta != null && !meta.rating.isEmpty()) {
            vod.put("vod_douban_score", meta.rating);
        }
        return new JSONObject().put("list", new JSONArray().put(vod)).toString();
    }

    @Override
    public String player(String flag, String id) throws Exception {
        String filePath = normalizePath(id);
        FsItem item = client.getFile(filePath);
        String directUrl = client.resolvePlayableUrl(item);
        if (directUrl.isEmpty()) {
            throw new IOException("AList 未返回可播放直链");
        }
        JSONObject headers = new JSONObject();
        headers.put("User-Agent", Cms.USER_AGENT);
        for (Map.Entry<String, String> h : item.headers.entrySet()) {
            if (h.getKey() != null && h.getValue() != null) {
                headers.put(h.getKey(), h.getValue());
            }
        }
        String tok = client.currentAuthToken();
        if (!tok.isEmpty() && client.isSameOrigin(directUrl) && !headers.has("Authorization")) {
            headers.put("Authorization", tok);
        }
        JSONObject out = new JSONObject();
        out.put("parse", 0);
        out.put("url", directUrl);
        out.put("header", headers);

        // Attach matching sibling external subtitles (.srt / .ass / .vtt) automatically
        String parent = parentPath(filePath);
        List<FsItem> siblings = client.cachedSiblings(parent);
        if (siblings == null) {
            try {
                siblings = client.listDirectory(parent, 1, 200).items;
            } catch (Exception ignored) {
            }
        }
        List<FsItem> subs = matchSiblingSubtitles(item.name, siblings);
        if (!subs.isEmpty()) {
            JSONArray subArr = new JSONArray();
            int limit = Math.min(4, subs.size());
            for (int i = 0; i < limit; i++) {
                FsItem sub = subs.get(i);
                String subUrl = client.resolvePlayableUrl(sub);
                if (subUrl.isEmpty()) continue;
                String langBucket = SubtitlePreferenceStore.detectLangBucket(sub.name);
                String lang = langBucket.startsWith("zh") ? "zh" : "und";
                subArr.put(
                        new JSONObject()
                                .put("name", "外挂 · " + sub.name)
                                .put("url", subUrl)
                                .put("language", lang));
            }
            if (subArr.length() > 0) {
                out.put("subtitles", subArr);
            }
        }
        return out.toString();
    }

    private JSONArray toVodArray(List<FsItem> items, String folderCover) throws Exception {
        List<FsItem> dirs = new ArrayList<>();
        List<FsItem> videos = new ArrayList<>();
        for (FsItem item : items) {
            if (item == null) continue;
            if (item.isDir) dirs.add(item);
            else if (isVideoFile(item.name)) videos.add(item);
        }
        Collections.sort(dirs, (a, b) -> naturalCompare(a.name, b.name));
        Collections.sort(videos, (a, b) -> naturalCompare(a.name, b.name));

        JSONArray arr = new JSONArray();
        for (FsItem dir : dirs) {
            arr.put(
                    new JSONObject()
                            .put("vod_id", dir.path)
                            .put("vod_name", dir.name)
                            .put("vod_pic", dir.thumb)
                            .put("vod_remarks", "文件夹")
                            .put("vod_tag", "folder"));
        }
        for (FsItem vid : videos) {
            String sz = formatFileSize(vid.size);
            arr.put(
                    new JSONObject()
                            .put("vod_id", vid.path)
                            .put("vod_name", stripExtension(vid.name))
                            .put("vod_pic", !vid.thumb.isEmpty() ? vid.thumb : folderCover)
                            .put("vod_remarks", sz.isEmpty() ? "视频" : sz));
        }
        return arr;
    }

    static boolean isNoiseDirName(String name) {
        if (name == null) return true;
        String t = name.trim();
        if (t.isEmpty() || t.startsWith(".")) return true;
        String low = t.toLowerCase(Locale.ROOT);
        return low.equals("@eadir")
                || low.equals("#recycle")
                || low.equals("recycle")
                || low.equals("lost+found")
                || low.equals("subtitles")
                || low.equals("subs")
                || low.equals("字幕")
                || low.equals("sample")
                || low.equals("extras");
    }

    static boolean isGenericContainerDir(String dirName) {
        if (dirName == null) return true;
        String clean =
                dirName.trim()
                        .replaceAll("^[\\[【\\(（]+|[\\]】\\)）]+$", "")
                        .trim()
                        .toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) return true;
        if (GENERIC_CONTAINER_DIRS.contains(clean)) return true;
        return clean.endsWith("网盘")
                || clean.endsWith("云盘")
                || clean.endsWith("合集")
                || clean.endsWith("专区")
                || clean.endsWith("目录")
                || clean.endsWith("分类");
    }

    private static boolean hasSeasonSubdirs(List<FsItem> dirs) {
        if (dirs == null || dirs.isEmpty()) return false;
        for (FsItem d : dirs) {
            if (d != null && SEASON_SUBDIR_RE.matcher(d.name.trim()).matches()) {
                return true;
            }
        }
        return false;
    }

    static CleanedMediaName cleanMediaTitleAndYear(String rawName) {
        if (rawName == null) return new CleanedMediaName("", "", "");
        String s = rawName.trim();
        while (true) {
            Matcher m = LEADING_BRACKET_TAG_RE.matcher(s);
            if (!m.find()) break;
            String rest = s.substring(m.end()).trim();
            if (rest.isEmpty()) break;
            s = rest;
        }
        String low = rawName.toLowerCase(Locale.ROOT);
        String badge = "";
        if (low.contains("2160p") || low.contains("4k") || low.contains("uhd")) badge = "4K";
        else if (low.contains("1080p")) badge = "1080P";
        if (low.contains("dovi")
                || low.contains("dolby")
                || low.contains("杜比")) {
            badge = badge.isEmpty() ? "杜比" : (badge + " · 杜比");
        } else if (low.contains("hdr")) {
            badge = badge.isEmpty() ? "HDR" : (badge + " · HDR");
        }

        String year = "";
        Matcher ym = YEAR_TOKEN_RE.matcher(s);
        int yearCut = -1;
        while (ym.find()) {
            String cand = ym.group(1);
            if (ym.start() >= 2) {
                year = cand;
                yearCut = ym.start();
                break;
            }
        }
        String head = yearCut > 0 ? s.substring(0, yearCut) : s;
        head = RELEASE_JUNK_TAIL_RE.matcher(head).replaceFirst("");
        // Strip episode tokens like S01E01 / E01 / 第01集 from series file names.
        head = SERIES_SE_TAIL_RE.matcher(head).replaceFirst("");
        head = SERIES_EP_TAIL_RE.matcher(head).replaceFirst("");
        head =
                head.replace('.', ' ')
                        .replace('_', ' ')
                        .replaceAll("[\\(（\\[【]\\s*$", "")
                        .replaceAll("\\s{2,}", " ")
                        .trim();
        // If bilingual "中文名 English Title", prefer clean CJK prefix for accurate poster scraping.
        Matcher cjkLead = BILINGUAL_CJK_LEAD_RE.matcher(head);
        if (cjkLead.matches()) {
            String cjkOnly = cjkLead.group(1).trim();
            if (cjkOnly.length() >= 2) head = cjkOnly;
        }
        if (head.isEmpty()) {
            head = stripExtension(rawName).trim();
        }
        return new CleanedMediaName(head, year, badge);
    }

    private JSONArray buildPosterWallPageJson(
            String wallKind, int page, int perPage, List<FsItem> preloadedRoot) throws Exception {
        List<WallEntry> all = ensurePosterWallScanned(preloadedRoot);
        List<WallEntry> filtered = filterWallEntries(all, wallKind);
        if (filtered.isEmpty()) return new JSONArray();
        int from = Math.min(filtered.size(), (Math.max(1, page) - 1) * perPage);
        int to = Math.min(filtered.size(), from + perPage);
        List<WallEntry> slice = filtered.subList(from, to);
        enrichWallEntriesMetadata(slice);
        JSONArray arr = new JSONArray();
        for (WallEntry e : slice) {
            arr.put(wallEntryToVodJson(e));
        }
        return arr;
    }

    private static List<WallEntry> filterWallEntries(List<WallEntry> all, String wallKind) {
        if (all == null || all.isEmpty()) return Collections.emptyList();
        if (WALL_MOVIE.equals(wallKind)) {
            List<WallEntry> out = new ArrayList<>();
            for (WallEntry e : all) if (!e.isSeries) out.add(e);
            return out;
        }
        if (WALL_SERIES.equals(wallKind)) {
            List<WallEntry> out = new ArrayList<>();
            for (WallEntry e : all) if (e.isSeries) out.add(e);
            return out;
        }
        return all;
    }

    private List<WallEntry> ensurePosterWallScanned(List<FsItem> preloadedRoot) {
        String cacheKey = client.config.id + "|" + client.config.rootPath;
        long now = System.currentTimeMillis();
        CachedWall hit = WALL_CACHE.get(cacheKey);
        if (hit != null && now < hit.expiresAtMs && !hit.entries.isEmpty()) {
            return hit.entries;
        }
        List<WallEntry> built = new ArrayList<>();
        try {
            List<FsItem> rootItems =
                    preloadedRoot != null
                            ? preloadedRoot
                            : client.listDirectory(client.config.rootPath, 1, 120).items;
            collectWallEntriesFromDir(client.config.rootPath, rootItems, 0, built);
        } catch (Exception ignored) {
        }
        if (!built.isEmpty()) {
            WALL_CACHE.put(cacheKey, new CachedWall(Collections.unmodifiableList(built), now + WALL_CACHE_TTL_MS));
        }
        return built;
    }

    private void collectWallEntriesFromDir(
            String dirPath, List<FsItem> items, int depth, List<WallEntry> out) {
        if (items == null || items.isEmpty() || out.size() >= 240) return;
        String localCover = client.findFolderCover(items);
        List<FsItem> subDirs = new ArrayList<>();
        List<FsItem> videos = new ArrayList<>();
        for (FsItem it : items) {
            if (it == null) continue;
            if (it.isDir) {
                if (!isNoiseDirName(it.name)) subDirs.add(it);
            } else if (isVideoFile(it.name)) {
                videos.add(it);
            }
        }
        Collections.sort(subDirs, (a, b) -> naturalCompare(a.name, b.name));
        Collections.sort(videos, (a, b) -> naturalCompare(a.name, b.name));

        // 1. Group loose video files in this directory into series groups or standalone movies.
        if (!videos.isEmpty()) {
            Map<String, List<FsItem>> bySeriesTitle = new LinkedHashMap<>();
            List<FsItem> standalone = new ArrayList<>();
            for (FsItem v : videos) {
                String stem = stripExtension(v.name);
                EpisodeNameCleaner.CleanedEpisode ce =
                        EpisodeNameCleaner.clean(stem, "", Integer.MAX_VALUE);
                boolean looksEpisodic =
                        ce.episodeNumber != Integer.MAX_VALUE
                                || EPISODIC_STEM_RE.matcher(stem).find();
                if (looksEpisodic) {
                    CleanedMediaName cn = cleanMediaTitleAndYear(stem);
                    String key = cn.title.isEmpty() ? fileName(dirPath) : cn.title;
                    List<FsItem> list = bySeriesTitle.get(key);
                    if (list == null) {
                        list = new ArrayList<>();
                        bySeriesTitle.put(key, list);
                    }
                    list.add(v);
                } else {
                    standalone.add(v);
                }
            }
            for (Map.Entry<String, List<FsItem>> e : bySeriesTitle.entrySet()) {
                List<FsItem> eps = e.getValue();
                if (eps.size() == 1) {
                    standalone.add(eps.get(0));
                    continue;
                }
                CleanedMediaName cn = cleanMediaTitleAndYear(stripExtension(eps.get(0).name));
                long bytes = 0L;
                String thumb = localCover;
                for (FsItem ep : eps) {
                    bytes += ep.size;
                    if (thumb.isEmpty() && !ep.thumb.isEmpty()) thumb = ep.thumb;
                }
                out.add(
                        new WallEntry(
                                SERIES_GROUP_PREFIX + dirPath + "|" + e.getKey(),
                                e.getKey(),
                                e.getKey(),
                                cn.year,
                                cn.qualityBadge,
                                true,
                                eps.size(),
                                bytes,
                                thumb));
            }
            for (FsItem mov : standalone) {
                CleanedMediaName cn = cleanMediaTitleAndYear(stripExtension(mov.name));
                out.add(
                        new WallEntry(
                                mov.path,
                                cn.title,
                                mov.name,
                                cn.year,
                                cn.qualityBadge,
                                false,
                                1,
                                mov.size,
                                !mov.thumb.isEmpty() ? mov.thumb : localCover));
            }
        }

        if (depth >= 2 || subDirs.isEmpty() || out.size() >= 240) return;

        // 2. Fetch child directories concurrently to classify dedicated show/movie folders vs
        // container folders (such as /夸克网盘/电影, /夸克网盘/剧集).
        int cap = Math.min(depth == 0 ? 18 : 28, subDirs.size());
        List<Future<ListResult>> futures = new ArrayList<>(cap);
        for (int i = 0; i < cap; i++) {
            final FsItem sd = subDirs.get(i);
            futures.add(SCAN_POOL.submit(() -> client.listDirectory(sd.path, 1, 100)));
        }
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(6500L);
        for (int i = 0; i < cap && out.size() < 240; i++) {
            FsItem sd = subDirs.get(i);
            List<FsItem> children = null;
            long remNs = Math.max(40_000_000L, deadlineNs - System.nanoTime());
            try {
                ListResult lr = futures.get(i).get(remNs, TimeUnit.NANOSECONDS);
                if (lr != null) children = lr.items;
            } catch (Throwable ignored) {
                futures.get(i).cancel(false);
            }
            if (children == null || children.isEmpty()) continue;

            int childVideos = 0;
            long childVideoBytes = 0L;
            List<FsItem> grandDirs = new ArrayList<>();
            for (FsItem ch : children) {
                if (ch == null) continue;
                if (ch.isDir) {
                    if (!isNoiseDirName(ch.name)) grandDirs.add(ch);
                } else if (isVideoFile(ch.name)) {
                    childVideos++;
                    childVideoBytes += ch.size;
                }
            }
            boolean genericBucket = isGenericContainerDir(sd.name);
            boolean seasonLayout = !genericBucket && hasSeasonSubdirs(grandDirs);
            if (!genericBucket && (childVideos > 0 || seasonLayout)) {
                CleanedMediaName cn = cleanMediaTitleAndYear(sd.name);
                String childCover = client.findFolderCover(children);
                if (childCover.isEmpty()) childCover = sd.thumb;
                boolean isSeries = childVideos > 1 || seasonLayout;
                out.add(
                        new WallEntry(
                                MEDIA_DIR_PREFIX + sd.path,
                                cn.title,
                                sd.name,
                                cn.year,
                                cn.qualityBadge,
                                isSeries,
                                childVideos,
                                childVideoBytes,
                                childCover));
            } else {
                collectWallEntriesFromDir(sd.path, children, depth + 1, out);
            }
        }
    }

    private void enrichWallEntriesMetadata(List<WallEntry> slice) {
        if (slice == null || slice.isEmpty()) return;
        List<WallEntry> missing = new ArrayList<>();
        for (WallEntry e : slice) {
            String key = e.cleanTitle.toLowerCase(Locale.ROOT) + "|" + e.year;
            ScrapedMeta hit = SCRAPE_META_CACHE.get(key);
            if (hit != null) {
                e.scraped = hit;
            } else if (!e.cleanTitle.isEmpty()) {
                missing.add(e);
            }
        }
        if (missing.isEmpty()) return;
        List<Future<ScrapedMeta>> tasks = new ArrayList<>(missing.size());
        for (final WallEntry target : missing) {
            tasks.add(
                    SCAN_POOL.submit(
                            () ->
                                    lookupOrScrapeMetadata(
                                            target.cleanTitle, target.year, target.isSeries)));
        }
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3800L);
        for (int i = 0; i < missing.size(); i++) {
            long remNs = Math.max(25_000_000L, deadlineNs - System.nanoTime());
            try {
                ScrapedMeta m = tasks.get(i).get(remNs, TimeUnit.NANOSECONDS);
                if (m != null) missing.get(i).scraped = m;
            } catch (Throwable ignored) {
                tasks.get(i).cancel(false);
            }
        }
    }

    private ScrapedMeta lookupOrScrapeMetadata(
            String cleanTitle, String yearHint, boolean preferSeries) {
        if (cleanTitle == null || cleanTitle.trim().isEmpty()) return null;
        if (activity != null && activity.privateMode) return null;
        String normTitle = SeasonParser.stripSeriesEditionSuffix(cleanTitle).trim();
        if (normTitle.isEmpty()) normTitle = cleanTitle.trim();
        String cacheKey = normTitle.toLowerCase(Locale.ROOT) + "|" + (yearHint == null ? "" : yearHint);
        ScrapedMeta cached = SCRAPE_META_CACHE.get(cacheKey);
        if (cached != null) return cached;

        // 1. TMDB artwork + rating + overview (when running inside MainActivity)
        if (activity != null && TmdbService.isAllowedForArtwork(activity)) {
            try {
                String enc = URLEncoder.encode(normTitle, "UTF-8");
                String endpoint =
                        (preferSeries ? "/search/tv" : "/search/multi")
                                + "?language=zh-CN&include_adult=false&query="
                                + enc
                                + (yearHint != null && yearHint.length() == 4
                                        ? (preferSeries
                                                ? "&first_air_date_year=" + yearHint
                                                : "&year=" + yearHint)
                                        : "");
                JSONObject res = TmdbService.studioJson(activity, endpoint);
                JSONArray results = res == null ? null : res.optJSONArray("results");
                if ((results == null || results.length() == 0) && yearHint != null && !yearHint.isEmpty()) {
                    res =
                            TmdbService.studioJson(
                                    activity,
                                    "/search/multi?language=zh-CN&include_adult=false&query="
                                            + enc);
                    results = res == null ? null : res.optJSONArray("results");
                }
                if (results != null) {
                    for (int i = 0; i < results.length(); i++) {
                        JSONObject r = results.optJSONObject(i);
                        if (r == null) continue;
                        String mt = r.optString("media_type", preferSeries ? "tv" : "movie");
                        if ("person".equalsIgnoreCase(mt)) continue;
                        String pPath = r.optString("poster_path", "").trim();
                        if (pPath.isEmpty()) continue;
                        String poster = TmdbService.imageUrl(activity, pPath, "w500");
                        String date =
                                r.optString(
                                        "first_air_date", r.optString("release_date", ""));
                        String yr = date.length() >= 4 ? date.substring(0, 4) : (yearHint == null ? "" : yearHint);
                        double vote = r.optDouble("vote_average", 0.0);
                        String score =
                                vote >= 1.0 && vote <= 10.0
                                        ? String.format(Locale.US, "%.1f", vote)
                                        : "";
                        String ov = r.optString("overview", "").trim();
                        ScrapedMeta found =
                                new ScrapedMeta(
                                        poster, yr, score, ov, "tv".equalsIgnoreCase(mt));
                        SCRAPE_META_CACHE.put(cacheKey, found);
                        return found;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // 2. Keyless Douban subject_suggest fallback (skip only in headless loopback unit mocks)
        try {
            String host = URI.create(client.config.baseUrl).getHost();
            if (activity != null || !ProxyAddress.isLoopbackHost(host)) {
                String enc = URLEncoder.encode(normTitle, "UTF-8");
                okhttp3.Request req =
                        new okhttp3.Request.Builder()
                                .url("https://movie.douban.com/j/subject_suggest?q=" + enc)
                                .header("Referer", "https://movie.douban.com/")
                                .header("User-Agent", Cms.MOBILE_USER_AGENT)
                                .build();
                try (okhttp3.Response resp =
                        MoviePlayer.mediaHttpClient().newCall(req).execute()) {
                    if (resp.isSuccessful() && resp.body() != null) {
                        String body = resp.body().string();
                        if (body != null && body.trim().startsWith("[")) {
                            JSONArray arr = new JSONArray(body);
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject it = arr.optJSONObject(i);
                                if (it == null) continue;
                                if ("celebrity".equalsIgnoreCase(it.optString("type", ""))) {
                                    continue;
                                }
                                String img =
                                        MobileCastAvatarService.upgradeToHdPhotoUrl(
                                                it.optString("img", ""), false);
                                if (img.isEmpty()) continue;
                                String yr = it.optString("year", yearHint == null ? "" : yearHint);
                                ScrapedMeta found =
                                        new ScrapedMeta(img, yr, "", "", preferSeries);
                                SCRAPE_META_CACHE.put(cacheKey, found);
                                return found;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private JSONObject wallEntryToVodJson(WallEntry e) throws Exception {
        ScrapedMeta m = e.scraped;
        String pic = !e.localCover.isEmpty() ? e.localCover : (m != null ? m.posterUrl : "");
        String yr = !e.year.isEmpty() ? e.year : (m != null ? m.year : "");
        StringBuilder rem = new StringBuilder();
        if (!e.qualityBadge.isEmpty()) rem.append(e.qualityBadge);
        if (e.isSeries && e.episodeCount > 0) {
            if (rem.length() > 0) rem.append(" · ");
            rem.append("共").append(e.episodeCount).append("集");
        } else if (!e.isSeries && e.totalBytes > 0L && rem.length() == 0) {
            rem.append(formatFileSize(e.totalBytes));
        }
        if (rem.length() == 0) rem.append(e.isSeries ? "剧集" : "电影");
        JSONObject o =
                new JSONObject()
                        .put("vod_id", e.vodId)
                        .put("vod_name", e.cleanTitle.isEmpty() ? e.rawName : e.cleanTitle)
                        .put("vod_pic", pic)
                        .put("vod_year", yr)
                        .put("vod_remarks", rem.toString());
        if (m != null && !m.rating.isEmpty()) {
            o.put("vod_douban_score", m.rating);
        }
        if (m != null && !m.overview.isEmpty()) {
            o.put("vod_content", m.overview);
        }
        return o;
    }

    @Override
    public boolean requiresExternalRuntime() {
        return false;
    }
}
