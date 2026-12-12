// Copyright (C) 2026 Pilipala
// SPDX-License-Identifier: GPL-3.0-only
package com.pilipala.marcomovie;

import android.content.Context;
import android.content.SharedPreferences;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A reversible display overlay. The provider's video, episode names and URLs always
 * remain unchanged so corrections cannot migrate a bookmark or retarget playback.
 */
final class MobileSeriesScrape {
    private MobileSeriesScrape() {}

    static String key(String subscription, String site, String id, String title) {
        if (site == null
                || site.trim().isEmpty()
                || id == null
                || id.trim().isEmpty()
                || title == null
                || title.trim().isEmpty()) return "";
        String raw = new JSONArray().put(subscription).put(site).put(id).put(title).toString();
        return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static String key(MainActivity a, Cms.Site site, Cms.Video video) {
        if (a == null || a.privateMode || site == null || video == null) return "";
        return key(
                a.prefs.getString(Prefs.ACTIVE_SUBSCRIPTION_ID, ""),
                site.key,
                video.id,
                video.title == null || video.title.trim().isEmpty()
                        ? ""
                        : new JSONArray()
                                .put(video.title)
                                .put(video.year == null ? "" : video.year.trim())
                                .toString());
    }

    private static SharedPreferences store(MainActivity a) {
        return a.getSharedPreferences("mobile_series_overlays_v1", Context.MODE_PRIVATE);
    }

    static JSONObject load(MainActivity a, Cms.Site site, Cms.Video video) {
        String k = key(a, site, video);
        if (k.isEmpty()) return null;
        try {
            String raw = store(a).getString(k, null);
            return raw == null ? null : new JSONObject(raw);
        } catch (Exception ignored) {
            return null;
        }
    }

    static boolean save(MainActivity a, String k, JSONObject binding, boolean replace) {
        if (k.isEmpty() || a.privateMode) return false;
        SharedPreferences prefs = store(a);
        if (!replace && prefs.contains(k)) return false;
        if (binding == null) prefs.edit().remove(k).apply();
        else prefs.edit().putString(k, binding.toString()).apply();
        return true;
    }

    static String normalized(String title) {
        return EpisodeNameCleaner.cleanSearchTitle(title)
                .replaceAll("[\\s·:：._-]+", "")
                .toLowerCase(Locale.ROOT);
    }

    static int season(String title) {
        String text = EpisodeNameCleaner.cleanSearchTitle(title);
        if (!text.matches(
                "(?i).*?(第\\s*[一二三四五六七八九十百零两0-9]+\\s*季|season\\s*[0-9]+|s[0-9]{1,2})[)）\\]】]?\\s*$"))
            return 0;
        SeasonParser.SeasonMeta parsed = SeasonParser.parseSeasonMeta(text);
        return parsed.explicit ? parsed.seasonNumber : -1;
    }

    static String kind(Cms.Video v) {
        TmdbService.StrictDetailQuery query = TmdbService.strictDetailQuery(v);
        return query == null ? "" : query.type;
    }

    static JSONObject exact(Cms.Video v, List<JSONObject> candidates) {
        String title = normalized(v.title),
                kind = kind(v),
                year = v.year == null ? "" : v.year.trim();
        if (title.isEmpty()
                || kind.isEmpty()
                || !year.matches("(19|20)[0-9]{2}")
                || season(v.title) < 0) return null;
        JSONObject match = null;
        for (JSONObject c : candidates) {
            if (!title.equals(normalized(c.optString("title")))
                    || !kind.equals(c.optString("kind"))
                    || !year.equals(c.optString("year"))
                    || season(v.title) != season(c.optString("title"))
                    || !c.optString("id").matches("[1-9][0-9]*")) continue;
            if ("bangumi".equals(c.optString("provider")) && c.optInt("count") <= 1) return null;
            if (match != null
                    && (!match.optString("id").equals(c.optString("id"))
                            || !match.optString("provider").equals(c.optString("provider"))))
                return null;
            match = c;
        }
        return match;
    }

    static String episodeTitle(
            MainActivity a, Cms.Site site, Cms.Video video, Cms.Episode episode) {
        if (episode == null || video == null) return "";
        return episodeTitle(load(a, site, video), video.title, episode.name);
    }

    static String episodeTitle(JSONObject binding, String work, String raw) {
        if (binding == null || raw == null || !"tv".equals(binding.optString("kind"))) return "";
        JSONObject titles = binding.optJSONObject("episodes");
        if (titles == null) return "";
        String label = raw.trim();
        if (label.matches("(?i).*(预告|花絮|彩蛋|特辑|番外|先导|特别篇|SP[0-9]+|OVA|PV).*")) return "";
        // Never use the visible row index: the user may have reversed, filtered or offset the line.
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile(
                                "(?i)^(?:S([0-9]{1,2})\\s*[._ -]?E|(?:第([一二三四五六七八九十百零两0-9]+)季)?第|EP?\\s*)?([一二三四五六七八九十百零两0-9]{1,4})(?:[集话]|(?=[\\s·:：._-]|$)).*$")
                        .matcher(label);
        if (!m.matches()) return "";
        int requested = season(binding.optString("title"));
        if (requested == 0) requested = season(work);
        if (requested < 0) return "";
        String explicit = m.group(1) != null ? m.group(1) : m.group(2);
        if (explicit != null
                && EpisodeNameCleaner.parseChineseInt(explicit, 0) != Math.max(1, requested))
            return "";
        int ep = EpisodeNameCleaner.parseChineseInt(m.group(3), 0);
        if (ep <= 0) return "";
        int target = ep + binding.optInt("offset", 0);
        return target <= 0 ? "" : titles.optString(String.valueOf(target), "").trim();
    }
}
