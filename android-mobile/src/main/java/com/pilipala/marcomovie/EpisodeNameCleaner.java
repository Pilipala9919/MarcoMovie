package com.pilipala.marcomovie;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java episode & media title purifier for messy CMS / netdisk filenames (strips promotional
 * watermarks, anti-harmony symbols, release codec tags, and normalizes {@code S01E12} / {@code 第 12
 * 集} while preserving optional size/quality badges).
 */
final class EpisodeNameCleaner {
    static final class CleanedEpisode {
        final String shortLabel;
        final String subtitle;
        final String specBadge;
        final int seasonNumber;
        final int episodeNumber;

        CleanedEpisode(
                String shortLabel,
                String subtitle,
                String specBadge,
                int seasonNumber,
                int episodeNumber) {
            this.shortLabel = shortLabel;
            this.subtitle = subtitle;
            this.specBadge = specBadge;
            this.seasonNumber = seasonNumber;
            this.episodeNumber = episodeNumber;
        }
    }

    private static final Pattern LEADING_BRACKET_BADGE =
            Pattern.compile("^\\[([^\\]]{1,24})\\]\\s*(.*)$");
    private static final Pattern SIZE_BADGE =
            Pattern.compile("(?i)(\\d+(?:\\.\\d+)?\\s*(?:GB|MB|GiB|MiB))");
    private static final Pattern QUALITY_BADGE =
            Pattern.compile(
                    "(?i)\\b(4K|2160P|1080P|720P|HDR10\\+?|HDR|DV|Dolby\\s*Vision|REMUX)\\b");
    private static final Pattern AD_BRACKETS =
            Pattern.compile(
                    "(?i)[\\[【(（][^\\]】)）]*(?:扫码|关注|公众号|防失联|群|资源|网盘|夸克|阿里|百度|UC|更新至|全\\d+集|免费|首发|福利|订阅|频道)[^\\]】)）]*[\\]】)）]");
    private static final Pattern EXTENSION =
            Pattern.compile("(?i)\\.(?:mkv|mp4|ts|flv|avi|mov|m3u8|webm|iso|rmvb)$");
    private static final Pattern SXX_EXX =
            Pattern.compile(
                    "(?i)(?:^|[^A-Za-z0-9])S(\\d{1,2})\\s*[.\\-_ ]?\\s*E(\\d{1,4})(?![0-9])");
    private static final Pattern CN_SEASON_EP =
            Pattern.compile(
                    "(?:第\\s*([一二三四五六七八九十百零两\\d]{1,4})\\s*[季部]\\s*)?第\\s*([一二三四五六七八九十百零两\\d]{1,4})\\s*([集话期篇回])");
    private static final Pattern EP_TOKEN =
            Pattern.compile("(?i)(?:^|[.\\-_\\s\\[【(（])(?:EP?|Episode)\\s*0*(\\d{1,4})(?![0-9])");
    private static final Pattern PURE_NUMBER = Pattern.compile("^0*(\\d{1,4})$");
    private static final Pattern CODEC_TAIL =
            Pattern.compile(
                    "(?i)[.\\-_\\s]+(?:2160p|1080p|720p|4k|web-?dl|webrip|bluray|bdrip|hdrip|remux|x264|x265|h264|h265|hevc|avc|10bit|8bit|hdr10\\+?|hdr|dv|ddp\\d*(?:\\.\\d+)?|aac\\d*(?:\\.\\d+)?|atmos|truehd|dts|flac|chs|cht|eng|mp4|mkv).*$");
    private static final Pattern TRAILING_PLAIN_TECH =
            Pattern.compile(
                    "(?i)[\\s·:：._\\-]+(?:4k|2k|2160p|1080p|720p|480p|hd1080p|hd720p|60fps|hdr10?\\+?|dv|dovi|sdr|hq|hd|uhd|web-?dl|webrip|bluray|bdrip|hdrip|hdtv|remux|hevc|avc|h\\.?265|h\\.?264|x265|x264|10bit|8bit|ddp\\d*(?:\\.\\d+)?|aac\\d*(?:\\.\\d+)?|eac3|e-?ac-?3|ac3|ac-?3|atmos|truehd|dts|flac|chs(?:&(?:cht|jpn|eng|kor))?|cht|eng|jpn|kor|v2|fix|fin|end|国语|粤语|中字|双语|双字|中韩双字|中英双字|韩语中字|日语中字|英语中字|国粤双语|超清|高清|臻彩|杜比|无水印|完结|修正|内封[^\\s._\\-]*|内嵌[^\\s._\\-]*)$");
    private static final Pattern TRAILING_BRACKET_TECH =
            Pattern.compile(
                    "(?i)\\s*[\\[【(（](?:4k|2k|2160p|1080p|720p|480p|hd1080p|hd720p|60fps|hdr10?\\+?|dv|dovi|hq|hd|uhd|web-?dl|webrip|bluray|bdrip|hdrip|hdtv|remux|hevc|avc|h\\.?265|h\\.?264|x265|x264|10bit|8bit|aac[^\\]】)）]*|ddp[^\\]】)）]*|atmos|dts|flac|chs[^\\]】)）]*|cht[^\\]】)）]*|eng|jpn|kor|国语|粤语|中字|双语|双字|中韩双字|中英双字|韩语中字|日语中字|超清|高清|臻彩|杜比|无水印|完结)[\\]】)）]$");
    private static final Pattern EXTRA_EP_LABEL =
            Pattern.compile("(?i).*(预告|花絮|彩蛋|特辑|番外|先导|特别篇|SP\\d*|OVA|PV).*");
    private static final Pattern TRAILING_BRACKET_EP_NUM =
            Pattern.compile("(?<!\\d)[\\[【(（]\\s*(0*[1-9]\\d{0,2})\\s*[\\]】)）]$");
    private static final Pattern TRAILING_SEP_EP_NUM =
            Pattern.compile("(?:^|[\\s·:：._\\-】\\])）])(0[1-9]\\d?|[1-9]\\d{1,2})$");
    private static final Pattern TRAILING_SEP_EP_NUM_ANY =
            Pattern.compile("(?:^|[\\s·:：._\\-】\\])）])0*([1-9]\\d{0,2})$");
    private static final Pattern TRAILING_CJK_EP_NUM =
            Pattern.compile("[\\u4e00-\\u9fa5](0[1-9]\\d?|[1-9]\\d{1,2})$");
    private static final Pattern TRAILING_CODEC_NUM_GUARD =
            Pattern.compile("(?i)(?:^|[\\s·:：._\\-])[hx]\\.?26[45]$");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");
    private static final Pattern CJK_HARMONY_NOISE =
            Pattern.compile("(?<=[\\u4e00-\\u9fa5])[%*#^~_|]+(?=[\\u4e00-\\u9fa5])");
    private static final Pattern LEADING_SEP = Pattern.compile("^[\\s·:：.\\-_—]+");
    private static final Pattern EDGE_SEP = Pattern.compile("^[.\\-_\\s]+|[.\\-_\\s]+$");
    private static final Pattern DANMU_BRACKET_SPECS =
            Pattern.compile(
                    "(?i)[\\[【(（]\\s*(?:[1248]K|\\d{3,4}P|HDR10?\\+?|WEB[- .]?DL|HEVC|中字|国语)(?:[ .+/_-][^\\]】)）]*)?[\\]】)）]");
    private static final Pattern DANMU_SEASON_TAIL = Pattern.compile("第[零一二三四五六七八九十百两0-9]+季\\s*$");
    private static final Pattern DANMU_TRAILING_PUNCT = Pattern.compile("[\\s.·_—\\-\\[(【（]+$");
    private static final Pattern SEARCH_BRACKET_TAGS =
            Pattern.compile(
                    "(?i)\\s*[\\[【(（](?:4K|2160P|1080P|720P|HD|BD|国语|粤语|双语|中字|完结|全\\d*集|更新)[^\\]】)）]*[\\]】)）]");
    private static final Pattern SUBTITLE_OUTER_BRACKETS =
            Pattern.compile("^[\\[【(（]\\s*|\\s*[\\]】)）]$");
    private static final Pattern SUBTITLE_PURE_SPECS =
            Pattern.compile("(?i)^(?:1080p|2160p|4k|hdr|mp4|mkv|h264|h265|web-?dl|chs|cht)+$");
    private static final Pattern CN_TEN_SPLIT = Pattern.compile("[十拾]");
    private static final Pattern[] DANMU_MARKERS = {SXX_EXX, CN_SEASON_EP, EP_TOKEN};

