package com.pilipala.marcomovie;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

final class HomeModuleRegistry {
    static final String SUFFIX = ".marco-home.json";
    private static final int MAX_MODULES = 3;
    private static final int MAX_BYTES = 128 * 1024;
    private static final String PREFIX = "module:";
    private static final String REVISION = "revision";

    static final class Module {
        final String id;
        final String title;
        final String script;
        final JSONObject inputs;

        Module(JSONObject manifest) throws IOException {
            id = manifest.optString("id");
            title = manifest.optString("title").trim();
            script = manifest.optString("script");
            JSONObject declared = manifest.optJSONObject("inputs");
            inputs = declared == null ? new JSONObject() : declared;
            if (manifest.optInt("version") != 1
                    || !id.matches("[a-z0-9][a-z0-9-]{0,39}")
                    || title.isEmpty()
                    || title.length() > 24
                    || script.trim().isEmpty()
                    || inputs.length() > 8
                    || (manifest.has("inputs") && declared == null)) {
                throw new IOException("首页模块格式无效");
            }
            for (Iterator<String> it = inputs.keys(); it.hasNext(); ) {
                String key = it.next();
                String label = inputs.optString(key).trim();
                if (!key.matches("[a-z][a-z0-9_]{0,31}")
                        || !(inputs.opt(key) instanceof String)
                        || label.isEmpty()
                        || label.length() > 32) {
                    throw new IOException("首页模块配置字段无效");
                }
            }
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("tv-home-modules", Context.MODE_PRIVATE);
    }

    static int revision(Context context) {
        return prefs(context).getInt(REVISION, 0);
    }

    private static SharedPreferences.Editor edit(SharedPreferences preferences) {
        return preferences.edit().putInt(REVISION, preferences.getInt(REVISION, 0) + 1);
    }

    private static String valueKey(Module module, String key) {
        return "value:" + module.id + ":" + key;
    }

    static List<Module> installed(Context context) {
        List<Module> modules = new ArrayList<>();
        for (Map.Entry<String, ?> entry : prefs(context).getAll().entrySet()) {
            if (!entry.getKey().startsWith(PREFIX) || !(entry.getValue() instanceof String))
                continue;
            try {
                modules.add(new Module(new JSONObject((String) entry.getValue())));
            } catch (IOException | JSONException ignored) {
                // A damaged manifest does not prevent other modules or the home screen from
                // opening.
            }
        }
        Collections.sort(modules, (first, second) -> first.id.compareTo(second.id));
        return modules;
    }

    static synchronized void install(Context context, byte[] bytes) throws Exception {
        if (bytes.length > MAX_BYTES) throw new IOException("首页模块超过 128 KB");
        String json = new String(bytes, StandardCharsets.UTF_8).trim();
        Module module = new Module(new JSONObject(json));
        SharedPreferences preferences = prefs(context);
        if (!preferences.contains(PREFIX + module.id) && installed(context).size() >= MAX_MODULES) {
            throw new IOException("首页最多安装 " + MAX_MODULES + " 个模块");
        }
        if (!edit(preferences).putString(PREFIX + module.id, json).commit()) {
            throw new IOException("首页模块保存失败");
        }
    }

    static JSONObject settings(Context context, Module module) {
        JSONObject settings = new JSONObject();
        for (Iterator<String> it = module.inputs.keys(); it.hasNext(); ) {
            String key = it.next();
            String value = prefs(context).getString(valueKey(module, key), "").trim();
            if (value.isEmpty()) continue;
            try {
                settings.put(key, value);
            } catch (JSONException invalid) {
                throw new IllegalStateException(invalid);
            }
        }
        return settings;
    }

    static synchronized boolean setValue(Context context, Module module, String key, String value) {
        return module.inputs.has(key)
                && value.length() <= 256
                && edit(prefs(context)).putString(valueKey(module, key), value.trim()).commit();
    }

    static synchronized boolean remove(Context context, Module module) {
        SharedPreferences preferences = prefs(context);
        SharedPreferences.Editor edit = edit(preferences).remove(PREFIX + module.id);
        String prefix = "value:" + module.id + ":";
        for (String key : preferences.getAll().keySet()) {
            if (key.startsWith(prefix)) edit.remove(key);
        }
        return edit.commit();
    }

    static void showSettings(MainActivity activity) {
        List<Module> modules = installed(activity);
        String[] labels = new String[modules.size() + 1];
        labels[0] = "导入本地首页模块";
        for (int i = 0; i < modules.size(); i++) labels[i + 1] = modules.get(i).title;
        new AppDialog.Builder(activity)
                .setTitle("首页模块")
                .setItems(
                        labels,
                        (dialog, index) -> {
                            if (index == 0) activity.pickConfig();
                            else showModule(activity, modules.get(index - 1));
                        })
                .setNegativeButton("返回", null)
                .show();
    }

    private static void showModule(MainActivity activity, Module module) {
        List<String> keys = new ArrayList<>();
        for (Iterator<String> it = module.inputs.keys(); it.hasNext(); ) keys.add(it.next());
        String[] labels = new String[keys.size() + 1];
        for (int i = 0; i < keys.size(); i++) labels[i] = module.inputs.optString(keys.get(i));
        labels[keys.size()] = "移除模块";
        new AppDialog.Builder(activity)
                .setTitle(module.title)
                .setItems(
                        labels,
                        (dialog, index) -> {
                            if (index < keys.size()) editValue(activity, module, keys.get(index));
                            else
                                new AppDialog.Builder(activity)
                                        .setTitle("移除「" + module.title + "」？")
                                        .setPositiveButton(
                                                "移除",
                                                (ignored, which) -> {
                                                    if (remove(activity, module))
                                                        activity.refresh();
                                                    else activity.toast("移除失败");
                                                })
                                        .setNegativeButton("取消", null)
                                        .show();
                        })
                .setNegativeButton("返回", (dialog, index) -> showSettings(activity))
                .show();
    }

    private static void editValue(MainActivity activity, Module module, String key) {
        String label = module.inputs.optString(key);
        AddressInput input =
                new AddressInput(activity, label, settings(activity, module).optString(key));
        new AppDialog.Builder(activity)
                .setTitle(label)
                .setView(input)
                .setPositiveButton(
                        "保存",
                        (dialog, index) -> {
                            if (setValue(activity, module, key, input.value())) {
                                activity.toast("已保存");
                                activity.refresh();
                            } else activity.toast("配置保存失败，输入最多 256 个字符");
                        })
                .setNegativeButton("取消", null)
                .show();
    }
}
