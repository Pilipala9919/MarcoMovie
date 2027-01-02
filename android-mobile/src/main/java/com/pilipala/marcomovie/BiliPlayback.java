package com.pilipala.marcomovie;

import android.content.Intent;
import android.net.Uri;
import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Identifies Bilibili playback independently of the personal cloud-drive providers. */
final class BiliPlayback {
    private static final Pattern LABEL =
            Pattern.compile(
                    "哔哩|嗶哩|哔站|嗶站|小破站|[bｂＢ]\\s*站|bilibili|(?:^|[^a-z])bili(?:$|[^a-z]|login|cookie)|^csp_bili",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern AID_CID = Pattern.compile("([1-9][0-9]{0,16})_([1-9][0-9]{0,16})");
    private static final Pattern VIDEO = Pattern.compile("(?i)(BV[0-9a-z]{10}|av[0-9]+)(?:/)?");
    private static final Pattern SEASON = Pattern.compile("(?i)(ep|ss)[0-9]+");
    private static final Pattern PART = Pattern.compile("(?:^|&)p=([1-9][0-9]{0,4})(?:&|$)");

    static boolean label(String text) {
        return text != null && LABEL.matcher(text).find();
    }

    // Only construct public watch links. Never hand an arbitrary source URL to the login page.
    static String watchUrl(String value) {
        if (value == null || value.length() > 4096) return "";
        String raw = value.trim();
        if (raw.regionMatches(true, 0, "push://", 0, 7)) raw = raw.substring(7);
        if (VIDEO.matcher(raw).matches()) return "https://www.bilibili.com/video/" + raw;
        if (SEASON.matcher(raw).matches()) return "https://www.bilibili.com/bangumi/play/" + raw;
        try {
            URI uri = URI.create(raw);
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    && !"http".equalsIgnoreCase(uri.getScheme())) return "";
            if (uri.getUserInfo() != null || uri.getPort() != -1 || uri.getHost() == null)
                return "";
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            String path = uri.getRawPath();
            if ("b23.tv".equals(host) && path.matches("/[0-9a-zA-Z]+/?"))
                return "https://b23.tv" + path;
            if (!("www.bilibili.com".equals(host)
                    || "m.bilibili.com".equals(host)
                    || "bilibili.com".equals(host))) return "";
            if (path.startsWith("/video/") && VIDEO.matcher(path.substring(7)).matches()) {
                Matcher part = PART.matcher(uri.getRawQuery() == null ? "" : uri.getRawQuery());
                return "https://www.bilibili.com"
                        + path
                        + (part.find() ? "?p=" + part.group(1) : "");
            }
            if (path.startsWith("/bangumi/play/")
                    && SEASON.matcher(path.substring(14).replaceFirst("/$", "")).matches())
                return "https://www.bilibili.com" + path;
        } catch (IllegalArgumentException ignored) {
        }
        return "";
    }

    static boolean matches(Cms.Site site, Cms.Line line, Cms.Episode episode) {
        String id = episode == null ? "" : episode.url;
        if (!watchUrl(id).isEmpty()) return true;
        boolean markedLine =
                line != null && (label(line.name) || label(line.rawName()) || label(line.lineId()));
        boolean markedSite =
                site != null
                        && (label(site.name)
                                || label(site.key)
                                || (site.api != null
                                        && site.api.startsWith("csp_")
                                        && label(site.api)));
        if (!markedLine && !markedSite) return false;
        if (id != null) {
            String payload = id.regionMatches(true, 0, "push://", 0, 7) ? id.substring(7) : id;
            if (!NetdiskStore.detectDriveKeyFromEpisodeUrl(payload).isEmpty()
                    || NetdiskStore.isExtendedNetdiskShareHost(payload)) return false;
        }
        return markedLine
                || line == null
                || (NetdiskStore.detectLineDriveKey(line).isEmpty()
                        && !NetdiskStore.isExtendedNetdiskLine(line));
    }

