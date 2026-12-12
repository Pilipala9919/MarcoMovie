package com.pilipala.marcomovie;

import org.json.JSONArray;
import org.json.JSONObject;

/** Strict detail matching: synthetic metadata only, with no Android device or HTTP calls. */
public final class MobileStrictTmdbChecks {
    private static int passed;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        passed++;
        System.out.println("PASS: strict TMDB " + label);
    }

    private static Cms.Video source(String title, String type, String year) {
        Cms.Video video = new Cms.Video();
        video.title = title;
        video.tag = type;
        video.year = year;
        return video;
    }

    private static JSONObject candidate(
            int id, String type, String title, String alias, String date) throws Exception {
        boolean tv = "tv".equals(type);
        return new JSONObject()
                .put("id", id)
                .put("media_type", type)
                .put(tv ? "name" : "title", title)
                .put(tv ? "original_name" : "original_title", alias)
                .put(tv ? "first_air_date" : "release_date", date);
    }

    private static JSONObject page(int page, int count, JSONObject... rows) throws Exception {
        JSONArray results = new JSONArray();
        for (JSONObject row : rows) results.put(row);
        return new JSONObject().put("page", page).put("total_pages", count).put("results", results);
    }

    public static void main(String[] args) throws Exception {
        Cms.Video video = source(" Ｅcho  Point (2022) ", "电影", "2022");
        String original = video.title;
        TmdbService.StrictDetailQuery query = TmdbService.strictDetailQuery(video);
        JSONObject match = candidate(1, "movie", "回声点", "Echo Point", "2022-06-01");
        JSONObject sameTitleOtherType = candidate(2, "tv", "Echo Point", "", "2022-01-01");
        JSONObject remake = candidate(3, "movie", "Echo Point", "", "2000-01-01");
        JSONObject extended = candidate(4, "movie", "Echo Point Returns", "", "2022-01-01");
        JSONObject undated = candidate(5, "movie", "Echo Point", "", "");
        JSONObject ambiguous = candidate(6, "movie", "Echo Point", "", "2022-09-01");

        check(
                TmdbService.pickStrictDetailHit(
                                query,
                                new JSONArray()
                                        .put(remake)
                                        .put(sameTitleOtherType)
                                        .put(match)
                                        .put(match))
                        == match,
                "matches declared original title and deduplicates a repeated ID");
        check(
                TmdbService.pickStrictDetailHit(
                                query,
                                new JSONArray()
                                        .put(sameTitleOtherType)
                                        .put(remake)
                                        .put(extended)
                                        .put(undated))
                        == null,
                "never uses substring, another kind, or uncertain/wrong year");
        check(
                TmdbService.pickStrictDetailHit(query, new JSONArray().put(match).put(ambiguous))
                        == null,
                "two distinct IDs block automatic matching even with equal years");
        check(
                TmdbService.pickStrictDetailHit(query, new JSONArray().put(match).put(undated))
                        == null,
                "missing year of a same-title competitor leaves uncertainty");
        check(
                TmdbService.strictDetailQuery(source("Echo Point (2022)", "movie", "2000")) == null,
                "conflicting declared years retain original data");
        check(
                TmdbService.strictDetailQuery(source("Echo Point", "", "2022")) == null,
                "an unknown kind remains manual");
        check(
                TmdbService.strictDetailQuery(source("Echo Point S02", "movie", "")) == null,
                "conflicting kind and season remain manual");
        TmdbService.StrictDetailQuery tv = TmdbService.strictDetailQuery(source("回声点第二季", "", ""));
        check(
                tv != null && tv.type.equals("tv") && tv.season == 2 && tv.title.equals("回声点"),
                "explicit television season extracts base title and correct season");
        TmdbService.StrictDetailQuery noYear =
                TmdbService.strictDetailQuery(source("Echo Point", "movie", ""));
        check(
                TmdbService.pickStrictDetailHit(noYear, new JSONArray().put(remake).put(match))
                        == null,
                "unknown source year never picks a remake by ranking");
        check(
                TmdbService.strictDetailQuery(source("1917", "movie", "")).title.equals("1917"),
                "numeric film names are not interpreted as a date suffix");
        JSONArray twoPages =
                TmdbService.fetchStrictSearch(n -> page(n, 2, n == 1 ? match : ambiguous));
        check(
                TmdbService.pickStrictDetailHit(query, twoPages) == null,
                "a matching work on the second page remains ambiguous");
        check(
                TmdbService.fetchStrictSearch(n -> page(1, 4, match)) == null,
                "results that cannot be checked within the page budget remain manual");
        check(
                TmdbService.fetchStrictSearch(n -> n == 1 ? page(n, 2, match) : null) == null,
                "never chooses based on a successful first page when page two fails");
        check(
                video.title.equals(original)
                        && video.year.equals("2022")
                        && video.description == null,
                "strict search does not mutate the source video");
        System.out.println("ALL PASS (" + passed + " strict TMDB detail checks)");
    }
}
