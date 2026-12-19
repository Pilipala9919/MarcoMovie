// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

package com.pilipala.marcomovie;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.pilipala.source.RemoteNoticePolicy;
import com.pilipala.source.RemoteNoticePolicy.Evaluation;
import com.pilipala.source.RemoteNoticePolicy.Notice;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Fetches, caches, and enforces MarcoMovie Android Mobile/Tablet remote notices, force-upgrade
 * gates, and dismissible announcements backed by {@link RemoteNoticePolicy}.
 */
final class RemoteNoticeManager {
    private static final String PLATFORM_ID = "android-mobile";
    private static final String PREFS_FILE = "marco_remote_notice";
    private static final String KEY_CACHED_BLOCKING = "cached_blocking_v1";
    private static final String KEY_DISMISSED_IDS = "dismissed_ids_v1";
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 8000;
    private static final int MAX_REDIRECTS = 3;

    private static volatile RemoteNoticeManager instance;

    private final Context appContext;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private WeakReference<MainActivity> hostRef = new WeakReference<>(null);
    private AppDialog activeDialog;
    private Notice activeDialogNotice;
    private TextView activeStatusView;

    private Notice activeBlockingNotice;
    private Notice pendingDismissibleNotice;
    private boolean allowingUpdateScreen;
    private boolean fetchInFlight;
    private long lastSuccessfulFetchElapsedMs;
    private boolean initialFetchStarted;