    static boolean removesAccount(String text) {
        if (text == null) return false;
        String value = text.toLowerCase(Locale.ROOT);
        return value.contains("退出")
                || value.contains("注销")
                || value.contains("解绑")
                || value.contains("解除绑定")
                || value.contains("清除")
                || value.contains("重置")
                || value.contains("清空")
                || value.contains("删除")
                || value.contains("移除")
                || value.contains("logout")
                || value.contains("signout")
                || value.contains("unbind")
                || value.contains("clear")
                || value.contains("reset");
    }

    static boolean hasSessionMarker(String cookie) {
        if (cookie == null) return false;
        for (String field : cookie.split(";")) {
            String item = field.trim();
            if (!item.regionMatches(true, 0, "SESSDATA=", 0, 9)) continue;
            String value = item.substring(9).trim();
            if (!value.isEmpty()
                    && !"null".equalsIgnoreCase(value)
                    && !"undefined".equalsIgnoreCase(value)
                    && !"0".equals(value)
                    && !value.contains(" ")) return true;
        }
        return false;
    }

    static boolean requiresLogin(String message) {
        if (message == null) return false;
        String msg = message.toLowerCase(Locale.ROOT).replace("登陆", "登录").replace("登入", "登录");
        return msg.contains("未登录")
                || msg.contains("请登录")
                || msg.contains("请先登录")
                || msg.contains("需要登录")
                || msg.contains("账号过期")
                || msg.contains("登录失效")
                || msg.contains("重新登录")
                || msg.contains("not logged in")
                || msg.contains("login required");
    }

    static boolean authError(Cms.Site site, Cms.Line line, Cms.Episode ep, String msg) {
        return requiresLogin(msg) && (matches(site, line, ep) || label(msg));
    }

    static void offer(
            MainActivity a,
            Cms.Site site,
            Cms.Episode ep,
            boolean denied,
            Runnable resume,
            Runnable guest,
            Runnable cancel) {
        Cms.Site center = configCenter(a, site);
        String canonical = watchUrl(ep.url);
        Matcher ids = AID_CID.matcher(ep.url == null ? "" : ep.url);
        String watch =
                canonical.isEmpty() && ids.matches()
                        ? "https://player.bilibili.com/player.html?aid="
                                + ids.group(1)
                                + "&cid="
                                + ids.group(2)
                        : canonical;
        AppDialog.Builder chooser =
                new AppDialog.Builder(a)
                        .wrapChoices()
                        .setTitle("哔哩哔哩账号")
                        .setMessage(
                                denied
                                        ? "当前片源要求登录后播放，可登录后重试本集。"
                                        : "当前选择了哔哩哔哩线路。可以先登录，公开内容也可以直接试看。");
        java.util.List<String> labels = new java.util.ArrayList<>();
        java.util.List<Runnable> actions = new java.util.ArrayList<>();
        if (center != null || watch.isEmpty()) {
            labels.add(center == null ? "配置片源的 B 站账号" : "登录哔哩哔哩 · " + center.name);
            actions.add(() -> AccountPanel.openBiliSourceAccount(a, center, resume));
        }
        if (!watch.isEmpty()) {
            labels.add("在哔哩哔哩官网登录并观看本集");
            actions.add(
                    () -> {
                        cancel.run();
                        openOfficial(a, watch);
                    });
            if (center == null) {
                labels.add("为应用内播放配置片源账号");
                actions.add(() -> AccountPanel.openBiliSourceAccount(a, null, resume));
            }
        }
        if (!denied) {
            labels.add("先试看");
            actions.add(guest);
        }
        chooser.setItems(labels.toArray(new String[0]), (dialog, index) -> actions.get(index).run())
                .setNegativeButton("取消", (dialog, which) -> cancel.run())
                .setOnCancelListener(dialog -> cancel.run())
                .show();
    }