    private EpisodeNameCleaner() {}

    static CleanedEpisode clean(String rawName, String seriesTitle, int fallbackEpNumber) {
        int fallback = Math.max(1, fallbackEpNumber);
        if (rawName == null || rawName.trim().isEmpty()) {
            return new CleanedEpisode("第 " + fallback + " 集", "", null, 1, fallback);
        }
        String s = rawName.trim();
        int nl = s.indexOf('\n');
        if (nl >= 0) s = s.substring(0, nl).trim();
        s = MULTI_SPACE.matcher(s.replace('\r', ' ')).replaceAll(" ").trim();

        String badge = null;
        Matcher leadBadge = LEADING_BRACKET_BADGE.matcher(s);
        if (leadBadge.matches()) {
            String candidate = leadBadge.group(1).trim();
            if (SIZE_BADGE.matcher(candidate).find() || QUALITY_BADGE.matcher(candidate).find()) {
                badge = candidate;
                s = leadBadge.group(2).trim();
            }
        }
        if (badge == null) {
            Matcher sizeM = SIZE_BADGE.matcher(s);
            Matcher qualM = QUALITY_BADGE.matcher(s);
            String sizePart =
                    sizeM.find() ? sizeM.group(1).toUpperCase(Locale.ROOT).replace(" ", "") : null;
            String qualPart = qualM.find() ? qualM.group(1).toUpperCase(Locale.ROOT) : null;
            if (sizePart != null && qualPart != null) badge = qualPart + " · " + sizePart;
            else if (sizePart != null) badge = sizePart;
            else if (qualPart != null) badge = qualPart;
        }

        // Strip promotional brackets and file extensions
        s = AD_BRACKETS.matcher(s).replaceAll(" ").trim();
        s = EXTENSION.matcher(s).replaceAll("").trim();
        // Strip anti-harmony separators inside CJK characters (e.g. 生%活*大*爆#炸 -> 生活大爆炸)
        s = CJK_HARMONY_NOISE.matcher(s).replaceAll("");

        // Deduplicate mirrored title ("E01 E01")
        if (s.length() > 8 && s.length() % 2 == 1) {
            int half = s.length() / 2;
            if (s.charAt(half) == ' '
                    && s.substring(0, half).equalsIgnoreCase(s.substring(half + 1))) {
                s = s.substring(0, half).trim();
            }
        }

        // Remove leading series title if repeated in episode filename
        if (seriesTitle != null && !seriesTitle.trim().isEmpty()) {
            String cleanSeries = cleanSearchTitle(seriesTitle);
            if (!cleanSeries.isEmpty()
                    && s.startsWith(cleanSeries)
                    && s.length() > cleanSeries.length()) {
                s = LEADING_SEP.matcher(s.substring(cleanSeries.length())).replaceFirst("").trim();
            }
        }

        int season = 1;
        int ep = fallback;
        String unit = "集";
        boolean matchedEp = false;

        Matcher mSxx = SXX_EXX.matcher(s);
        if (mSxx.find()) {
            season = safeInt(mSxx.group(1), 1);
            ep = safeInt(mSxx.group(2), fallback);
            matchedEp = true;
            String after = s.substring(mSxx.end()).trim();
            after =
                    LEADING_SEP
                            .matcher(CODEC_TAIL.matcher(after).replaceAll(""))
                            .replaceFirst("")
                            .trim();
            String label =
                    season > 1
                            ? String.format(Locale.US, "S%02dE%02d", season, ep)
                            : ("第 " + ep + " 集");
            return new CleanedEpisode(label, sanitizeSubtitle(after), badge, season, ep);
        }

        Matcher mCn = CN_SEASON_EP.matcher(s);
        if (mCn.find()) {
            if (mCn.group(1) != null) season = parseChineseInt(mCn.group(1), 1);
            ep = parseChineseInt(mCn.group(2), fallback);
            unit = mCn.group(3);
            matchedEp = true;
            String after = s.substring(mCn.end()).trim();
            after =
                    LEADING_SEP
                            .matcher(CODEC_TAIL.matcher(after).replaceAll(""))
                            .replaceFirst("")
                            .trim();
            return new CleanedEpisode(
                    "第 " + ep + " " + unit, sanitizeSubtitle(after), badge, season, ep);
        }

        Matcher mEp = EP_TOKEN.matcher(s);
        if (mEp.find()) {
            ep = safeInt(mEp.group(1), fallback);
            matchedEp = true;
            String after = s.substring(mEp.end()).trim();
            after =
                    LEADING_SEP
                            .matcher(CODEC_TAIL.matcher(after).replaceAll(""))
                            .replaceFirst("")
                            .trim();
            return new CleanedEpisode("第 " + ep + " 集", sanitizeSubtitle(after), badge, season, ep);
        }

        String beforeCodec = s;
        String techStripped = stripTrailingTechTokens(s);
        Matcher mNum = PURE_NUMBER.matcher(techStripped);
        if (mNum.matches()) {
            ep = safeInt(mNum.group(1), fallback);
            return new CleanedEpisode("第 " + ep + " 集", "", badge, 1, ep);
        }

        int trailingEp = extractTrailingEpisodeNumber(beforeCodec, seriesTitle, false);
        if (trailingEp > 0) {
            return new CleanedEpisode("第 " + trailingEp + " 集", "", badge, 1, trailingEp);
        }

        s = CODEC_TAIL.matcher(s).replaceAll("").trim();
        s = EDGE_SEP.matcher(s).replaceAll("").trim();
        Matcher mNumAfterCodec = PURE_NUMBER.matcher(s);
        if (mNumAfterCodec.matches()) {
            ep = safeInt(mNumAfterCodec.group(1), fallback);
            return new CleanedEpisode("第 " + ep + " 集", "", badge, 1, ep);
        }
        if (s.isEmpty() || (!matchedEp && s.length() > 26)) {
            return new CleanedEpisode(
                    "第 " + fallback + " 集", s.length() <= 32 ? s : "", badge, 1, fallback);
        }
        return new CleanedEpisode(s, "", badge, 1, fallback);
    }

