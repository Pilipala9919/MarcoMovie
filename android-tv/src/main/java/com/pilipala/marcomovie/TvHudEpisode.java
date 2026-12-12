package com.pilipala.marcomovie;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Format only the selected episode; the playback URL and synopsis are not labels. */
final class TvHudEpisode {
    private static final Pattern NUMBER =
            Pattern.compile(
                    "(?i)^((?:第\\s*[一二三四五六七八九十百零两\\d]+季\\s*)?第\\s*[一二三四五六七八九十百零两\\d]+\\s*[集话期回]|(?:S\\d{1,3})?(?:E|EP|Episode)\\s*\\d{1,4}|\\d{1,4})(?:[ ·:：._—-]+(.*))?$");

    private TvHudEpisode() {}

    static String label(String series, String name, String attached, String scraped) {
        String raw = name == null ? "" : name.trim();
        Matcher match = NUMBER.matcher(raw);
        if (!match.matches()) return raw;
        String number = match.group(1);
        if (number.matches("[0-9]{1,4}")) number = "第" + number + "集";
        String inline = match.group(2);
        for (String candidate : new String[] {inline, attached, scraped}) {
            if (candidate == null) continue;
            String title = candidate.trim();
            if (title.startsWith(match.group(1)) && !match.group(1).matches("[0-9]+")) {
                title = title.substring(match.group(1).length()).replaceFirst("^[ ·:：._—-]+", "");
            }
            Matcher ordinal = NUMBER.matcher(title);
            if (title.isEmpty()
                    || title.equalsIgnoreCase(series)
                    || title.contains("://")
                    || title.matches("(?i)正片|HD|4K|HDR|\\d+p|超清|null")
                    || (ordinal.matches() && ordinal.group(2) == null)) continue;
            return TvEpisodeFocusCard.episodeHeading(number, title);
        }
        return number;
    }

    static String scrapedTitle(
            String series, Cms.Line line, int index, SeriesScrapeStore.OverrideRecord saved) {
        if (saved == null || saved.officialEpisodeTitles.isEmpty() || index < 0) return "";
        TvSeriesScraper.ScrapedLine parsed =
                TvSeriesScraper.scrapeLine(series, line.name, line.episodes, saved);
        TvSeriesScraper.ScrapedEpisode selected = parsed.atSourceIndex(index);
        // This store is indexed only by episode number. Never reuse season 1 titles for season 2.
        if (parsed.multiSeason
                || selected == null
                || selected.isSpecial
                || selected.endEpisodeNumber > selected.episodeNumber
                || selected.isVarietyPeriod
                || !selected.variantTag.isEmpty()
                || !selected.partTag.isEmpty()) return "";
        return selected.episodeTitle;
    }
}