    static Cms.Site configCenter(MainActivity a, Cms.Site site) {
        Cms.Config owner = site != null && site.ownerConfig != null ? site.ownerConfig : a.config;
        if (owner == null) return null;
        String group = site == null ? "" : SourcePicker.siteGroup(site);
        for (Cms.Site center : AccountPanel.collectConfigCenterSites(owner.sites, group, "")) {
            if (center.ownerConfig != null && center.ownerConfig != owner) continue;
            if (site != null && site.sourceOrigin != null && !site.sourceOrigin.isEmpty()) {
                if (!site.sourceOrigin.equals(center.sourceOrigin)) continue;
            } else if (!group.equals(SourcePicker.siteGroup(center))) continue;
            return center;
        }
        return null;
    }

    static void openOfficial(MainActivity a, String watch) {
        // The provider handles credentials in the user's browser. Only a canonical watch URL
        // returns.
        Uri login =
                Uri.parse("https://passport.bilibili.com/login")
                        .buildUpon()
                        .appendQueryParameter("gourl", watch)
                        .build();
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, login));
        } catch (android.content.ActivityNotFoundException ex) {
            a.toast("设备上没有可以打开哔哩哔哩登录页的浏览器");
        }
    }

    private static final Pattern ADAPTATION_SET_BLOCK =
            Pattern.compile(
                    "(?is)<AdaptationSet\\b([^>]*)>(.*?)</AdaptationSet>");
    private static final Pattern REPRESENTATION_BLOCK =
            Pattern.compile(
                    "(?is)<Representation\\b([^>]*)>(.*?)</Representation>");
    private static final Pattern BASE_URL_TAG =
            Pattern.compile("(?is)<BaseURL[^>]*>(.*?)</BaseURL>");
    private static final Pattern XML_ATTR =
            Pattern.compile("([A-Za-z0-9_:-]+)\\s*=\\s*[\"']([^\"']*)[\"']");

    private static final class DashRep {
        boolean isAudio;
        boolean isVideo;
        int width;
        int height;
        int bandwidth;
        double fps;
        String codecs = "";
        String id = "";
        String baseUrl = "";
    }

    private static java.util.Map<String, String> parseXmlAttrs(String tagHead) {
        java.util.Map<String, String> map = new java.util.LinkedHashMap<>();
        if (tagHead == null || tagHead.isEmpty()) return map;
        Matcher m = XML_ATTR.matcher(tagHead);
        while (m.find()) {
            map.put(m.group(1).toLowerCase(Locale.ROOT), unescapeXmlEntities(m.group(2)));
        }
        return map;
    }

    private static String unescapeXmlEntities(String raw) {
        if (raw == null || raw.isEmpty() || raw.indexOf('&') < 0) return raw == null ? "" : raw;
        return raw.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'");
    }

    private static double parseFrameRateAttr(String raw) {
        if (raw == null || raw.trim().isEmpty()) return 0.0;
        String s = raw.trim();
        int slash = s.indexOf('/');
        try {
            if (slash > 0) {
                double num = Double.parseDouble(s.substring(0, slash).trim());
                double den = Double.parseDouble(s.substring(slash + 1).trim());
                return den > 0.0 ? (num / den) : 0.0;
            }
            return Double.parseDouble(s);
        } catch (NumberFormatException ignored) {
            return 0.0;
        }
    }

    static String decodeInlineDashMpdXml(String rawUrl) {
        if (rawUrl == null) return "";
        String trimmed = rawUrl.trim();
        if (!trimmed.regionMatches(true, 0, "data:application/dash+xml", 0, 25)) return "";
        int comma = trimmed.indexOf(',');
        if (comma <= 0 || comma >= trimmed.length() - 1) return "";
        String meta = trimmed.substring(0, comma).toLowerCase(Locale.ROOT);
        String payload = trimmed.substring(comma + 1).trim();
        try {
            if (meta.contains(";base64")) {
                byte[] decoded =
                        java.util.Base64.getMimeDecoder()
                                .decode(payload.replace(' ', '+'));
                return new String(decoded, java.nio.charset.StandardCharsets.UTF_8);
            }
            return java.net.URLDecoder.decode(payload, "UTF-8");
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String formatDashRepQualityName(DashRep r) {
        String res;
        int maxDim = Math.max(r.width, r.height);
        int minDim = Math.min(r.width, r.height);
        if (maxDim >= 3800 || minDim >= 2100) res = "4K 超清";
        else if (minDim >= 1400 || maxDim >= 2500) res = "2K 高清";
        else if (minDim >= 1000 || maxDim >= 1900) {
            res = r.fps >= 50.0 ? "1080P 60帧" : (r.bandwidth >= 3_500_000 ? "1080P 高码率" : "1080P");
        } else if (minDim >= 700 || maxDim >= 1200) res = "720P";
        else if (minDim >= 460 || maxDim >= 840) res = "480P";
        else res = (r.width > 0 && r.height > 0) ? (r.width + "×" + r.height) : "高清";
        String c = r.codecs == null ? "" : r.codecs.toLowerCase(Locale.ROOT);
        String codecTag = "";
        if (c.startsWith("dvh") || c.startsWith("dvhe")) codecTag = "杜比";
        else if (c.startsWith("hev") || c.startsWith("hvc")) codecTag = "HEVC";
        else if (c.startsWith("av01")) codecTag = "AV1";
        else if (c.startsWith("avc")) codecTag = "AVC";
        return codecTag.isEmpty() ? res : (res + " · " + codecTag);
    }

    /**
     * Resolves single-file fMP4 {@code <BaseURL>} DASH manifests (as emitted by Bilibili 4K /
     * 1080P60 / HDR spiders via {@code data:application/dash+xml;base64,...} or loopback proxy)
     * into direct video {@code url} + {@code extra.audio} + switchable {@code qualities} so
     * {@link MpvPlayer} can play Bilibili streams natively without requiring {@code libxml2}.
     * Multi-segment {@code <SegmentTemplate>} or DRM {@code <ContentProtection>} manifests are left
     * untouched so Media3 handles them.
     */
    static String resolveDashMpdXmlForMpv(
            String mpdXml, org.json.JSONObject media, java.util.Map<String, String> headers) {
        if (mpdXml == null || mpdXml.isEmpty()) return "";
        String lowerXml = mpdXml.toLowerCase(Locale.ROOT);
        if (!lowerXml.contains("<mpd")
                || !lowerXml.contains("<baseurl")
                || lowerXml.contains("<segmenttemplate")
                || lowerXml.contains("<segmentlist")
                || lowerXml.contains("<contentprotection")) {
            return "";
        }
        java.util.List<DashRep> videos = new java.util.ArrayList<>();
        java.util.List<DashRep> audios = new java.util.ArrayList<>();
        Matcher asMatcher = ADAPTATION_SET_BLOCK.matcher(mpdXml);
        boolean matchedSet = false;
        while (asMatcher.find()) {
            matchedSet = true;
            parseRepresentationsInScope(
                    parseXmlAttrs(asMatcher.group(1)), asMatcher.group(2), videos, audios);
        }
        if (!matchedSet) {
            parseRepresentationsInScope(
                    java.util.Collections.emptyMap(), mpdXml, videos, audios);
        }
        if (videos.isEmpty()) return "";

        java.util.Collections.sort(
                videos,
                (a, b) -> {
                    long pixelsA = (long) a.width * Math.max(1, a.height);
                    long pixelsB = (long) b.width * Math.max(1, b.height);
                    if (pixelsA != pixelsB) return Long.compare(pixelsB, pixelsA);
                    int fpsA = (int) Math.round(a.fps);
                    int fpsB = (int) Math.round(b.fps);
                    if (fpsA != fpsB) return Integer.compare(fpsB, fpsA);
                    int codecRankA = dashVideoCodecRank(a.codecs);
                    int codecRankB = dashVideoCodecRank(b.codecs);
                    if (codecRankA != codecRankB) return Integer.compare(codecRankB, codecRankA);
                    return Integer.compare(b.bandwidth, a.bandwidth);
                });
        java.util.Collections.sort(
                audios,
                (a, b) -> {
                    int rankA = dashAudioCodecRank(a.codecs);
                    int rankB = dashAudioCodecRank(b.codecs);
                    if (rankA != rankB) return Integer.compare(rankB, rankA);
                    return Integer.compare(b.bandwidth, a.bandwidth);
                });

        String bestVideoUrl = videos.get(0).baseUrl;
        String bestAudioUrl = audios.isEmpty() ? "" : audios.get(0).baseUrl;
        if (headers != null) {
            MoviePlayer.applyDefaultOriginHeaders(bestVideoUrl, headers);
            if (!bestAudioUrl.isEmpty()) {
                MoviePlayer.applyDefaultOriginHeaders(bestAudioUrl, headers);
            }
        }
        if (media != null) {
            try {
                media.remove("mimeType");
                media.remove("contentType");
                media.remove("mime");
                media.remove("format");
                media.remove(PlaybackController.MEDIA_KEY_MPV_INCOMPATIBLE_DASH);
                media.put("_resolvedFromDashMpd", true);
                if (!bestAudioUrl.isEmpty()) {
                    org.json.JSONObject extra = media.optJSONObject("extra");
                    if (extra == null) extra = new org.json.JSONObject();
                    extra.put("audio", bestAudioUrl);
                    media.put("extra", extra);
                }
                if (videos.size() > 1 && media.optJSONArray("qualities") == null) {
                    org.json.JSONArray qualities = new org.json.JSONArray();
                    java.util.Set<String> seenUrls = new java.util.HashSet<>();
                    org.json.JSONObject qHeaders = new org.json.JSONObject();
                    if (headers != null) {
                        for (java.util.Map.Entry<String, String> e : headers.entrySet()) {
                            if (e.getKey() != null
                                    && e.getValue() != null
                                    && !e.getValue().isEmpty()) {
                                qHeaders.put(e.getKey(), e.getValue());
                            }
                        }
                    }
                    java.util.Map<String, Integer> nameCounts = new java.util.HashMap<>();
                    for (DashRep rep : videos) {
                        if (!seenUrls.add(rep.baseUrl)) continue;
                        String baseName = formatDashRepQualityName(rep);
                        int count =
                                nameCounts.containsKey(baseName)
                                        ? nameCounts.get(baseName) + 1
                                        : 1;
                        nameCounts.put(baseName, count);
                        String qName =
                                count > 1 && rep.bandwidth > 0
                                        ? (baseName + " (" + (rep.bandwidth / 1000) + "kbps)")
                                        : baseName;
                        org.json.JSONObject qObj = new org.json.JSONObject();
                        qObj.put("name", qName);
                        qObj.put("url", rep.baseUrl);
                        if (qHeaders.length() > 0) qObj.put("headers", qHeaders);
                        if (!bestAudioUrl.isEmpty()) {
                            qObj.put(
                                    "extra",
                                    new org.json.JSONObject().put("audio", bestAudioUrl));
                        }
                        qualities.put(qObj);
                    }
                    if (qualities.length() > 1) {
                        media.put("qualities", qualities);
                        media.put("_qualityIdx", 0);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return bestVideoUrl;
    }

    private static int dashVideoCodecRank(String codecs) {
        String c = codecs == null ? "" : codecs.toLowerCase(Locale.ROOT);
        if (c.startsWith("hev") || c.startsWith("hvc")) return 3;
        if (c.startsWith("avc")) return 2;
        if (c.startsWith("av01")) return 1;
        return 0;
    }

    private static int dashAudioCodecRank(String codecs) {
        String c = codecs == null ? "" : codecs.toLowerCase(Locale.ROOT);
        if (c.startsWith("flac") || c.startsWith("ec-3") || c.startsWith("ac-3")) return 2;
        if (c.startsWith("mp4a")) return 2;
        return 1;
    }

    private static void parseRepresentationsInScope(
            java.util.Map<String, String> setAttrs,
            String body,
            java.util.List<DashRep> videos,
            java.util.List<DashRep> audios) {
        if (body == null || body.isEmpty()) return;
        Matcher repMatcher = REPRESENTATION_BLOCK.matcher(body);
        while (repMatcher.find()) {
            java.util.Map<String, String> attrs = new java.util.LinkedHashMap<>(setAttrs);
            attrs.putAll(parseXmlAttrs(repMatcher.group(1)));
            String repBody = repMatcher.group(2);
            String lowerBody = repBody.toLowerCase(Locale.ROOT);
            if (lowerBody.contains("<segmenttemplate")
                    || lowerBody.contains("<segmentlist")
                    || lowerBody.contains("<contentprotection")) {
                continue;
            }
            Matcher baseMatcher = BASE_URL_TAG.matcher(repBody);
            if (!baseMatcher.find()) continue;
            String rawBase = baseMatcher.group(1) == null ? "" : baseMatcher.group(1).trim();
            if (rawBase.startsWith("<![CDATA[") && rawBase.endsWith("]]>")) {
                rawBase = rawBase.substring(9, rawBase.length() - 3).trim();
            }
            String baseUrl = unescapeXmlEntities(rawBase).trim();
            if (!Cms.isHttp(baseUrl)) continue;
            DashRep rep = new DashRep();
            rep.baseUrl = baseUrl;
            rep.id = attrs.containsKey("id") ? attrs.get("id") : "";
            rep.codecs = attrs.containsKey("codecs") ? attrs.get("codecs") : "";
            try {
                if (attrs.containsKey("bandwidth")) {
                    rep.bandwidth = Integer.parseInt(attrs.get("bandwidth").trim());
                }
            } catch (NumberFormatException ignored) {
            }
            try {
                if (attrs.containsKey("width")) {
                    rep.width = Integer.parseInt(attrs.get("width").trim());
                }
                if (attrs.containsKey("height")) {
                    rep.height = Integer.parseInt(attrs.get("height").trim());
                }
            } catch (NumberFormatException ignored) {
            }
            if (attrs.containsKey("framerate")) {
                rep.fps = parseFrameRateAttr(attrs.get("framerate"));
            }
            String contentType =
                    (attrs.containsKey("contenttype") ? attrs.get("contenttype") : "")
                            .toLowerCase(Locale.ROOT);
            String mimeType =
                    (attrs.containsKey("mimetype") ? attrs.get("mimetype") : "")
                            .toLowerCase(Locale.ROOT);
            String codecsLow = rep.codecs.toLowerCase(Locale.ROOT);
            if (contentType.contains("audio")
                    || mimeType.startsWith("audio/")
                    || codecsLow.startsWith("mp4a")
                    || codecsLow.startsWith("ec-3")
                    || codecsLow.startsWith("ac-3")
                    || codecsLow.startsWith("flac")
                    || codecsLow.startsWith("opus")) {
                rep.isAudio = true;
                audios.add(rep);
            } else if (contentType.contains("video")
                    || mimeType.startsWith("video/")
                    || rep.width > 0
                    || rep.height > 0
                    || codecsLow.startsWith("avc")
                    || codecsLow.startsWith("hev")
                    || codecsLow.startsWith("hvc")
                    || codecsLow.startsWith("av01")
                    || codecsLow.startsWith("dvh")) {
                rep.isVideo = true;
                videos.add(rep);
            }
        }
    }

    static boolean maybeResolveEpisodeDashForMpv(
            Cms.Episode ep, java.util.Map<String, String> headers, boolean mpvPlanned) {
        if (!mpvPlanned || ep == null || ep.url == null || ep.url.isEmpty()) return false;
        if (ep.media == null) ep.media = new org.json.JSONObject();
        String inlineXml = decodeInlineDashMpdXml(ep.url);
        if (!inlineXml.isEmpty()) {
            String resolvedUrl = resolveDashMpdXmlForMpv(inlineXml, ep.media, headers);
            if (!resolvedUrl.isEmpty()) {
                ep.url = resolvedUrl;
                if (headers != null && !headers.isEmpty()) {
                    Cms.mergeHeaders(ep.headers, headers);
                }
                return true;
            }
            return false;
        }
        String lower = ep.url.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            boolean looksDash =
                    PlaybackController.requiresMedia3ForMpvIncompatibleDash(ep.url, ep.media);
            boolean loopbackProxy = false;
            String targetHost = "";
            try {
                java.net.URI u = new java.net.URI(ep.url.trim());
                targetHost = u.getHost() == null ? "" : u.getHost();
                loopbackProxy =
                        ProxyAddress.isLoopbackHost(targetHost)
                                && lower.contains("/proxy")
                                && !MoviePlayer.isBinaryNetdiskLoopbackProxy(lower);
            } catch (Exception ignored) {
            }
            if (!looksDash && !loopbackProxy) return false;
            try {
                okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(ep.url.trim());
                java.util.Map<String, String> reqHeaders =
                        ProxyAddress.sanitizeLoopbackHeaders(targetHost, headers);
                if (reqHeaders != null) {
                    for (java.util.Map.Entry<String, String> e : reqHeaders.entrySet()) {
                        if (e.getKey() != null
                                && e.getValue() != null
                                && !e.getValue().isEmpty()) {
                            rb.header(e.getKey(), e.getValue());
                        }
                    }
                }
                try (okhttp3.Response resp =
                        MoviePlayer.mediaHttpClient().newCall(rb.build()).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) return false;
                    String ct = resp.header("Content-Type", "");
                    long len = resp.body().contentLength();
                    if (len > 2 * 1024 * 1024L) return false;
                    String ctLow = ct == null ? "" : ct.toLowerCase(Locale.ROOT);
                    if (ctLow.startsWith("video/")
                            || ctLow.startsWith("audio/")
                            || ctLow.startsWith("image/")
                            || ctLow.contains("mpegurl")) {
                        return false;
                    }
                    if (!looksDash
                            && !loopbackProxy
                            && !ctLow.contains("dash")
                            && !ctLow.contains("xml")) {
                        return false;
                    }
                    java.io.InputStream in = resp.body().byteStream();
                    byte[] head = new byte[512];
                    int headLen = 0;
                    while (headLen < head.length) {
                        int n = in.read(head, headLen, head.length - headLen);
                        if (n < 0) break;
                        headLen += n;
                    }
                    if (headLen <= 0) return false;
                    String headStr =
                            new String(head, 0, headLen, java.nio.charset.StandardCharsets.UTF_8)
                                    .trim()
                                    .toLowerCase(Locale.ROOT);
                    if (!headStr.startsWith("<?xml")
                            && !headStr.startsWith("<mpd")
                            && !headStr.contains("<mpd")) {
                        return false;
                    }
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(16384);
                    bos.write(head, 0, headLen);
                    byte[] buf = new byte[8192];
                    int r;
                    while ((r = in.read(buf)) >= 0) {
                        if (bos.size() + r > 1024 * 1024) return false;
                        bos.write(buf, 0, r);
                    }
                    String xml =
                            new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                    String resolvedUrl = resolveDashMpdXmlForMpv(xml, ep.media, headers);
                    if (!resolvedUrl.isEmpty()) {
                        ep.url = resolvedUrl;
                        if (headers != null && !headers.isEmpty()) {
                            Cms.mergeHeaders(ep.headers, headers);
                        }
                        return true;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private BiliPlayback() {}
}