    static String stripTrailingTechTokens(String raw) {
        if (raw == null) return "";
        String cur = raw.trim();
        for (int i = 0; i < 16; i++) {
            String next = TRAILING_BRACKET_TECH.matcher(cur).replaceFirst("").trim();
            next = TRAILING_PLAIN_TECH.matcher(next).replaceFirst("").trim();
            next = EDGE_SEP.matcher(next).replaceAll("").trim();
            if (next.equals(cur)) break;
            cur = next;
        }
        return cur;
    }

    private static int parseValidTrailingEpisodeDigits(String candidate, String digits) {
        if (digits == null || digits.isEmpty()) return -1;
        if (TRAILING_CODEC_NUM_GUARD.matcher(candidate).find()) return -1;
        int n = parseChineseInt(digits, 0);
        if (n <= 0 || n > 999 || n == 720 || n == 480) return -1;
        return n;
    }

    private static int matchTrailingEpisodeNumberOnClean(
            String clean, boolean allowSingleDigitSep) {
        if (clean == null || clean.isEmpty()) return -1;
        Matcher mb = TRAILING_BRACKET_EP_NUM.matcher(clean);
        if (mb.find()) {
            int n = parseValidTrailingEpisodeDigits(clean, mb.group(1));
            if (n > 0) return n;
        }
        Pattern sepPattern = allowSingleDigitSep ? TRAILING_SEP_EP_NUM_ANY : TRAILING_SEP_EP_NUM;
        Matcher ms = sepPattern.matcher(clean);
        if (ms.find()) {
            int n = parseValidTrailingEpisodeDigits(clean, ms.group(1));
            if (n > 0) return n;
        }
        Matcher mc = TRAILING_CJK_EP_NUM.matcher(clean);
        if (mc.find()) {
            int n = parseValidTrailingEpisodeDigits(clean, mc.group(1));
            if (n > 0) return n;
        }
        return -1;
    }

