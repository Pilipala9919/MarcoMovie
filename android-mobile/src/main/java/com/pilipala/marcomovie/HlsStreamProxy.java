package com.pilipala.marcomovie;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loopback HLS proxy with real-time 256 KiB MPEG-TS sync detection (strips fake PNG/GIF/JPEG
 * disguise headers without full-segment buffering), nested playlist/key URI rewriting, and opt-in
 * heuristic discontinuity ad-block stripping.
 */
public final class HlsStreamProxy {
    static final int PROBE_LIMIT = 256 * 1024;
    private static final int FAST_PROBE_LIMIT = 1024;

    /**
     * Returns true only when the initial bytes look like an image/disguise container header
     * (PNG, JPEG, GIF, BMP, WEBP, ICO) that pirate HLS CDNs prepend in front of MPEG-TS packets.
     * Clean MPEG-TS (`0x47`), fMP4 (`ftyp`/`styp`/`moof`), or plain payloads return false so
     * segment delivery begins immediately after 1 KiB instead of stalling on 256 KiB pre-reads.
     */
    private static boolean looksLikeDisguisedImageHeader(byte[] buf, int len) {
        if (buf == null || len < 4) return false;
        int b0 = buf[0] & 0xFF;
        int b1 = buf[1] & 0xFF;
        int b2 = buf[2] & 0xFF;
        int b3 = buf[3] & 0xFF;
        if (b0 == 0x47) return false; // Clean MPEG-TS sync byte at offset 0
        // PNG: 89 50 4E 47
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true;
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true;
        // GIF: 'G' 'I' 'F' '8'
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true;
        // BMP: 'B' 'M'
        if (b0 == 0x42 && b1 == 0x4D) return true;
        // RIFF/WEBP: 'R' 'I' 'F' 'F'
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) return true;
        // ICO: 00 00 01 00
        return b0 == 0x00 && b1 == 0x00 && b2 == 0x01 && b3 == 0x00;
    }

    static final int TS_PACKET_SIZE = 188;
    private static final int MAX_SESSIONS = 64;
    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern EXTINF_DURATION =
            Pattern.compile("^#EXTINF:([0-9]+(?:\\.[0-9]+)?)");

    public static final class AdStripStats {
        public final int strippedBlocks;
        public final int strippedSegments;
        public final double strippedDurationSec;

        AdStripStats(int strippedBlocks, int strippedSegments, double strippedDurationSec) {
            this.strippedBlocks = strippedBlocks;
            this.strippedSegments = strippedSegments;
            this.strippedDurationSec = strippedDurationSec;
        }

        public boolean hasStrippedAds() {
            return strippedSegments > 0 && strippedDurationSec > 0.0;
        }

        public String summaryText() {
            if (!hasStrippedAds()) return "";
            int secs = Math.max(1, (int) Math.round(strippedDurationSec));
            return "已跳过 " + strippedBlocks + " 段广告（" + strippedSegments + " 切片 · 约 " + secs + " 秒）";
        }
    }

    static final class StripResult {
        final List<String> lines;
        final AdStripStats stats;

        StripResult(List<String> lines, AdStripStats stats) {
            this.lines = lines;
            this.stats = stats;
        }
    }

    static final class Session {
        final String id;
        final Map<String, String> headers;
        final boolean stripAds;
        final ConcurrentHashMap<Integer, String> idToUrl = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, Integer> urlToId = new ConcurrentHashMap<>();
        final AtomicInteger nextId = new AtomicInteger(0);
        volatile AdStripStats lastAdStripStats;
        volatile boolean adNoticeConsumed;

        Session(String id, Map<String, String> headers, boolean stripAds) {
            this.id = id;
            this.headers =
                    headers == null
                            ? Collections.emptyMap()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            this.stripAds = stripAds;
        }

        int registerUrl(String url) {
            Integer existing = urlToId.get(url);
            if (existing != null) return existing;
            int assigned = nextId.getAndIncrement();
            Integer raced = urlToId.putIfAbsent(url, assigned);
            if (raced != null) return raced;
            idToUrl.put(assigned, url);
            return assigned;
        }

        String resolveId(int index) {
            return idToUrl.get(index);
        }
    }

    private static final Map<String, Session> SESSIONS =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, Session>(32, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, Session> eldest) {
                            return size() > MAX_SESSIONS;
                        }
                    });
    private static final Map<String, Session> KCACHE_ALIAS =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, Session>(32, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, Session> eldest) {
                            return size() > MAX_SESSIONS;
                        }
                    });

    private HlsStreamProxy() {}

    public static boolean isHlsPlaylistPath(String path) {
        return "/hls".equals(path) || "/hls.m3u8".equals(path);
    }

    public static boolean isHlsSegmentPath(String path) {
        return "/seg".equals(path) || (path != null && path.startsWith("/seg."));
    }

    public static boolean isHlsRoutePath(String path) {
        return isHlsPlaylistPath(path) || isHlsSegmentPath(path);
    }

    public static boolean isLocalHlsProxyUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains("/hls?") || lower.contains("/hls.m3u8?");
    }

    static String segmentRouteForUrl(String resolvedUrl, boolean raw) {
        if (resolvedUrl != null && !resolvedUrl.isEmpty()) {
            String clean = resolvedUrl.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            if (clean.endsWith(".m4s")) return "/seg.m4s";
            if (clean.endsWith(".mp4") || clean.endsWith(".cmfv") || clean.endsWith(".cmfa")) {
                return "/seg.mp4";
            }
            if (clean.endsWith(".aac")) return "/seg.aac";
            if (clean.endsWith(".mp3")) return "/seg.mp3";
            if (clean.endsWith(".ac3") || clean.endsWith(".eac3")) return "/seg.ac3";
            if (clean.endsWith(".vtt")) return "/seg.vtt";
            if (clean.endsWith(".key")) return "/seg.key";
        }
        return raw ? "/seg.bin" : "/seg.ts";
    }

    public static boolean looksLikeHls(String url, String declaredMime) {
        if (declaredMime != null && declaredMime.toLowerCase(Locale.ROOT).contains("mpegurl")) {
            return true;
        }
        if (url == null || !Cms.isHttp(url)) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        if (ProxyAddress.isLoopbackHost(safeHost(url))
                && (lower.contains("/hls?")
                        || lower.contains("/hls.m3u8?")
                        || lower.contains("/seg?")
                        || lower.contains("/seg."))) {
            return false;
        }
        String path = lower.split("[?#]", 2)[0];
        return path.endsWith(".m3u8")
                || path.endsWith(".m3u")
                || lower.contains(".m3u8?")
                || lower.contains(".m3u8&");
    }

    private static String safeHost(String url) {
        try {
            return new URI(url).getHost();
        } catch (Exception ignored) {
            return "";
        }
    }

    public static String register(
            String playlistUrl, Map<String, String> headers, boolean stripAds) {
        LocalProxy.hlsRouteHandler = HlsStreamProxy::handle;
        String sid = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        Session session = new Session(sid, headers, stripAds);
        int rootId = session.registerUrl(playlistUrl);
        SESSIONS.put(sid, session);
        return buildLocalUrl("/hls.m3u8", sid, rootId, false);
    }

    /**
     * Resolves an active local {@code /hls?sid=...&t=...} proxy URL back to its upstream remote
     * playlist URL so LAN DLNA cast targets can fetch the stream directly.
     */
    public static String originalUrlForLocalUrl(String localUrl) {
        if (localUrl == null || localUrl.trim().isEmpty()) return "";
        try {
            URI u = new URI(localUrl.trim());
            String path = u.getPath();
            if (path == null || !path.startsWith("/hls")) return "";
            String query = u.getRawQuery();
            if (query == null || query.isEmpty()) return "";
            String sid = "";
            int targetId = 0;
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = pair.substring(0, eq);
                String v = pair.substring(eq + 1);
                if ("sid".equals(k)) {
                    sid = v;
                } else if ("t".equals(k)) {
                    try {
                        targetId = Integer.parseInt(v);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            if (sid.isEmpty()) return "";
            Session session = SESSIONS.get(sid);
            if (session == null) return "";
            String resolved = session.resolveId(targetId);
            return resolved == null ? "" : resolved;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Returns the captured upstream request headers for an active {@code /hls?sid=...} URL. */
    public static Map<String, String> headersForLocalUrl(String localUrl) {
        if (localUrl == null || localUrl.trim().isEmpty()) return Collections.emptyMap();
        try {
            URI u = new URI(localUrl.trim());
            String path = u.getPath();
            if (path == null || !path.startsWith("/hls")) return Collections.emptyMap();
            String query = u.getRawQuery();
            if (query == null || query.isEmpty()) return Collections.emptyMap();
            String sid = "";
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                if ("sid".equals(pair.substring(0, eq))) {
                    sid = pair.substring(eq + 1);
                    break;
                }
            }
            if (sid.isEmpty()) return Collections.emptyMap();
            Session session = SESSIONS.get(sid);
            return session != null && session.headers != null
                    ? session.headers
                    : Collections.emptyMap();
        } catch (Throwable ignored) {
            return Collections.emptyMap();
        }
    }

    /** Returns ad-strip statistics for an active {@code /hls?sid=...} local URL, or null. */
    public static AdStripStats adStripStatsForLocalUrl(String localUrl) {
        Session s = sessionForLocalUrl(localUrl);
        return s != null ? s.lastAdStripStats : null;
    }

    /** Consumes a one-shot user notification text if ads were stripped for this HLS session. */
    public static String consumeAdStripNoticeForLocalUrl(String localUrl) {
        Session s = sessionForLocalUrl(localUrl);
        if (s == null || s.adNoticeConsumed) return "";
        AdStripStats stats = s.lastAdStripStats;
        if (stats == null || !stats.hasStrippedAds()) return "";
        s.adNoticeConsumed = true;
        int secs = Math.max(1, (int) Math.round(stats.strippedDurationSec));
        return "已自动跳过 " + stats.strippedBlocks + " 段插播广告（约 " + secs + " 秒）";
    }

    private static Session sessionForLocalUrl(String localUrl) {
        if (localUrl == null || localUrl.trim().isEmpty()) return null;
        try {
            URI u = new URI(localUrl.trim());
            String path = u.getPath();
            if (path == null) return null;
            if (path.startsWith("/kcache/")) {
                String rest = path.substring("/kcache/".length());
                int slash = rest.indexOf('/');
                String kcacheSid = slash >= 0 ? rest.substring(0, slash) : rest;
                return kcacheSid.isEmpty() ? null : KCACHE_ALIAS.get(kcacheSid);
            }
            if (!path.startsWith("/hls")) return null;
            String query = u.getRawQuery();
            if (query == null || query.isEmpty()) return null;
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                if ("sid".equals(pair.substring(0, eq))) {
                    String sid = pair.substring(eq + 1);
                    return sid.isEmpty() ? null : SESSIONS.get(sid);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static String buildLocalUrl(String route, String sid, int targetId, boolean raw) {
        StringBuilder sb =
                new StringBuilder(ProxyAddress.base())
                        .append(route)
                        .append("?sid=")
                        .append(sid)
                        .append("&t=")
                        .append(targetId);
        if (raw) sb.append("&raw=1");
        String tok = ProxyAddress.token;
        if (tok != null && !tok.isEmpty()) {
            sb.append("&_mm_token=").append(tok);
        }
        return sb.toString();
    }

    /**
     * Locates the first MPEG-TS sync byte ({@code 0x47}) aligned on a 188-byte packet stride.
     * Returns {@code 0} if the buffer already begins with TS packets or if no valid TS sync stride
     * is present (e.g., fMP4 / AAC / WebVTT segments).
     */
    public static int findTsSyncOffset(byte[] buf, int length) {
        if (buf == null || length <= 0) return 0;
        int limit = Math.min(buf.length, Math.min(length, PROBE_LIMIT));
        if (limit >= TS_PACKET_SIZE * 2 + 1) {
            int maxStart = limit - TS_PACKET_SIZE * 2 - 1;
            for (int i = 0; i <= maxStart; i++) {
                if ((buf[i] & 0xFF) == 0x47
                        && (buf[i + TS_PACKET_SIZE] & 0xFF) == 0x47
                        && (buf[i + TS_PACKET_SIZE * 2] & 0xFF) == 0x47) {
                    return i;
                }
            }
        }
        if (limit >= TS_PACKET_SIZE + 1) {
            int maxStart = limit - TS_PACKET_SIZE - 1;
            for (int i = 0; i <= maxStart; i++) {
                if ((buf[i] & 0xFF) == 0x47 && (buf[i + TS_PACKET_SIZE] & 0xFF) == 0x47) {
                    return i;
                }
            }
        }
        return 0;
    }

    static String resolveUrl(String baseUrl, String relative) {
        if (relative == null) return "";
        String trimmed = relative.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return ProxyAddress.normalizeMediaHttpUrl(trimmed);
        }
        try {
            return ProxyAddress.normalizeMediaHttpUrl(
                    new URL(new URL(baseUrl), trimmed).toString());
        } catch (Exception ignored) {
            return trimmed;
        }
    }

    interface LinkRewriter {
        String rewrite(String resolvedUrl, boolean playlist, boolean raw);
    }

    static String rewritePlaylist(
            String content, String baseUrl, boolean stripAds, LinkRewriter rewriter) {
        return rewritePlaylist(content, baseUrl, stripAds, rewriter, null);
    }

    static String rewritePlaylist(
            String content,
            String baseUrl,
            boolean stripAds,
            LinkRewriter rewriter,
            AdStripStats[] outStats) {
        if (content == null) return "";
        String[] rawLines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<String> lines = new ArrayList<>(rawLines.length);
        Collections.addAll(lines, rawLines);
        if (stripAds) {
            StripResult res = stripDiscontinuityAdsDetailed(lines, baseUrl);
            lines = res.lines;
            if (outStats != null && outStats.length > 0) {
                outStats[0] = res.stats;
            }
        }
        StringBuilder out = new StringBuilder(content.length() + 512);
        boolean nextIsVariantPlaylist = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.trim();
            if (i > 0) out.append('\n');
            if (trimmed.isEmpty()) {
                out.append(line);
                continue;
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    nextIsVariantPlaylist = true;
                }
                if (trimmed.contains("URI=\"")) {
                    boolean isMediaPlaylistTag =
                            trimmed.startsWith("#EXT-X-MEDIA")
                                    || trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF");
                    Matcher m = URI_ATTR.matcher(line);
                    StringBuffer sb = new StringBuffer();
                    while (m.find()) {
                        String resolved = resolveUrl(baseUrl, m.group(1));
                        boolean isPlaylist = isMediaPlaylistTag;
                        String replacement =
                                Cms.isHttp(resolved)
                                        ? rewriter.rewrite(resolved, isPlaylist, !isPlaylist)
                                        : m.group(1);
                        m.appendReplacement(
                                sb, Matcher.quoteReplacement("URI=\"" + replacement + "\""));
                    }
                    m.appendTail(sb);
                    out.append(sb);
                } else {
                    out.append(line);
                }
            } else {
                String resolved = resolveUrl(baseUrl, trimmed);
                if (Cms.isHttp(resolved)) {
                    String cleanExt = resolved.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
                    boolean isPlaylist =
                            nextIsVariantPlaylist
                                    || cleanExt.endsWith(".m3u8")
                                    || cleanExt.endsWith(".m3u");
                    out.append(rewriter.rewrite(resolved, isPlaylist, false));
                } else {
                    out.append(line);
                }
                nextIsVariantPlaylist = false;
            }
        }
        return out.toString();
    }

    private static final class SegmentBlock {
        final List<String> lines = new ArrayList<>();
        int segmentCount;
        double durationSec;
        boolean adUrlHint;
        boolean explicitAdMarker;
        String hostPathPrefix = "";
        String stemSignature = "";
        String entryKeyLine = "";
        String activeKeyLine = "";
        String entryMapLine = "";
        String activeMapLine = "";
        boolean declaresKeyBeforeFirstSegment;
        boolean declaresMapBeforeFirstSegment;
        long firstSegmentSeq = -1L;
        int discontinuitiesBefore;
    }

    private static boolean isCueOutStartTag(String trimmed) {
        if (trimmed.startsWith("#EXT-X-CUE-OUT-CONT")) return false;
        if (trimmed.equals("#EXT-X-CUE-OUT")
                || trimmed.startsWith("#EXT-X-CUE-OUT:")
                || trimmed.startsWith("#EXT-X-CUE-OUT=")) {
            return true;
        }
        if (trimmed.startsWith("#EXT-X-SCTE35")) return true;
        return trimmed.startsWith("#EXT-X-DATERANGE:") && trimmed.contains("SCTE35-OUT");
    }

    private static boolean isImplicitIvAes128(String keyLine) {
        if (keyLine == null || keyLine.isEmpty()) return false;
        String upper = keyLine.toUpperCase(Locale.ROOT);
        return upper.contains("METHOD=AES-128")
                && !upper.contains(",IV=")
                && !upper.contains(" IV=");
    }

    private static String appendExplicitIv(String keyLine, long mediaSeq) {
        return keyLine + String.format(Locale.US, ",IV=0x%032x", mediaSeq);
    }

    private static void flushPendingPreBlockTags(
            List<String> pendingPreBlockTags, SegmentBlock target) {
        if (pendingPreBlockTags.isEmpty() || target == null) return;
        for (String tag : pendingPreBlockTags) {
            String tt = tag.trim();
            if (tt.startsWith("#EXT-X-KEY:")) {
                target.declaresKeyBeforeFirstSegment = true;
                target.activeKeyLine = tag;
            } else if (tt.startsWith("#EXT-X-MAP:")) {
                target.declaresMapBeforeFirstSegment = true;
                target.activeMapLine = tag;
            }
            target.lines.add(tag);
        }
        pendingPreBlockTags.clear();
    }

    /**
     * Conservative VOD discontinuity ad-block filter. Removes bounded short ad blocks separated by
     * {@code #EXT-X-DISCONTINUITY} (or explicit HLS ad markers {@code #EXT-X-CUE-OUT} /
     * {@code SCTE35}) based on explicit ad URL tokens, foreign CDN/directory prefixes (when a
     * single dominant feature prefix owns >=50% duration), encryption-key flips, or flanked
     * filename stem divergence. Never strips live streams, offset-less {@code #EXT-X-BYTERANGE}
     * playlists, or more than 40% of total VOD duration, and preserves {@code #EXT-X-KEY}
     * (including explicit IV injection for shifted implicit-IV AES-128 segments) and
     * {@code #EXT-X-MAP} state across stripped blocks.
     */
    static List<String> stripDiscontinuityAds(List<String> lines, String baseUrl) {
        return stripDiscontinuityAdsDetailed(lines, baseUrl).lines;
    }

    static StripResult stripDiscontinuityAdsDetailed(List<String> lines, String baseUrl) {
        AdStripStats emptyStats = new AdStripStats(0, 0, 0.0);
        boolean isVod = false;
        boolean hasDiscontinuity = false;
        boolean hasExplicitCueOut = false;
        long baseMediaSeq = 0L;
        int baseDiscontinuitySeq = 0;
        for (String line : lines) {
            String t = line.trim();
            if ("#EXT-X-ENDLIST".equals(t) || "#EXT-X-PLAYLIST-TYPE:VOD".equals(t)) {
                isVod = true;
            } else if ("#EXT-X-DISCONTINUITY".equals(t)) {
                hasDiscontinuity = true;
            } else if (isCueOutStartTag(t)) {
                hasExplicitCueOut = true;
            } else if (t.startsWith("#EXT-X-BYTERANGE:") && !t.contains("@")) {
                // Implicit running byte-range offsets depend on prior segments; never strip.
                return new StripResult(lines, emptyStats);
            } else if (t.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    baseMediaSeq =
                            Long.parseLong(t.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                } catch (NumberFormatException ignored) {
                }
            } else if (t.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
                try {
                    baseDiscontinuitySeq =
                            Integer.parseInt(
                                    t.substring("#EXT-X-DISCONTINUITY-SEQUENCE:".length()).trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (!isVod || (!hasDiscontinuity && !hasExplicitCueOut)) {
            return new StripResult(lines, emptyStats);
        }

        List<String> header = new ArrayList<>();
        List<String> footer = new ArrayList<>();
        List<SegmentBlock> blocks = new ArrayList<>();
        SegmentBlock current = null;
        boolean inFooter = false;
        double pendingDuration = 0.0;
        String runningKeyLine = "";
        String runningMapLine = "";
        List<String> pendingPreBlockTags = new ArrayList<>();
        long nextOrigSeq = baseMediaSeq;
        int discontinuitiesSeen = 0;

        for (String line : lines) {
            String t = line.trim();
            if ("#EXT-X-ENDLIST".equals(t)) {
                inFooter = true;
                footer.add(line);
                continue;
            }
            if (inFooter) {
                footer.add(line);
                continue;
            }
            if ("#EXT-X-DISCONTINUITY".equals(t)) {
                discontinuitiesSeen++;
                if (current == null || current.segmentCount > 0) {
                    current = new SegmentBlock();
                    current.entryKeyLine = runningKeyLine;
                    current.activeKeyLine = runningKeyLine;
                    current.entryMapLine = runningMapLine;
                    current.activeMapLine = runningMapLine;
                    current.discontinuitiesBefore = discontinuitiesSeen;
                    flushPendingPreBlockTags(pendingPreBlockTags, current);
                    blocks.add(current);
                } else {
                    current.discontinuitiesBefore = discontinuitiesSeen;
                }
                pendingDuration = 0.0;
                continue;
            }
            if (t.startsWith("#EXT-X-CUE-OUT-CONT")) {
                if (current != null) current.lines.add(line);
                continue;
            }
            if (isCueOutStartTag(t)) {
                if (current == null || current.segmentCount > 0) {
                    current = new SegmentBlock();
                    current.entryKeyLine = runningKeyLine;
                    current.activeKeyLine = runningKeyLine;
                    current.entryMapLine = runningMapLine;
                    current.activeMapLine = runningMapLine;
                    current.discontinuitiesBefore = discontinuitiesSeen;
                    flushPendingPreBlockTags(pendingPreBlockTags, current);
                    blocks.add(current);
                    pendingDuration = 0.0;
                }
                current.explicitAdMarker = true;
                current.lines.add(line);
                continue;
            }
            if (t.startsWith("#EXT-X-CUE-IN")) {
                if (current == null || current.segmentCount > 0) {
                    current = new SegmentBlock();
                    current.entryKeyLine = runningKeyLine;
                    current.activeKeyLine = runningKeyLine;
                    current.entryMapLine = runningMapLine;
                    current.activeMapLine = runningMapLine;
                    current.discontinuitiesBefore = discontinuitiesSeen;
                    flushPendingPreBlockTags(pendingPreBlockTags, current);
                    blocks.add(current);
                } else {
                    current.explicitAdMarker = false;
                }
                pendingDuration = 0.0;
                continue;
            }
            if (t.startsWith("#EXT-X-KEY:")) {
                runningKeyLine = line;
                if (current == null) {
                    // Defer attaching KEY to block 0 so stripping a pre-roll ad never leaks its
                    // key.
                    pendingPreBlockTags.add(line);
                    continue;
                }
                if (current.segmentCount == 0) {
                    current.declaresKeyBeforeFirstSegment = true;
                    current.entryKeyLine = line;
                }
                current.activeKeyLine = line;
                current.lines.add(line);
                continue;
            }
            if (t.startsWith("#EXT-X-MAP:")) {
                runningMapLine = line;
                if (current == null) {
                    pendingPreBlockTags.add(line);
                    continue;
                }
                if (current.segmentCount == 0) {
                    current.declaresMapBeforeFirstSegment = true;
                    current.entryMapLine = line;
                }
                current.activeMapLine = line;
                current.lines.add(line);
                continue;
            }
            boolean isSegmentMeta =
                    t.startsWith("#EXTINF:")
                            || t.startsWith("#EXT-X-BYTERANGE:")
                            || t.startsWith("#EXT-X-PROGRAM-DATE-TIME:");
            if (current == null && (isSegmentMeta || (!t.isEmpty() && !t.startsWith("#")))) {
                current = new SegmentBlock();
                current.entryKeyLine = runningKeyLine;
                current.activeKeyLine = runningKeyLine;
                current.entryMapLine = runningMapLine;
                current.activeMapLine = runningMapLine;
                current.discontinuitiesBefore = discontinuitiesSeen;
                flushPendingPreBlockTags(pendingPreBlockTags, current);
                blocks.add(current);
            }
            if (current == null) {
                header.add(line);
                continue;
            }
            current.lines.add(line);
            if (t.startsWith("#EXTINF:")) {
                Matcher m = EXTINF_DURATION.matcher(t);
                if (m.find()) {
                    try {
                        pendingDuration = Double.parseDouble(m.group(1));
                    } catch (NumberFormatException ignored) {
                        pendingDuration = 0.0;
                    }
                }
            } else if (!t.isEmpty() && !t.startsWith("#")) {
                if (current.firstSegmentSeq < 0L) {
                    current.firstSegmentSeq = nextOrigSeq;
                }
                nextOrigSeq++;
                current.segmentCount++;
                current.durationSec += pendingDuration;
                pendingDuration = 0.0;
                String resolved = resolveUrl(baseUrl, t);
                if (current.hostPathPrefix.isEmpty()) {
                    current.hostPathPrefix = urlPrefixSignature(resolved);
                }
                if (current.stemSignature.isEmpty()) {
                    current.stemSignature = segmentStemSignature(resolved);
                }
                if (hasAdUrlToken(resolved)) {
                    current.adUrlHint = true;
                }
            }
        }
        // Drop empty 0-segment placeholder blocks so flanking checks see real neighbors.
        List<SegmentBlock> nonEmptyBlocks = new ArrayList<>(blocks.size());
        for (SegmentBlock b : blocks) {
            if (b.segmentCount > 0) nonEmptyBlocks.add(b);
        }
        blocks = nonEmptyBlocks;
        if (blocks.size() < 2) return new StripResult(lines, emptyStats);

        Map<String, Double> prefixDurations = new LinkedHashMap<>();
        Map<String, Double> stemDurations = new LinkedHashMap<>();
        Map<String, Double> keyDurations = new LinkedHashMap<>();
        double totalDuration = 0.0;
        for (SegmentBlock b : blocks) {
            totalDuration += b.durationSec;
            if (!b.hostPathPrefix.isEmpty()) {
                Double prev = prefixDurations.get(b.hostPathPrefix);
                prefixDurations.put(b.hostPathPrefix, (prev == null ? 0.0 : prev) + b.durationSec);
            }
            if (!b.stemSignature.isEmpty()) {
                Double prev = stemDurations.get(b.stemSignature);
                stemDurations.put(b.stemSignature, (prev == null ? 0.0 : prev) + b.durationSec);
            }
            String keySig = keySignature(b.entryKeyLine);
            Double prevK = keyDurations.get(keySig);
            keyDurations.put(keySig, (prevK == null ? 0.0 : prevK) + b.durationSec);
        }
        if (totalDuration <= 0.0) return new StripResult(lines, emptyStats);

        String dominantPrefix = "";
        double dominantDuration = -1.0;
        for (Map.Entry<String, Double> entry : prefixDurations.entrySet()) {
            if (entry.getValue() > dominantDuration) {
                dominantDuration = entry.getValue();
                dominantPrefix = entry.getKey();
            }
        }
        String dominantStem = "";
        double dominantStemDuration = -1.0;
        for (Map.Entry<String, Double> entry : stemDurations.entrySet()) {
            if (entry.getValue() > dominantStemDuration) {
                dominantStemDuration = entry.getValue();
                dominantStem = entry.getKey();
            }
        }
        String dominantKey = "";
        double dominantKeyDuration = -1.0;
        for (Map.Entry<String, Double> entry : keyDurations.entrySet()) {
            if (entry.getValue() > dominantKeyDuration) {
                dominantKeyDuration = entry.getValue();
                dominantKey = entry.getKey();
            }
        }
        boolean hasClearDominantPrefix =
                !dominantPrefix.isEmpty() && dominantDuration >= totalDuration * 0.50;
        boolean isLongVodFeature =
                dominantDuration >= 120.0 && dominantDuration >= totalDuration * 0.60;
        boolean dominantIsEncrypted =
                dominantKeyDuration >= totalDuration * 0.60
                        && !dominantKey.isEmpty()
                        && !"NONE".equals(dominantKey);
        String dominantHost = extractHostFromPrefix(dominantPrefix);
        String dominantDirNorm = normalizeDirectorySignature(dominantPrefix);
        String dominantStemFamily = normalizeStemFamily(dominantStem);

        List<SegmentBlock> kept = new ArrayList<>();
        double removedDuration = 0.0;
        int removedBlocks = 0;
        int removedSegments = 0;
        for (int i = 0; i < blocks.size(); i++) {
            SegmentBlock b = blocks.get(i);
            boolean shortBlock =
                    b.segmentCount > 0 && b.segmentCount <= 20 && b.durationSec <= 60.0;
            boolean compactAdWindow =
                    b.segmentCount > 0 && b.segmentCount <= 16 && b.durationSec <= 45.0;
            String blockHost = extractHostFromPrefix(b.hostPathPrefix);
            boolean foreignHost =
                    !dominantHost.isEmpty()
                            && !blockHost.isEmpty()
                            && !dominantHost.equals(blockHost);
            boolean foreignPrefix =
                    hasClearDominantPrefix
                            && !b.hostPathPrefix.isEmpty()
                            && !dominantPrefix.equals(b.hostPathPrefix)
                            && (foreignHost
                                    || !dominantDirNorm.equals(
                                            normalizeDirectorySignature(b.hostPathPrefix)));
            boolean flankedByDominant =
                    i > 0
                            && i < blocks.size() - 1
                            && dominantPrefix.equals(blocks.get(i - 1).hostPathPrefix)
                            && dominantPrefix.equals(blocks.get(i + 1).hostPathPrefix);
            boolean encryptionFlipAd =
                    isLongVodFeature
                            && compactAdWindow
                            && flankedByDominant
                            && dominantIsEncrypted
                            && !dominantKey.equals(keySignature(b.entryKeyLine));
            boolean stemDivergenceAd =
                    isLongVodFeature
                            && b.segmentCount <= 8
                            && b.durationSec <= 25.0
                            && flankedByDominant
                            && dominantStemDuration >= totalDuration * 0.65
                            && !dominantStem.isEmpty()
                            && !b.stemSignature.isEmpty()
                            && !dominantStem.equals(b.stemSignature)
                            && !dominantStemFamily.equals(normalizeStemFamily(b.stemSignature))
                            && dominantStem.equals(blocks.get(i - 1).stemSignature)
                            && dominantStem.equals(blocks.get(i + 1).stemSignature);
            boolean preRollForeignAd =
                    i == 0 && isLongVodFeature && compactAdWindow && foreignPrefix;
            boolean midRollForeignAd =
                    i > 0
                            && foreignPrefix
                            && (foreignHost || (flankedByDominant && compactAdWindow));
            boolean likelyAd =
                    shortBlock
                            && (b.adUrlHint
                                    || b.explicitAdMarker
                                    || midRollForeignAd
                                    || preRollForeignAd
                                    || encryptionFlipAd
                                    || stemDivergenceAd);
            if (likelyAd) {
                removedDuration += b.durationSec;
                removedBlocks++;
                removedSegments += b.segmentCount;
            } else {
                kept.add(b);
            }
        }
        if (kept.isEmpty() || removedDuration <= 0.0 || removedDuration > totalDuration * 0.40) {
            return new StripResult(lines, emptyStats);
        }

        // Adjust header media-sequence / discontinuity-sequence if leading blocks were stripped.
        long newBaseMediaSeq = baseMediaSeq;
        SegmentBlock firstKept = kept.get(0);
        boolean leadingStripped = firstKept.firstSegmentSeq > baseMediaSeq;
        boolean hasAnyImplicitIv = false;
        for (SegmentBlock kb : kept) {
            if (isImplicitIvAes128(kb.entryKeyLine) || isImplicitIvAes128(kb.activeKeyLine)) {
                hasAnyImplicitIv = true;
                break;
            }
        }
        List<String> adjustedHeader = new ArrayList<>(header.size() + 1);
        boolean updatedMediaSeq = false;
        for (String hLine : header) {
            String ht = hLine.trim();
            if (leadingStripped && ht.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                newBaseMediaSeq = firstKept.firstSegmentSeq;
                adjustedHeader.add("#EXT-X-MEDIA-SEQUENCE:" + newBaseMediaSeq);
                updatedMediaSeq = true;
            } else if (firstKept.discontinuitiesBefore > 0
                    && ht.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
                adjustedHeader.add(
                        "#EXT-X-DISCONTINUITY-SEQUENCE:"
                                + (baseDiscontinuitySeq + firstKept.discontinuitiesBefore));
            } else {
                adjustedHeader.add(hLine);
            }
        }
        if (leadingStripped && !updatedMediaSeq && hasAnyImplicitIv) {
            newBaseMediaSeq = firstKept.firstSegmentSeq;
            int insertAt = adjustedHeader.isEmpty() ? 0 : 1;
            adjustedHeader.add(insertAt, "#EXT-X-MEDIA-SEQUENCE:" + newBaseMediaSeq);
        }

        List<String> rebuilt = new ArrayList<>(lines.size() + 32);
        rebuilt.addAll(adjustedHeader);
        String emittedKey = "";
        String emittedMap = "";
        long emittedSeq = newBaseMediaSeq;
        for (int i = 0; i < kept.size(); i++) {
            SegmentBlock b = kept.get(i);
            if (i > 0) rebuilt.add("#EXT-X-DISCONTINUITY");
            if (!b.declaresMapBeforeFirstSegment
                    && !b.entryMapLine.isEmpty()
                    && !b.entryMapLine.equals(emittedMap)) {
                rebuilt.add(b.entryMapLine);
                emittedMap = b.entryMapLine;
            }
            String curKey = b.entryKeyLine;
            int segInBlock = 0;
            boolean keyEnsuredForPendingSeg = false;
            for (String bline : b.lines) {
                String bt = bline.trim();
                if (bt.startsWith("#EXT-X-KEY:")) {
                    curKey = bline;
                    long nextOrig = b.firstSegmentSeq + segInBlock;
                    if (!isImplicitIvAes128(curKey) || nextOrig == emittedSeq) {
                        if (!bline.equals(emittedKey)) {
                            rebuilt.add(bline);
                            emittedKey = bline;
                        }
                    }
                    continue;
                }
                if (bt.startsWith("#EXT-X-MAP:")) {
                    if (!bline.equals(emittedMap)) {
                        rebuilt.add(bline);
                        emittedMap = bline;
                    }
                    continue;
                }
                boolean isSegStart = bt.startsWith("#EXTINF:");
                boolean isSegUri = !bt.isEmpty() && !bt.startsWith("#");
                if ((isSegStart || (isSegUri && !keyEnsuredForPendingSeg)) && !curKey.isEmpty()) {
                    long origSeq = b.firstSegmentSeq + segInBlock;
                    if (isImplicitIvAes128(curKey) && origSeq != emittedSeq) {
                        String expKey = appendExplicitIv(curKey, origSeq);
                        if (!expKey.equals(emittedKey)) {
                            rebuilt.add(expKey);
                            emittedKey = expKey;
                        }
                    } else if (!curKey.equals(emittedKey)) {
                        rebuilt.add(curKey);
                        emittedKey = curKey;
                    }
                    if (isSegStart) keyEnsuredForPendingSeg = true;
                }
                rebuilt.add(bline);
                if (isSegUri) {
                    segInBlock++;
                    emittedSeq++;
                    keyEnsuredForPendingSeg = false;
                }
            }
        }
        rebuilt.addAll(footer);
        return new StripResult(
                rebuilt, new AdStripStats(removedBlocks, removedSegments, removedDuration));
    }

    private static boolean hasAdUrlToken(String resolvedUrl) {
        String lower = resolvedUrl == null ? "" : resolvedUrl.toLowerCase(Locale.ROOT);
        return lower.contains("://ads.")
                || lower.contains("://ad.")
                || lower.contains("/ad/")
                || lower.contains("/ads/")
                || lower.contains("/gg/")
                || lower.contains("/guanggao/")
                || lower.contains("adjump")
                || lower.contains("advert")
                || lower.contains("_ad_")
                || lower.contains("-ad-");
    }

    private static String keySignature(String keyLine) {
        if (keyLine == null || keyLine.trim().isEmpty()) return "NONE";
        String t = keyLine.trim();
        if (t.contains("METHOD=NONE")) return "NONE";
        return t;
    }

    private static String segmentStemSignature(String url) {
        try {
            URI u = new URI(url);
            String path = u.getPath();
            if (path == null || path.isEmpty()) return "";
            int slash = path.lastIndexOf('/');
            String file = slash >= 0 ? path.substring(slash + 1) : path;
            int dot = file.lastIndexOf('.');
            String base = dot > 0 ? file.substring(0, dot) : file;
            if (base.isEmpty()) return "";
            // Pure hex hash >= 24 chars -> classify as hex signature length bucket.
            if (base.length() >= 24 && base.matches("[0-9a-fA-F]+")) {
                return "hex:" + base.length();
            }
            // Strip trailing digits to recover stem prefix (e.g. "index0001" -> "index").
            String stem = base.replaceFirst("\\d+$", "");
            return stem.isEmpty() ? "num" : stem.toLowerCase(Locale.ROOT);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String urlPrefixSignature(String url) {
        try {
            URI u = new URI(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            String path = u.getPath() == null ? "/" : u.getPath();
            int slash = path.lastIndexOf('/');
            String dir = slash > 0 ? path.substring(0, slash) : "/";
            return host + dir;
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String extractHostFromPrefix(String hostPathPrefix) {
        if (hostPathPrefix == null || hostPathPrefix.isEmpty()) return "";
        int slash = hostPathPrefix.indexOf('/');
        return slash > 0 ? hostPathPrefix.substring(0, slash) : hostPathPrefix;
    }

    private static final Pattern DIR_NUM_TOKEN_RE =
            Pattern.compile("(?<=^|/|[a-zA-Z_-])\\d+(?=/|$)");
    private static final Pattern DIGITS_RE = Pattern.compile("\\d+");

    private static String normalizeDirectorySignature(String hostPathPrefix) {
        if (hostPathPrefix == null || hostPathPrefix.isEmpty()) return "";
        return DIR_NUM_TOKEN_RE.matcher(hostPathPrefix).replaceAll("#");
    }

    private static String normalizeStemFamily(String stemSig) {
        if (stemSig == null || stemSig.isEmpty() || stemSig.startsWith("hex:")) {
            return stemSig == null ? "" : stemSig;
        }
        return DIGITS_RE.matcher(stemSig).replaceAll("#");
    }

    static boolean handle(
            String path,
            String method,
            Map<String, String> queryParams,
            Map<String, String> requestHeaders,
            OutputStream out)
            throws IOException {
        String sid = queryParams.get("sid");
        String targetStr = queryParams.get("t");
        if (sid == null || targetStr == null) {
            LocalProxy.simple(out, 400, "Missing HLS session parameters");
            return false;
        }
        Session session = SESSIONS.get(sid);
        if (session == null) {
            LocalProxy.simple(out, 404, "HLS session expired");
            return false;
        }
        int targetId;
        try {
            targetId = Integer.parseInt(targetStr);
        } catch (NumberFormatException invalid) {
            LocalProxy.simple(out, 400, "Invalid HLS target");
            return false;
        }
        String targetUrl = session.resolveId(targetId);
        if (targetUrl == null || !Cms.isHttp(targetUrl)) {
            LocalProxy.simple(out, 404, "HLS target not found");
            return false;
        }
        if (isHlsPlaylistPath(path)) {
            return servePlaylist(session, targetUrl, method, out);
        }
        boolean raw = "1".equals(queryParams.get("raw"));
        return serveSegment(session, targetUrl, method, raw, requestHeaders, out);
    }

    static boolean servePlaylistPayload(
            byte[] rawBytes,
            String finalUrl,
            Map<String, String> headers,
            boolean stripAds,
            String method,
            OutputStream out)
            throws IOException {
        return servePlaylistPayload(rawBytes, finalUrl, headers, stripAds, method, out, null);
    }

    static boolean servePlaylistPayload(
            byte[] rawBytes,
            String finalUrl,
            Map<String, String> headers,
            boolean stripAds,
            String method,
            OutputStream out,
            String kcacheSid)
            throws IOException {
        byte[] decoded = Cms.gunzipIfNeeded(rawBytes);
        String text = new String(decoded, StandardCharsets.UTF_8);
        if (!isValidM3uPayload(text)) {
            AppLog.w("HlsStreamProxy", "upstream returned non-M3U payload", null);
            LocalProxy.simple(out, 502, "Upstream returned non-M3U payload");
            return false;
        }
        LocalProxy.hlsRouteHandler = HlsStreamProxy::handle;
        String sid = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        Session session = new Session(sid, headers, stripAds);
        SESSIONS.put(sid, session);
        if (kcacheSid != null && !kcacheSid.isEmpty()) {
            KCACHE_ALIAS.put(kcacheSid, session);
        }
        return writeRewrittenPlaylist(session, text, finalUrl, method, out);
    }

    static boolean isValidM3uPayload(String text) {
        if (text == null) return false;
        String trimmed = text.replaceFirst("^\\uFEFF", "").trim();
        if (trimmed.isEmpty() || Cms.isHtml(trimmed)) return false;
        return trimmed.startsWith("#EXTM3U")
                || trimmed.contains("#EXTINF:")
                || trimmed.contains("#EXT-X-STREAM-INF");
    }

    private static boolean writeRewrittenPlaylist(
            Session session, String text, String finalUrl, String method, OutputStream out)
            throws IOException {
        AdStripStats[] statsOut = new AdStripStats[1];
        String rewritten =
                rewritePlaylist(
                        text,
                        finalUrl,
                        session.stripAds,
                        (resolved, isPlaylist, isRaw) -> {
                            int id = session.registerUrl(resolved);
                            return buildLocalUrl(
                                    isPlaylist ? "/hls.m3u8" : segmentRouteForUrl(resolved, isRaw),
                                    session.id,
                                    id,
                                    isRaw);
                        },
                        statsOut);
        if (statsOut[0] != null && statsOut[0].hasStrippedAds()) {
            session.lastAdStripStats = statsOut[0];
        }
        byte[] payload = rewritten.getBytes(StandardCharsets.UTF_8);
        String headers =
                "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n"
                        + "Cache-Control: no-store\r\n"
                        + "Connection: close\r\n"
                        + "Content-Length: "
                        + payload.length
                        + "\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        if (!"HEAD".equals(method)) {
            out.write(payload);
        }
        out.flush();
        return false;
    }

    private static boolean servePlaylist(
            Session session, String targetUrl, String method, OutputStream out) throws IOException {
        MediaDiskCache.UpstreamCall up;
        try {
            up = openPooledCall(targetUrl, session.headers, null, true);
        } catch (IOException err) {
            AppLog.w("HlsStreamProxy", "playlist upstream failed", err);
            throw err;
        }
        try (MediaDiskCache.UpstreamCall ignored = up) {
            int code = up.response.code();
            String finalUrl = up.response.request().url().toString();
            if (code >= 400) {
                AppLog.w("HlsStreamProxy", "playlist upstream HTTP " + code, null);
                LocalProxy.simple(out, code, "Upstream playlist HTTP " + code);
                return false;
            }
            okhttp3.ResponseBody body = up.response.body();
            byte[] rawBytes;
            try (InputStream in =
                    body != null ? body.byteStream() : new ByteArrayInputStream(new byte[0])) {
                rawBytes = Cms.gunzipIfNeeded(readAllBounded(in, 8 * 1024 * 1024));
            }
            String text = new String(rawBytes, StandardCharsets.UTF_8);
            if (!isValidM3uPayload(text)) {
                AppLog.w("HlsStreamProxy", "upstream returned non-M3U payload", null);
                LocalProxy.simple(out, 502, "Upstream returned non-M3U payload");
                return false;
            }
            return writeRewrittenPlaylist(session, text, finalUrl, method, out);
        }
    }

    static String resolveSegmentMime(
            byte[] probe,
            int filled,
            int strippedOffset,
            String upstreamContentType,
            String lowerPath) {
        if (lowerPath != null && lowerPath.endsWith(".vtt")) {
            return "text/vtt";
        }
        if (strippedOffset > 0) {
            return "video/mp2t";
        }
        if (probe != null
                && ((filled >= TS_PACKET_SIZE + 1
                                && (probe[0] & 0xFF) == 0x47
                                && (probe[TS_PACKET_SIZE] & 0xFF) == 0x47)
                        || (filled > 0
                                && filled < TS_PACKET_SIZE + 1
                                && (probe[0] & 0xFF) == 0x47))) {
            return "video/mp2t";
        }
        if (probe != null
                && filled >= 8
                && ((probe[4] == 'f' && probe[5] == 't' && probe[6] == 'y' && probe[7] == 'p')
                        || (probe[4] == 's'
                                && probe[5] == 't'
                                && probe[6] == 'y'
                                && probe[7] == 'p')
                        || (probe[4] == 's'
                                && probe[5] == 'i'
                                && probe[6] == 'd'
                                && probe[7] == 'x')
                        || (probe[4] == 'm'
                                && probe[5] == 'o'
                                && probe[6] == 'o'
                                && probe[7] == 'f'))) {
            return "video/mp4";
        }
        if (upstreamContentType != null && LocalProxy.safe(upstreamContentType)) {
            String ctLower = upstreamContentType.toLowerCase(Locale.ROOT);
            if (ctLower.startsWith("image/")
                    || ctLower.contains("text/html")
                    || ctLower.contains("text/plain")) {
                return "video/mp2t";
            }
            return upstreamContentType;
        }
        return "video/mp2t";
    }

    private static boolean serveSegment(
            Session session,
            String targetUrl,
            String method,
            boolean raw,
            Map<String, String> requestHeaders,
            OutputStream out)
            throws IOException {
        String range = requestHeaders != null ? requestHeaders.get("range") : null;
        MediaDiskCache.UpstreamCall up;
        try {
            up = openPooledCall(targetUrl, session.headers, range, false);
        } catch (IOException err) {
            AppLog.w("HlsStreamProxy", "segment upstream failed", err);
            throw err;
        }
        try (MediaDiskCache.UpstreamCall ignored = up) {
            int code = up.response.code();
            if (code >= 400) {
                AppLog.w("HlsStreamProxy", "segment upstream HTTP " + code, null);
                LocalProxy.simple(out, code, "Upstream segment HTTP " + code);
                return false;
            }
            String contentType = up.response.header("Content-Type");
            long upstreamLength = parseOkHttpContentLength(up.response);
            String contentRange = up.response.header("Content-Range");
            if ("HEAD".equals(method)) {
                StringBuilder head =
                        new StringBuilder("HTTP/1.1 ")
                                .append(code)
                                .append(code == 206 ? " Partial Content" : " OK")
                                .append("\r\nConnection: close\r\nContent-Type: ")
                                .append(
                                        contentType != null && LocalProxy.safe(contentType)
                                                ? contentType
                                                : "video/mp2t")
                                .append("\r\n");
                if (upstreamLength >= 0) {
                    head.append("Content-Length: ").append(upstreamLength).append("\r\n");
                }
                head.append("\r\n");
                out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                return false;
            }

            String finalUrl = up.response.request().url().toString();
            String lowerPath = finalUrl.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            boolean skipProbe =
                    raw
                            || range != null
                            || lowerPath.endsWith(".m4s")
                            || lowerPath.endsWith(".mp4")
                            || lowerPath.endsWith(".key")
                            || lowerPath.endsWith(".vtt");

            okhttp3.ResponseBody body = up.response.body();
            try (InputStream upstream =
                    body != null ? body.byteStream() : new ByteArrayInputStream(new byte[0])) {
                InputStream bodyStream = upstream;
                byte[] probe = null;
                int filled = 0;
                int strippedOffset = 0;
                if (!skipProbe) {
                    byte[] fastBuf = new byte[FAST_PROBE_LIMIT];
                    int fastRead = readFullyUpTo(upstream, fastBuf, fastBuf.length);
                    if (fastRead >= FAST_PROBE_LIMIT
                            && looksLikeDisguisedImageHeader(fastBuf, fastRead)) {
                        probe = new byte[PROBE_LIMIT];
                        System.arraycopy(fastBuf, 0, probe, 0, fastRead);
                        filled =
                                fastRead
                                        + readFullyUpTo(
                                                upstream, probe, fastRead, PROBE_LIMIT - fastRead);
                        strippedOffset = findTsSyncOffset(probe, filled);
                    } else {
                        probe = fastBuf;
                        filled = fastRead;
                        strippedOffset = findTsSyncOffset(probe, filled);
                    }
                    ByteArrayInputStream prefixStream =
                            new ByteArrayInputStream(
                                    probe, strippedOffset, Math.max(0, filled - strippedOffset));
                    bodyStream = new SequenceInputStream(prefixStream, upstream);
                }

                String responseMime =
                        resolveSegmentMime(probe, filled, strippedOffset, contentType, lowerPath);
                long finalLength =
                        upstreamLength >= 0 ? Math.max(0L, upstreamLength - strippedOffset) : -1L;
                StringBuilder head =
                        new StringBuilder("HTTP/1.1 ")
                                .append(code)
                                .append(code == 206 ? " Partial Content" : " OK")
                                .append("\r\nConnection: close\r\nContent-Type: ")
                                .append(responseMime)
                                .append("\r\n");
                if (contentRange != null && strippedOffset == 0 && LocalProxy.safe(contentRange)) {
                    head.append("Content-Range: ").append(contentRange).append("\r\n");
                }
                if (finalLength >= 0) {
                    head.append("Content-Length: ").append(finalLength).append("\r\n\r\n");
                } else {
                    head.append("Transfer-Encoding: chunked\r\n\r\n");
                }
                out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));

                byte[] buf = new byte[64 * 1024];
                int n;
                if (finalLength >= 0) {
                    long remaining = finalLength;
                    while (remaining > 0
                            && (n = bodyStream.read(buf, 0, (int) Math.min(buf.length, remaining)))
                                    != -1) {
                        if (n > 0) {
                            out.write(buf, 0, n);
                            remaining -= n;
                        }
                    }
                } else {
                    while ((n = bodyStream.read(buf)) != -1) {
                        if (n == 0) continue;
                        out.write(
                                (Integer.toHexString(n) + "\r\n")
                                        .getBytes(StandardCharsets.US_ASCII));
                        out.write(buf, 0, n);
                        out.write(new byte[] {13, 10});
                    }
                    out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                }
                out.flush();
                return false;
            }
        }
    }

    private static MediaDiskCache.UpstreamCall openPooledCall(
            String targetUrl, Map<String, String> headers, String range, boolean allowGzip)
            throws IOException {
        if (!allowGzip) {
            return MediaDiskCache.openUpstreamCall(targetUrl, headers, range);
        }
        String normalized = ProxyAddress.normalizeMediaHttpUrl(targetUrl);
        if (!Cms.isHttp(normalized)) {
            throw new IOException("不支持的媒体地址");
        }
        RequestScope.checkCurrent();
        okhttp3.OkHttpClient client = MoviePlayer.mediaHttpClient();
        okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(normalized);
        boolean hasUa = false;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k == null || v == null || k.equalsIgnoreCase("Host")) continue;
                if (k.equalsIgnoreCase("User-Agent")) hasUa = true;
                rb.header(k, v);
            }
        }
        if (!hasUa) {
            rb.header("User-Agent", Cms.USER_AGENT);
        }
        if (range != null && !range.isEmpty()) {
            rb.header("Range", range);
        }
        okhttp3.Call call = client.newCall(rb.build());
        Runnable cancelHook = call::cancel;
        RequestScope.onCancel(cancelHook);
        try {
            okhttp3.Response resp = call.execute();
            return new MediaDiskCache.UpstreamCall(call, resp, cancelHook);
        } catch (IOException err) {
            RequestScope.offCancel(cancelHook);
            throw err;
        }
    }

    private static long parseOkHttpContentLength(okhttp3.Response resp) {
        String header = resp.header("Content-Length");
        if (header != null) {
            try {
                return Long.parseLong(header.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        okhttp3.ResponseBody body = resp.body();
        return body != null ? body.contentLength() : -1L;
    }

    private static int readFullyUpTo(InputStream in, byte[] dst, int maxBytes) throws IOException {
        return readFullyUpTo(in, dst, 0, maxBytes);
    }

    private static int readFullyUpTo(InputStream in, byte[] dst, int offset, int maxBytes)
            throws IOException {
        int total = 0;
        while (total < maxBytes) {
            int n = in.read(dst, offset + total, maxBytes - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static byte[] readAllBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) throw new IOException("HLS playlist too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
