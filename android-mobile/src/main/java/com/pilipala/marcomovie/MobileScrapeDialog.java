// Copyright (C) 2026 Pilipala
// SPDX-License-Identifier: GPL-3.0-only
package com.pilipala.marcomovie;

import android.text.InputType;
import android.widget.EditText;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;

/** User-initiated public metadata search only. Never send a playback URL or subscription details. */
final class MobileScrapeDialog {
    private static final OkHttpClient HTTP =
            new OkHttpClient.Builder()
                    .callTimeout(5, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .build();
    private static long latest;
    private final long request;
    private final MainActivity a;
    private final int ticket;
    private final int engineEpoch;
    private final String key;
    private final Cms.Site site;
    private final Cms.Video video;
    private final Runnable update;
    private final JSONObject previous;
    private final android.view.View anchor;

    private MobileScrapeDialog(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            android.view.View anchor,
            Runnable update) {
        this.a = a;
        this.site = site;
        this.video = video;
        this.update = update;
        this.anchor = anchor;
        ticket = a.generation;
        engineEpoch = a.engineEpoch;
        key = MobileSeriesScrape.key(a, site, video);
        previous = MobileSeriesScrape.load(a, site, video);
        request = ++latest;
    }

    static void show(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            android.view.View anchor,
            Runnable update) {
        MobileScrapeDialog dialog = new MobileScrapeDialog(a, site, video, anchor, update);
        if (dialog.key.isEmpty()) {
            a.toast(a.privateMode ? "隐私模式下不联网刮削" : "请等待当前片源加载完成");
            return;
        }
        dialog.open();
    }

    private boolean valid() {
        return latest == request
                && !a.isFinishing()
                && !a.isDestroyed()
                && ticket == a.generation
                && engineEpoch == a.engineEpoch
                && key.equals(anchor.getTag())
                && key.equals(MobileSeriesScrape.key(a, site, video));
    }

    private void open() {
        if (previous == null) {
            prompt();
            return;
        }
        String[] actions =
                previous.has("episodes")
                        ? new String[] {"重新选片", "校正分集偏移", "清除绑定，恢复原始资料"}
                        : new String[] {"重新选片", "清除绑定，恢复原始资料"};
        MobileBottomSheet.showPicker(
                a,
                "已绑定 · " + label(previous),
                "只影响当前订阅和片源，不改动播放记录",
                actions,
                -1,
                i -> {
                    if (!valid()) return;
                    if (i == 0) prompt();
                    else if (i == actions.length - 1)
                        new AppDialog.Builder(a)
                                .setTitle("清除本片刮削资料？")
                                .setPositiveButton("清除", (d, w) -> commit(null, true))
                                .setNegativeButton("取消", null)
                                .show();
                    else offset();
                });
    }

    private EditText field(String text) {
        EditText input = new EditText(a);
        input.setSingleLine(true);
        input.setTextColor(MobileTheme.of(a).textPrimary);
        input.setText(text);
        input.setSelection(text.length());
        return input;
    }

    private void offset() {
        EditText input = field(String.valueOf(previous.optInt("offset", 0)));
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
        new AppDialog.Builder(a)
                .setTitle("校正分集偏移")
                .setMessage("例如填 1，片源第 2 集将显示官方第 3 集的标题。填 0 恢复。")
                .setView(input)
                .setPositiveButton(
                        "应用",
                        (d, w) -> {
                            try {
                                int n = Integer.parseInt(input.getText().toString().trim());
                                if (n < -999 || n > 999) throw new IllegalArgumentException();
                                commit(previous.put("offset", n), true);
                            } catch (Exception e) {
                                a.toast("请输入 -999 至 999 的整数");
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void prompt() {
        String title = EpisodeNameCleaner.cleanSearchTitle(video.title);
        EditText input = field(previous == null ? title : previous.optString("title", title));
        AppDialog.Builder b =
                new AppDialog.Builder(a)
                        .setTitle("作品刮削")
                        .setMessage("仅将片名发送到豆瓣和 Bangumi。自动匹配要求片名、年份、类型和季数一致且只有一个结果。")
                        .setView(input)
                        .setPositiveButton(
                                "手动选片", (d, w) -> search(input.getText().toString().trim(), false))
                        .setNegativeButton("取消", null);
        if (previous == null) b.setNeutralButton("自动匹配", (d, w) -> search(title, true));
        b.show();
    }

    private void search(String query, boolean automatic) {
        if (!valid()) return;
        if (query.isEmpty()
                || query.length() > 120
                || query.contains("://")
                || query.contains("/")
                || query.contains("\\")
                || query.contains("?")
                || query.contains("@")) {
            a.toast("请只输入作品名，不要包含路径或链接");
            return;
        }
        a.toast("正在检索作品…");
        a.worker.execute(
                () -> {
                    if (ticket != a.generation || a.privateMode || engineEpoch != a.engineEpoch)
                        return;
                    List<JSONObject> found = new ArrayList<>();
                    boolean complete = false;
                    try {
                        String q = URLEncoder.encode(query, "UTF-8");
                        JSONObject douban =
                                fetch(
                                        "https://m.douban.com/rexxar/api/v2/search/weixin?q="
                                                + q
                                                + "&count=12",
                                        true);
                        parseDouban(douban, found);
                        if (ticket != a.generation || a.privateMode) return;
                        JSONObject bangumi =
                                fetch(
                                        "https://api.bgm.tv/search/subject/"
                                                + q
                                                + "?responseGroup=large&max_results=8",
                                        false);
                        parseBangumi(bangumi, found);
                        complete =
                                doubanItems(douban) != null
                                        && bangumi != null
                                        && (bangumi.optJSONArray("list") != null
                                                || bangumi.optInt("results", -1) == 0);
                    } catch (Exception ignored) {
                    }
                    final boolean all = complete;
                    a.ui.post(
                            () -> {
                                if (!valid()) return;
                                if (found.isEmpty()) {
                                    a.toast("未找到作品或服务暂不可用，请更换关键词重试");
                                    return;
                                }
                                JSONObject exact =
                                        all ? MobileSeriesScrape.exact(video, found) : null;
                                if (automatic && exact != null) {
                                    hydrate(exact, false);
                                    return;
                                }
                                if (exact != null) {
                                    found.remove(exact);
                                    found.add(0, exact);
                                }
                                String[] labels = new String[found.size()];
                                int selected = -1;
                                for (int i = 0; i < labels.length; i++) {
                                    JSONObject c = found.get(i);
                                    if (previous != null
                                            && previous.optString("provider")
                                                    .equals(c.optString("provider"))
                                            && previous.optString("id").equals(c.optString("id")))
                                        selected = i;
                                    labels[i] = (c == exact ? "精确匹配 · " : "") + label(c);
                                }
                                MobileBottomSheet.showPicker(
                                        a,
                                        "选择正确的作品",
                                        automatic ? "未自动绑定，请确认候选作品" : "可按年份、来源和类型核对",
                                        labels,
                                        selected,
                                        i -> hydrate(found.get(i), true));
                            });
                });
    }

    static String label(JSONObject c) {
        String source = "douban".equals(c.optString("provider")) ? "豆瓣" : "Bangumi";
        String kind =
                "movie".equals(c.optString("kind"))
                        ? "电影"
                        : "tv".equals(c.optString("kind")) ? "剧集" : "动画";
        return c.optString("title")
                + " · "
                + c.optString("year")
                + " · "
                + kind
                + " · "
                + source
                + (c.optInt("count") > 0 ? " · " + c.optInt("count") + "集" : "");
    }

    private static JSONObject fetch(String url, boolean douban) {
        Request.Builder request =
                new Request.Builder()
                        .url(url)
                        .header("User-Agent", douban ? Cms.USER_AGENT : "MarcoMovie/Android");
        if (douban) request.header("Referer", "https://m.douban.com/");
        try (Response response = HTTP.newCall(request.build()).execute()) {
            if (response.isSuccessful() && response.body() != null)
                return new JSONObject(Cms.read(response.body().byteStream(), 512 * 1024));
        } catch (Exception ignored) {
        }
        return null;
    }

    private static JSONArray doubanItems(JSONObject json) {
        if (json == null) return null;
        JSONObject subjects = json.optJSONObject("subjects");
        return subjects == null ? json.optJSONArray("items") : subjects.optJSONArray("items");
    }

    static void parseDouban(JSONObject json, List<JSONObject> out) throws Exception {
        JSONArray items = doubanItems(json);
        if (items == null) return;
        for (int i = 0; i < Math.min(items.length(), 12); i++) {
            JSONObject row = items.optJSONObject(i);
            if (row == null) continue;
            JSONObject t = row.optJSONObject("target");
            if (t == null) t = row;
            String type = row.optString("target_type", t.optString("type"));
            if (!"tv".equals(type) && !"movie".equals(type)) continue;
            add(
                    out,
                    "douban",
                    t.optString("id"),
                    type,
                    t.optString("title"),
                    t.optString("year"),
                    t.optString("cover_url"),
                    "",
                    t.optInt("episodes_count"));
        }
    }

    static void parseBangumi(JSONObject json, List<JSONObject> out) throws Exception {
        JSONArray items = json == null ? null : json.optJSONArray("list");
        if (items == null) return;
        for (int i = 0; i < Math.min(items.length(), 8); i++) {
            JSONObject row = items.optJSONObject(i);
            if (row == null || row.optInt("type") != 2 || row.optBoolean("nsfw", false)) continue;
            String name = row.optString("name_cn").trim();
            JSONObject images = row.optJSONObject("images");
            String date = row.optString("air_date");
            int count = row.optInt("eps_count", row.optInt("eps"));
            add(
                    out,
                    "bangumi",
                    row.optString("id"),
                    count > 1 ? "tv" : "anime",
                    name.isEmpty() ? row.optString("name") : name,
                    date.length() >= 4 ? date.substring(0, 4) : "",
                    images == null ? "" : images.optString("large"),
                    row.optString("summary"),
                    count);
        }
    }

    private static void add(
            List<JSONObject> out,
            String provider,
            String id,
            String kind,
            String title,
            String year,
            String poster,
            String synopsis,
            int count)
            throws Exception {
        if (!id.matches("[1-9][0-9]{0,11}") || title.trim().isEmpty() || "null".equals(title))
            return;
        out.add(
                new JSONObject()
                        .put("provider", provider)
                        .put("id", id)
                        .put("kind", kind)
                        .put("title", title.trim())
                        .put("year", year)
                        .put("poster", poster)
                        .put("synopsis", synopsis)
                        .put("count", count));
    }

    static JSONObject episodes(JSONObject json) throws Exception {
        JSONArray items = json == null ? null : json.optJSONArray("data");
        JSONObject titles = new JSONObject();
        if (items != null)
            for (int i = 0; i < Math.min(items.length(), 100); i++) {
                JSONObject row = items.optJSONObject(i);
                if (row == null || row.optInt("type", 0) != 0) continue;
                double n = row.optDouble("ep", row.optDouble("sort", 0));
                if (!(n > 0 && n <= 9999 && n == (int) n)) continue;
                String title = row.optString("name_cn").trim();
                if (title.isEmpty()) title = row.optString("name").trim();
                if (!title.isEmpty()) titles.put(String.valueOf((int) n), title);
            }
        return titles;
    }

    private void hydrate(JSONObject c, boolean manual) {
        if (!valid()) return;
        a.toast("正在获取作品资料…");
        a.worker.execute(
                () -> {
                    try {
                        String id = c.optString("id");
                        if ("douban".equals(c.optString("provider"))) {
                            JSONObject detail =
                                    fetch(
                                            "https://m.douban.com/rexxar/api/v2/"
                                                    + c.optString("kind")
                                                    + "/"
                                                    + id,
                                            true);
                            if (detail != null) {
                                if (!id.equals(detail.optString("id", id))
                                        || (!manual
                                                && !c.optString("year")
                                                        .equals(
                                                                detail.optString(
                                                                        "year",
                                                                        c.optString("year"))))) {
                                    a.ui.post(
                                            () -> {
                                                if (valid()) a.toast("作品资料不一致，未绑定");
                                            });
                                    return;
                                }
                                c.put("synopsis", detail.optString("intro"));
                                JSONObject pic = detail.optJSONObject("pic");
                                if (pic != null)
                                    c.put("poster", pic.optString("large", c.optString("poster")));
                            }
                        } else {
                            JSONObject titles =
                                    episodes(
                                            fetch(
                                                    "https://api.bgm.tv/v0/episodes?subject_id="
                                                            + id
                                                            + "&type=0&limit=100",
                                                    false));
                            if (titles.length() > 0) c.put("episodes", titles);
                        }
                        if (!c.optString("poster").startsWith("https://")) c.remove("poster");
                    } catch (Exception ignored) {
                        a.ui.post(
                                () -> {
                                    if (valid()) a.toast("获取作品资料失败，未修改");
                                });
                        return;
                    }
                    a.ui.post(
                            () -> {
                                if (!valid()) return;
                                if (!manual) {
                                    commit(c, false);
                                    return;
                                }
                                String synopsis = c.optString("synopsis");
                                new AppDialog.Builder(a)
                                        .setTitle(label(c))
                                        .setMessage(
                                                (synopsis.length() > 150
                                                                ? synopsis.substring(0, 150) + "…"
                                                                : synopsis)
                                                        + (previous == null
                                                                ? "\n绑定后可随时恢复原始资料。"
                                                                : "\n将替换已有绑定及分集校正。"))
                                        .setPositiveButton("确认绑定", (d, w) -> commit(c, true))
                                        .setNegativeButton("取消", null)
                                        .show();
                            });
                });
    }

    private void commit(JSONObject binding, boolean replace) {
        if (!valid()) return;
        if (!MobileSeriesScrape.save(a, key, binding, replace)) {
            a.toast("已有绑定，未自动更改");
            return;
        }
        latest++;
        a.toast(binding == null ? "已恢复片源资料" : "已绑定 · " + binding.optString("title"));
        update.run();
    }
}