    /**
     * Extracts a trailing episode number from messy netdisk episode names such as
     * {@code [LIBVIO]求婚大作战日版02}, {@code 太阳的后裔.02.1080p.AAC}, or
     * {@code 太阳的后裔[02][1080P]}, while rejecting extras, 4-digit years, codec numbers, and exact
     * movie/series title matches (e.g. {@code 速度与激情10}). Returns {@code -1} when absent.
     */
    static int extractTrailingEpisodeNumber(String raw, String seriesTitle) {
        return extractTrailingEpisodeNumber(raw, seriesTitle, true);
    }

    private static final Pattern CALENDAR_DATE_TAIL_RE =
            Pattern.compile(
                    "(?:^|[^0-9])(?:19|20)\\d{2}[.\\-_年](?:0?[1-9]|1[0-2])[.\\-_月](?:0?[1-9]|[12]\\d|3[01])(?:日|期)?$");

    static int extractTrailingEpisodeNumber(
            String raw, String seriesTitle, boolean allowSingleDigitSep) {
        if (raw == null) return -1;
        String base = raw.trim();
        if (base.isEmpty() || EXTRA_EP_LABEL.matcher(base).matches()) return -1;
        String cleanSeries = seriesTitle == null ? "" : cleanSearchTitle(seriesTitle).trim();
        String stripped = stripTrailingTechTokens(base);
        if (CALENDAR_DATE_TAIL_RE.matcher(stripped).find()) return -1;
        if (!cleanSeries.isEmpty() && stripped.equalsIgnoreCase(cleanSeries)) return -1;
        int n = matchTrailingEpisodeNumberOnClean(stripped, allowSingleDigitSep);
        if (n > 0) return n;
        // Fallback for release-group tails like ".02.1080p.AAC.HD-GROUP": only trust CODEC_TAIL
        // truncation when the prefix left before the match ends with a valid episode number.
        String codecTrimmed =
                EDGE_SEP.matcher(CODEC_TAIL.matcher(stripped).replaceAll("")).replaceAll("").trim();
        if (!codecTrimmed.isEmpty()
                && !codecTrimmed.equals(stripped)
                && !CALENDAR_DATE_TAIL_RE.matcher(codecTrimmed).find()
                && (cleanSeries.isEmpty() || !codecTrimmed.equalsIgnoreCase(cleanSeries))) {
            Matcher pure = PURE_NUMBER.matcher(codecTrimmed);
            if (pure.matches()) {
                return parseValidTrailingEpisodeDigits(codecTrimmed, pure.group(1));
            }
            return matchTrailingEpisodeNumberOnClean(codecTrimmed, allowSingleDigitSep);
        }
        return -1;
    }

