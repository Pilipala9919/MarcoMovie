package com.pilipala.marcomovie;

import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** The home watchlist owns its script runtime. It never adds a site to the app configuration. */
final class HomeModules {
    private final HomeScreen home;
    private final MainActivity activity;
    private final List<TextView> buttons = new ArrayList<>();
    private final List<HomeModuleRegistry.Module> modules;
    private int selected = -1;
    private int request;
    final LinearLayout body;
    final LinearLayout library;
    private View firstPoster;

    HomeModules(HomeScreen home, MainActivity activity, List<HomeModuleRegistry.Module> modules) {
        this.home = home;
        this.activity = activity;
        this.modules = modules;
        for (int i = 0; i < modules.size(); i++) {
            final int index = i;
            buttons.add(
                    home.pill(
                            modules.get(i).title,
                            "home-module:" + modules.get(i).id,
                            () -> toggle(index)));
        }
        body = activity.vertical();
        body.setClipChildren(false);
        body.setClipToPadding(false);
        body.setVisibility(View.GONE);
        library = activity.vertical();
        library.setClipChildren(false);
        library.setClipToPadding(false);
    }

    void addButtons(LinearLayout heading, LinearLayout.LayoutParams size) {
        for (TextView button : buttons) {
            button.setMaxWidth(activity.dp(128));
            heading.addView(button, new LinearLayout.LayoutParams(size));
        }
    }

    private void toggle(int index) {
        if (selected == index) {
            close();
            return;
        }
        if (selected >= 0) buttons.get(selected).setSelected(false);
        selected = index;
        buttons.get(index).setSelected(true);
        library.setVisibility(View.GONE);
        body.setVisibility(View.VISIBLE);
        load(modules.get(index));
        home.refreshModuleNavigation();
    }

    boolean close() {
        if (selected < 0) return false;
        TextView button = buttons.get(selected);
        selected = -1;
        request++;
        body.setVisibility(View.GONE);
        library.setVisibility(View.VISIBLE);
        button.setSelected(false);
        button.requestFocus();
        home.refreshModuleNavigation();
        return true;
    }

    private void load(HomeModuleRegistry.Module module) {
        int ticket = ++request;
        JSONObject settings = HomeModuleRegistry.settings(activity, module);
        if (settings.length() != module.inputs.length()) {
            showMessage("请先在设置的「首页模块」中填写模块配置");
            return;
        }
        showMessage("正在加载" + module.title + "…");
        activity.worker.execute(
                () -> {
                    Cms.Listing listing = null;
                    try {
                        listing = fetch(module, settings);
                    } catch (Exception error) {
                        android.util.Log.w("MarcoHomeModules", "Could not load " + module.id);
                    }
                    Cms.Listing result = listing;
                    activity.ui.post(
                            () -> {
                                if (ticket != request || !home.active() || activity.privateMode)
                                    return;
                                if (result == null) showMessage("加载失败。重新打开模块可重试。");
                                else if (result.videos.isEmpty()) showMessage("暂无影片");
                                else showPosters(result);
                                home.refreshModuleNavigation();
                            });
                });
    }

    private Cms.Listing fetch(HomeModuleRegistry.Module module, JSONObject settings)
            throws Exception {
        Cms.Site runtime = new Cms.Site();
        runtime.key = "internal-home-module-" + module.id;
        runtime.type = 3;
        runtime.api = "assets://js-host/home-module-" + module.id + ".js";
        runtime.searchable = false;
        runtime.ext = new JSONObject().put("_mm_entrySource", module.script);
        JsEngine engine =
                new JsEngine(activity.getApplication(), new Cms.Config(), runtime, 12_000);
        try {
            return Cms.listing(engine.homeModule(settings));
        } finally {
            engine.close();
        }
    }

    private void showMessage(String message) {
        body.removeAllViews();
        firstPoster = null;
        TextView label = activity.text(message, 13, MainActivity.MUTED);
        label.setPadding(activity.dp(4), activity.dp(12), 0, activity.dp(12));
        body.addView(label);
    }

    private void showPosters(Cms.Listing listing) {
        body.removeAllViews();
        int columns = home.moduleColumns();
        View[] above = new View[columns];
        int count = Math.min(60, listing.videos.size());
        for (int start = 0; start < count; start += columns) {
            LinearLayout row = activity.row();
            row.setClipChildren(false);
            row.setClipToPadding(false);
            row.setPadding(0, activity.dp(6), 0, activity.dp(22));
            body.addView(row);
            View left = null;
            for (int column = 0; column < columns; column++) {
                int index = start + column;
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
                size.rightMargin = activity.dp(column == columns - 1 ? 0 : 14);
                if (index >= count) {
                    row.addView(new View(activity), size);
                    continue;
                }
                View poster = home.modulePoster(listing.videos.get(index), index);
                row.addView(poster, size);
                if (index == 0) firstPoster = poster;
                poster.setNextFocusUpId(
                        above[column] == null
                                ? buttons.get(selected).getId()
                                : above[column].getId());
                if (above[column] != null) above[column].setNextFocusDownId(poster.getId());
                above[column] = poster;
                if (left != null) {
                    left.setNextFocusRightId(poster.getId());
                    poster.setNextFocusLeftId(left.getId());
                }
                left = poster;
            }
        }
    }

    void wire(View source, int upId) {
        int next = source.getNextFocusRightId();
        View previous = source;
        int down =
                selected < 0
                        ? source.getNextFocusDownId()
                        : firstPoster == null ? buttons.get(selected).getId() : firstPoster.getId();
        for (TextView button : buttons) {
            previous.setNextFocusRightId(button.getId());
            button.setNextFocusLeftId(previous.getId());
            button.setNextFocusUpId(upId);
            button.setNextFocusDownId(down);
            previous = button;
        }
        previous.setNextFocusRightId(next == source.getId() ? previous.getId() : next);
        View nextButton = activity.findViewById(next);
        if (nextButton != null && nextButton != source) {
            nextButton.setNextFocusLeftId(previous.getId());
        }
        if (selected >= 0) source.setNextFocusDownId(down);
    }
}