    private RemoteNoticeManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE);
    }

    static RemoteNoticeManager get(Context context) {
        if (instance == null) {
            synchronized (RemoteNoticeManager.class) {
                if (instance == null) {
                    instance = new RemoteNoticeManager(context);
                }
            }
        }
        return instance;
    }

    void onActivityForeground(MainActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        hostRef = new WeakReference<>(activity);
        if (activity.updateScreen == null) {
            allowingUpdateScreen = false;
        }
        restoreCachedBlockingIfNeeded(activity);
        enforceBlockingIfNeeded(activity);
        boolean shouldFetch =
                !initialFetchStarted
                        || lastSuccessfulFetchElapsedMs == 0L
                        || (SystemClock.elapsedRealtime() - lastSuccessfulFetchElapsedMs)
                                >= RemoteNoticePolicy.FOREGROUND_RECHECK_INTERVAL_MS;
        if (shouldFetch) {
            initialFetchStarted = true;
            refreshAsync(false);
        }
    }

    void onActivityDestroyed(MainActivity activity) {
        if (activity == null) return;
        MainActivity current = hostRef.get();
        if (current == activity) {
            dismissActiveDialogQuietly();
            hostRef = new WeakReference<>(null);
        }
    }

    boolean isBlockingActive() {
        return activeBlockingNotice != null;
    }

    boolean handleBackPressed(MainActivity activity) {
        if (activeBlockingNotice == null) return false;
        if (allowingUpdateScreen && activity != null && activity.updateScreen != null) {
            allowingUpdateScreen = false;
            activity.updateScreen = null;
            MainActivity.Screen prev = null;
            while (!activity.back.isEmpty()) {
                MainActivity.Screen candidate = activity.back.pop();
                if (candidate != null && !candidate.player) {
                    prev = candidate;
                    break;
                }
            }
            if (prev == null) {
                prev = new MainActivity.Screen(activity::home);
            }
            activity.current = prev;
            activity.renderReturn(prev);
            activity.restore(prev);
            enforceBlockingIfNeeded(activity);
            return true;
        }
        if (activity != null) {
            enforceBlockingIfNeeded(activity);
        }
        return true;
    }

    void enforceBlockingIfNeeded(MainActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (activeBlockingNotice == null) return;
        if (allowingUpdateScreen && activity.updateScreen != null) return;
        allowingUpdateScreen = false;
        activity.releasePlayer();
        if (activity.inlinePlayer != null && !activity.inlinePlayer.isClosed()) {
            activity.inlinePlayer.closeAndNotify();
        }
        MobileFloatingMiniPlayer.closeIfActive(activity, false);
        showNoticeDialog(activity, activeBlockingNotice);
    }

    private void restoreCachedBlockingIfNeeded(MainActivity activity) {
        String raw = prefs.getString(KEY_CACHED_BLOCKING, "");
        if (raw == null || raw.trim().isEmpty()) return;
        String ver = safeInstalledVersion(activity);
        int code = safeInstalledBuild(activity);
        Notice resolved =
                RemoteNoticePolicy.resolveCachedBlocking(
                        raw, PLATFORM_ID, ver, code, System.currentTimeMillis());
        if (resolved == null) {
            prefs.edit().remove(KEY_CACHED_BLOCKING).apply();
            if (activeBlockingNotice != null) {
                activeBlockingNotice = null;
                dismissActiveDialogQuietly();
            }
        } else {
            activeBlockingNotice = resolved;
        }
    }

    void refreshAsync(final boolean manualRetry) {
        if (fetchInFlight) return;
        fetchInFlight = true;
        if (manualRetry) {
            updateInlineStatus("正在连接服务器重新检查状态…", false);
        }
        final MainActivity host = hostRef.get();
        final String version = safeInstalledVersion(host != null ? host : appContext);
        final int build = safeInstalledBuild(host != null ? host : appContext);
        final Set<String> dismissedIds =
                RemoteNoticePolicy.decodeDismissedIds(prefs.getString(KEY_DISMISSED_IDS, ""));

        executor.execute(
                () -> {
                    Evaluation evaluation = null;
                    String errorText = null;
                    String[] urls = RemoteNoticePolicy.manifestUrls();
                    for (int i = 0; i < urls.length; i++) {
                        try {
                            String payload = fetchHttpsText(urls[i]);
                            evaluation =
                                    RemoteNoticePolicy.evaluateManifest(
                                            payload,
                                            PLATFORM_ID,
                                            version,
                                            build,
                                            dismissedIds,
                                            System.currentTimeMillis());
                            break;
                        } catch (Exception e) {
                            errorText = e.getMessage();
                        }
                    }
                    final Evaluation finalEval = evaluation;
                    final String finalErr = errorText;
                    mainHandler.post(
                            () -> {
                                fetchInFlight = false;
                                applyFetchResult(finalEval, finalErr, version, build, manualRetry);
                            });
                });
    }

    private void applyFetchResult(
            Evaluation eval, String errorText, String version, int build, boolean manualRetry) {
        MainActivity activity = hostRef.get();
        if (eval == null) {
            if (manualRetry) {
                updateInlineStatus(
                        errorText != null && errorText.length() > 0
                                ? "检查失败，请确认网络畅通后重试"
                                : "暂时无法连接服务器，请检查网络后重试",
                        true);
            }
            if (activity != null && activeBlockingNotice != null) {
                enforceBlockingIfNeeded(activity);
            }
            return;
        }

        lastSuccessfulFetchElapsedMs = SystemClock.elapsedRealtime();

        if (eval.blockingNotice != null) {
            activeBlockingNotice = eval.blockingNotice;
            pendingDismissibleNotice = null;
            if (eval.blockingNotice.cacheOffline) {
                String encoded =
                        RemoteNoticePolicy.encodeCachedBlocking(
                                eval.blockingNotice, version, build, System.currentTimeMillis());
                prefs.edit().putString(KEY_CACHED_BLOCKING, encoded).apply();
            } else {
                prefs.edit().remove(KEY_CACHED_BLOCKING).apply();
            }
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                if (!(allowingUpdateScreen && activity.updateScreen != null)) {
                    enforceBlockingIfNeeded(activity);
                    if (manualRetry) {
                        updateInlineStatus("当前版本仍受限，请按上方提示完成操作。", true);
                    }
                }
            }
            return;
        }

        boolean wasBlocking = activeBlockingNotice != null;
        activeBlockingNotice = null;
        allowingUpdateScreen = false;
        prefs.edit().remove(KEY_CACHED_BLOCKING).apply();
        if (wasBlocking) {
            dismissActiveDialogQuietly();
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                activity.toast("限制已解除，可继续正常使用");
            }
        }

        if (eval.dismissibleNotice != null) {
            pendingDismissibleNotice = eval.dismissibleNotice;
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                if (activity.activeOnboarding == null
                        && (activeDialog == null || !activeDialog.isShowing())) {
                    showNoticeDialog(activity, eval.dismissibleNotice);
                }
            }
        }
    }

    private void showNoticeDialog(final MainActivity a, final Notice notice) {
        if (a == null || a.isFinishing() || a.isDestroyed() || notice == null) return;
        if (activeDialog != null
                && activeDialog.isShowing()
                && activeDialogNotice != null
                && activeDialogNotice.sameVisualContent(notice)) {
            return;
        }
        dismissActiveDialogQuietly();

        LinearLayout content = buildDialogBody(a, notice);
        AppDialog.Builder builder =
                new AppDialog.Builder(a).setTitle(notice.effectiveTitle()).setView(content);

        final boolean hasPrimary = !RemoteNoticePolicy.ACTION_NONE.equals(notice.primaryActionType);
        final String primaryLabel;
        if (notice.primaryActionLabel.length() > 0) {
            primaryLabel = notice.primaryActionLabel;
        } else if (RemoteNoticePolicy.ACTION_UPDATE.equals(notice.primaryActionType)) {
            primaryLabel = "立即更新";
        } else if (RemoteNoticePolicy.ACTION_URL.equals(notice.primaryActionType)) {
            primaryLabel = "打开链接";
        } else {
            primaryLabel = "";
        }

        final boolean hasSecondary =
                notice.secondaryActionLabel.length() > 0 && notice.secondaryActionUrl.length() > 0;

        if (notice.blocking) {
            if (hasPrimary && primaryLabel.length() > 0) {
                builder.setPositiveButton(primaryLabel, null);
            } else if (notice.allowRetryCheck) {
                builder.setPositiveButton("重新检查", null);
            }
            if (hasSecondary) {
                builder.setNeutralButton(notice.secondaryActionLabel, null);
            }
            if (hasPrimary && primaryLabel.length() > 0 && notice.allowRetryCheck) {
                builder.setNegativeButton("重新检查", null);
            } else if (!hasSecondary) {
                builder.setNegativeButton("退出应用", null);
            }
        } else {
            if (hasPrimary && primaryLabel.length() > 0) {
                builder.setPositiveButton(primaryLabel, null);
                builder.setNegativeButton(notice.dismissLabel, (d, w) -> markDismissed(notice.id));
            } else {
                builder.setPositiveButton(notice.dismissLabel, (d, w) -> markDismissed(notice.id));
            }
            if (hasSecondary) {
                builder.setNeutralButton(notice.secondaryActionLabel, null);
            }
        }

        final AppDialog dialog = builder.create();
        dialog.setCancelable(!notice.blocking);
        dialog.setCanceledOnTouchOutside(!notice.blocking);
        if (notice.blocking) {
            dialog.setOnKeyListener(
                    (d, keyCode, event) ->
                            keyCode == KeyEvent.KEYCODE_BACK
                                    || keyCode == KeyEvent.KEYCODE_ESCAPE
                                    || keyCode == KeyEvent.KEYCODE_MENU);
        }
        dialog.setOnDismissListener(
                d -> {
                    if (activeDialog == dialog) {
                        activeDialog = null;
                        activeDialogNotice = null;
                        activeStatusView = null;
                    }
                    if (!notice.blocking) {
                        markDismissed(notice.id);
                        if (pendingDismissibleNotice != null
                                && notice.id.equals(pendingDismissibleNotice.id)) {
                            pendingDismissibleNotice = null;
                        }
                    } else if (activeBlockingNotice != null && !allowingUpdateScreen) {
                        mainHandler.post(
                                () -> {
                                    MainActivity host = hostRef.get();
                                    if (host != null
                                            && !host.isFinishing()
                                            && !host.isDestroyed()) {
                                        enforceBlockingIfNeeded(host);
                                    }
                                });
                    }
                });

        activeDialog = dialog;
        activeDialogNotice = notice;
        dialog.show();

        Button posBtn = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        Button neuBtn = dialog.getButton(DialogInterface.BUTTON_NEUTRAL);
        Button negBtn = dialog.getButton(DialogInterface.BUTTON_NEGATIVE);

        if (notice.blocking) {
            if (posBtn != null) {
                if (hasPrimary && primaryLabel.length() > 0) {
                    posBtn.setOnClickListener(v -> triggerPrimaryAction(a, notice));
                } else if (notice.allowRetryCheck) {
                    posBtn.setOnClickListener(v -> refreshAsync(true));
                }
            }
            if (neuBtn != null && hasSecondary) {
                neuBtn.setOnClickListener(v -> openUrlOrCopy(a, notice.secondaryActionUrl));
            }
            if (negBtn != null) {
                if (hasPrimary && primaryLabel.length() > 0 && notice.allowRetryCheck) {
                    negBtn.setOnClickListener(v -> refreshAsync(true));
                } else if (!hasSecondary) {
                    negBtn.setOnClickListener(v -> a.finishAffinity());
                }
            }
        } else {
            if (posBtn != null && hasPrimary && primaryLabel.length() > 0) {
                posBtn.setOnClickListener(
                        v -> {
                            markDismissed(notice.id);
                            dialog.dismiss();
                            triggerPrimaryAction(a, notice);
                        });
            }
            if (neuBtn != null && hasSecondary) {
                neuBtn.setOnClickListener(v -> openUrlOrCopy(a, notice.secondaryActionUrl));
            }
        }
    }

    private LinearLayout buildDialogBody(MainActivity a, Notice notice) {
        final MobileTheme.Palette palette = a.isTvDevice() ? null : MobileTheme.of(a);
        final boolean darkSurface = palette == null || palette.isDark;

        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(a.dp(2), a.dp(4), a.dp(2), a.dp(4));

        if (notice.blocking) {
            TextView badge = new TextView(a);
            badge.setText("force_upgrade".equalsIgnoreCase(notice.kind) ? "强制版本更新" : "重要系统通知");
            badge.setTextColor(darkSurface ? 0xffffd4cc : 0xffb91c1c);
            badge.setTextSize(12);
            badge.setTypeface(null, Typeface.BOLD);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(darkSurface ? 0x44d94b3d : 0x1fdc2626);
            bg.setCornerRadius(a.dp(999));
            badge.setBackground(bg);
            badge.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(-2, -2);
            badgeLp.bottomMargin = a.dp(10);
            root.addView(badge, badgeLp);
        }

        if (notice.message.length() > 0) {
            TextView msgView = new TextView(a);
            msgView.setText(notice.message);
            msgView.setTextColor(palette != null ? palette.textPrimary : Color.WHITE);
            msgView.setTextSize(15);
            msgView.setLineSpacing(a.dp(4), 1.0f);
            LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(-1, -2);
            msgLp.bottomMargin = a.dp(10);
            root.addView(msgView, msgLp);
        }

        TextView statusView = new TextView(a);
        statusView.setTextSize(13);
        statusView.setTextColor(darkSurface ? 0xff9bd1ff : 0xff1d4ed8);
        statusView.setVisibility(View.GONE);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-1, -2);
        stLp.topMargin = a.dp(4);
        root.addView(statusView, stLp);
        activeStatusView = statusView;

        return root;
    }

    private void triggerPrimaryAction(MainActivity a, Notice notice) {
        if (RemoteNoticePolicy.ACTION_UPDATE.equals(notice.primaryActionType)) {
            if (notice.blocking) {
                allowingUpdateScreen = true;
                dismissActiveDialogQuietly();
            }
            UpdateManager.get(a).check(true);
            a.open(new MainActivity.Screen(() -> new UpdateScreen(a).show()), true);
            return;
        }
        String url = notice.effectivePrimaryUrl();
        if (url.length() > 0) {
            openUrlOrCopy(a, url);
        }
    }

    private void openUrlOrCopy(MainActivity a, String rawUrl) {
        String safe = RemoteNoticePolicy.sanitizeActionUrl(rawUrl);
        if (safe.length() == 0) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(intent);
        } catch (Exception ignored) {
            try {
                ClipboardManager cm =
                        (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("MarcoMovie", safe));
                }
            } catch (Exception ignoredClip) {
                // ignore
            }
            updateInlineStatus("无法直接打开浏览器，已复制链接：" + safe, true);
        }
    }

    private void updateInlineStatus(final String text, final boolean isWarning) {
        mainHandler.post(
                () -> {
                    if (activeStatusView != null) {
                        MainActivity host = hostRef.get();
                        boolean darkSurface =
                                host == null || host.isTvDevice() || MobileTheme.of(host).isDark;
                        int color =
                                isWarning
                                        ? (darkSurface ? 0xffffcf87 : 0xffb45309)
                                        : (darkSurface ? 0xff9bd1ff : 0xff1d4ed8);
                        activeStatusView.setText(text);
                        activeStatusView.setTextColor(color);
                        activeStatusView.setVisibility(View.VISIBLE);
                    }
                });
    }

    private void markDismissed(String id) {
        Set<String> existing =
                RemoteNoticePolicy.decodeDismissedIds(prefs.getString(KEY_DISMISSED_IDS, ""));
        String updated = RemoteNoticePolicy.encodeDismissedIds(existing, id);
        prefs.edit().putString(KEY_DISMISSED_IDS, updated).apply();
    }

    private void dismissActiveDialogQuietly() {
        AppDialog dlg = activeDialog;
        activeDialog = null;
        activeDialogNotice = null;
        activeStatusView = null;
        if (dlg != null && dlg.isShowing()) {
            try {
                dlg.dismiss();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    private static String safeInstalledVersion(Context c) {
        String v = UpdateManager.installedVersion(c);
        return v == null ? "" : v.trim();
    }

    private static int safeInstalledBuild(Context c) {
        int code = UpdateManager.installedCode(c);
        return (code == Integer.MAX_VALUE || code < 0) ? 0 : code;
    }

    private static String fetchHttpsText(String rawUrl) throws IOException {
        String current = RemoteNoticePolicy.sanitizeActionUrl(rawUrl);
        if (current.length() == 0) {
            throw new IOException("unsafe notice URL");
        }
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("User-Agent", "MarcoMovie-RemoteNotice");
            try {
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        throw new IOException("empty redirect");
                    }
                    String next = new URL(new URL(current), location).toString();
                    String safeNext = RemoteNoticePolicy.sanitizeActionUrl(next);
                    if (safeNext.length() == 0) {
                        throw new IOException("unsafe redirect target");
                    }
                    current = safeNext;
                    continue;
                }
                if (code != 200) {
                    throw new IOException("HTTP " + code);
                }
                InputStream in = conn.getInputStream();
                try {
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    int total = 0;
                    int read;
                    while ((read = in.read(chunk)) != -1) {
                        total += read;
                        if (total > RemoteNoticePolicy.MAX_MANIFEST_BYTES) {
                            throw new IOException("manifest too large");
                        }
                        buf.write(chunk, 0, read);
                    }
                    return new String(buf.toByteArray(), Charset.forName("UTF-8"));
                } finally {
                    in.close();
                }
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("too many redirects");
    }
}