    /** Purifies a search or scraped media title by stripping brackets, codecs, and harmony noise. */
    static String danmuSearchTitle(String raw) {
        String title = cleanSearchTitle(raw);
        title = EXTENSION.matcher(title).replaceFirst("");
        for (Pattern marker : DANMU_MARKERS) {
            Matcher m = marker.matcher(title);
            if (m.find() && m.start() > 0) title = title.substring(0, m.start());
        }
        title = DANMU_BRACKET_SPECS.matcher(title).replaceAll(" ");
        title = DANMU_SEASON_TAIL.matcher(title).replaceFirst("");
        return DANMU_TRAILING_PUNCT.matcher(title).replaceFirst("").trim();
    }

    static String cleanSearchTitle(String rawTitle) {
        if (rawTitle == null) return "";
        String t = rawTitle.trim();
        t = AD_BRACKETS.matcher(t).replaceAll(" ");
        t = CJK_HARMONY_NOISE.matcher(t).replaceAll("");
        t = SEARCH_BRACKET_TAGS.matcher(t).replaceAll("");
        t = CODEC_TAIL.matcher(t).replaceAll("");
        t = MULTI_SPACE.matcher(t).replaceAll(" ").trim();
        return t.isEmpty() ? rawTitle.trim() : t;
    }

    private static String sanitizeSubtitle(String sub) {
        if (sub == null || sub.isEmpty()) return "";
        String s = SUBTITLE_OUTER_BRACKETS.matcher(sub).replaceAll("").trim();
        if (s.length() > 28) s = s.substring(0, 28) + "…";
        if (SUBTITLE_PURE_SPECS.matcher(s).matches()) {
            return "";
        }
        return s;
    }

    private static int safeInt(String raw, int fallback) {
        try {
            int v = Integer.parseInt(raw.trim());
            return v > 0 ? v : fallback;
        } catch (Exception ignored) {
            return fallback;
        }
    }

    static int parseChineseInt(String raw, int fallback) {
        if (raw == null || raw.trim().isEmpty()) return fallback;
        String s = raw.trim();
        try {
            int d = Integer.parseInt(s);
            if (d > 0) return d;
        } catch (NumberFormatException ignored) {
        }
        String digits = "零一二三四五六七八九";
        if ("十".equals(s) || "拾".equals(s)) return 10;
        if (s.indexOf('十') >= 0 || s.indexOf('拾') >= 0) {
            String[] parts = CN_TEN_SPLIT.split(s, -1);
            int tens = parts[0].isEmpty() ? 1 : Math.max(1, digits.indexOf(parts[0].charAt(0)));
            int ones =
                    (parts.length > 1 && !parts[1].isEmpty())
                            ? Math.max(0, digits.indexOf(parts[1].charAt(0)))
                            : 0;
            int val = tens * 10 + ones;
            return val > 0 ? val : fallback;
        }
        int acc = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int idx = digits.indexOf(c);
            if (c == '两') idx = 2;
            if (idx >= 0) acc = acc * 10 + idx;
        }
        return acc > 0 ? acc : fallback;
    }
}
