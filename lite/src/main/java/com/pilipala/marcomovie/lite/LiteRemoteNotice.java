// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

package com.pilipala.marcomovie.lite;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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

import javax.net.ssl.HttpsURLConnection;

/**
 * API 14+ remote blocking notice and announcement manager for MarcoMovie Lite. Uses {@link
 * NetworkTls} so legacy Android 4.0-4.4 devices establish modern TLS 1.2 connections reliably.
 */
final class LiteRemoteNotice {
    private static final String PLATFORM_ID = "android-lite";
    private static final String PREFS_FILE = "marco_lite_remote_notice";
    private static final String KEY_CACHED_BLOCKING = "cached_blocking_v1";
    private static final String KEY_DISMISSED_IDS = "dismissed_ids_v1";
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 8000;
    private static final int MAX_REDIRECTS = 3;

    private static volatile LiteRemoteNotice instance;

    private final Context appContext;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private WeakReference<LiteActivity> hostRef = new WeakReference<LiteActivity>(null);
    private AlertDialog activeDialog;
    private Notice activeDialogNotice;
    private TextView activeStatusView;

    private Notice activeBlockingNotice;
    private boolean fetchInFlight;
    private long lastSuccessfulFetchElapsedMs;
    private boolean initialFetchStarted;

    private LiteRemoteNotice(Context context) {
        this.appContext = context.getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE);
    }

    static LiteRemoteNotice get(Context context) {
        if (instance == null) {
            synchronized (LiteRemoteNotice.class) {
                if (instance == null) {
                    instance = new LiteRemoteNotice(context);
                }
            }
        }
        return instance;
    }

    void onActivityForeground(LiteActivity activity) {
        if (activity == null || activity.isFinishing()) return;
        hostRef = new WeakReference<LiteActivity>(activity);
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

    void onActivityDestroyed(LiteActivity activity) {
        if (activity == null) return;
        LiteActivity current = hostRef.get();
        if (current == activity) {
            dismissActiveDialogQuietly();
            hostRef = new WeakReference<LiteActivity>(null);
        }
    }

    boolean handleBackPressed(LiteActivity activity) {
        if (activeBlockingNotice == null) return false;
        if (activity != null) {
            enforceBlockingIfNeeded(activity);
        }
        return true;
    }

    void enforceBlockingIfNeeded(LiteActivity activity) {
        if (activity == null || activity.isFinishing() || activeBlockingNotice == null) return;
        if (activity.inPlayback) {
            activity.release();
        }
        showNoticeDialog(activity, activeBlockingNotice);
    }

    private void restoreCachedBlockingIfNeeded(LiteActivity activity) {
        String raw = prefs.getString(KEY_CACHED_BLOCKING, "");
        if (raw == null || raw.trim().length() == 0) return;
        String ver = installedVersion(activity);
        int code = installedBuild(activity);
        Notice resolved =
                RemoteNoticePolicy.resolveCachedBlocking(
                        raw, PLATFORM_ID, ver, code, System.currentTimeMillis());
        if (resolved == null) {
            prefs.edit().remove(KEY_CACHED_BLOCKING).commit();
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
            updateInlineStatus("正在连接服务器重新检查状态…");
        }
        final LiteActivity host = hostRef.get();
        final Context ctx = host != null ? host : appContext;
        final String version = installedVersion(ctx);
        final int build = installedBuild(ctx);
        final Set<String> dismissedIds =
                RemoteNoticePolicy.decodeDismissedIds(prefs.getString(KEY_DISMISSED_IDS, ""));

        executor.execute(
                new Runnable() {
                    public void run() {
                        Evaluation evaluation = null;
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
                            } catch (Throwable ignored) {
                                // try fallback URL
                            }
                        }
                        final Evaluation finalEval = evaluation;
                        mainHandler.post(
                                new Runnable() {
                                    public void run() {
                                        fetchInFlight = false;
                                        applyFetchResult(finalEval, version, build, manualRetry);
                                    }
                                });
                    }
                });
    }

    private void applyFetchResult(Evaluation eval, String version, int build, boolean manualRetry) {
        LiteActivity activity = hostRef.get();
        if (eval == null) {
            if (manualRetry) {
                updateInlineStatus("暂时无法连接服务器，请检查网络后重试");
            }
            if (activity != null && activeBlockingNotice != null) {
                enforceBlockingIfNeeded(activity);
            }
            return;
        }

        lastSuccessfulFetchElapsedMs = SystemClock.elapsedRealtime();

        if (eval.blockingNotice != null) {
            activeBlockingNotice = eval.blockingNotice;
            if (eval.blockingNotice.cacheOffline) {
                String encoded =
                        RemoteNoticePolicy.encodeCachedBlocking(
                                eval.blockingNotice, version, build, System.currentTimeMillis());
                prefs.edit().putString(KEY_CACHED_BLOCKING, encoded).commit();
            } else {
                prefs.edit().remove(KEY_CACHED_BLOCKING).commit();
            }
            if (activity != null && !activity.isFinishing()) {
                enforceBlockingIfNeeded(activity);
                if (manualRetry) {
                    updateInlineStatus("当前版本仍受限，请按提示更新后再试。");
                }
            }
            return;
        }

        boolean wasBlocking = activeBlockingNotice != null;
        activeBlockingNotice = null;
        prefs.edit().remove(KEY_CACHED_BLOCKING).commit();
        if (wasBlocking) {
            dismissActiveDialogQuietly();
            if (activity != null && activity.status != null) {
                activity.status.setText("限制已解除，可继续正常使用。");
            }
        }

        boolean firstLaunchShowing =
                activity != null
                        && activity.activeOfficialNoticeDialog != null
                        && activity.activeOfficialNoticeDialog.isShowing();
        if (eval.dismissibleNotice != null
                && activity != null
                && !activity.isFinishing()
                && !firstLaunchShowing
                && (activeDialog == null || !activeDialog.isShowing())) {
            showNoticeDialog(activity, eval.dismissibleNotice);
        }
    }

    private void showNoticeDialog(final LiteActivity a, final Notice notice) {
        if (a == null || a.isFinishing() || notice == null) return;
        if (activeDialog != null
                && activeDialog.isShowing()
                && activeDialogNotice != null
                && activeDialogNotice.sameVisualContent(notice)) {
            return;
        }
        dismissActiveDialogQuietly();

        ScrollView scroll = new ScrollView(a);
        LinearLayout content = new LinearLayout(a);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(a.dp(18), a.dp(14), a.dp(18), a.dp(10));

        if (notice.message.length() > 0) {
            TextView msgView = new TextView(a);
            msgView.setText(notice.message);
            msgView.setTextSize(15);
            content.addView(msgView, new LinearLayout.LayoutParams(-1, -2));
        }

        final String actionUrl =
                notice.primaryActionUrl.length() > 0
                        ? notice.primaryActionUrl
                        : (notice.secondaryActionUrl.length() > 0
                                ? notice.secondaryActionUrl
                                : (RemoteNoticePolicy.ACTION_UPDATE.equals(notice.primaryActionType)
                                        ? RemoteNoticePolicy.DEFAULT_OFFICIAL_URL
                                        : ""));
        if (actionUrl.length() > 0) {
            Bitmap qrBitmap = a.renderQrBitmap(actionUrl, 280);
            if (qrBitmap != null) {
                LinearLayout qrBox = new LinearLayout(a);
                qrBox.setBackgroundColor(0xffffffff);
                qrBox.setPadding(a.dp(8), a.dp(8), a.dp(8), a.dp(8));
                ImageView qrView = new ImageView(a);
                qrView.setImageBitmap(qrBitmap);
                qrBox.addView(qrView, new LinearLayout.LayoutParams(a.dp(168), a.dp(168)));
                LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(-2, -2);
                qrLp.setMargins(0, a.dp(12), 0, a.dp(8));
                content.addView(qrBox, qrLp);
            }
            TextView urlView = new TextView(a);
            urlView.setText(actionUrl);
            urlView.setTextSize(13);
            urlView.setGravity(Gravity.CENTER);
            content.addView(urlView, new LinearLayout.LayoutParams(-1, -2));
        }

        TextView statusView = new TextView(a);
        statusView.setTextSize(13);
        statusView.setVisibility(View.GONE);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(-1, -2);
        stLp.topMargin = a.dp(8);
        content.addView(statusView, stLp);
        activeStatusView = statusView;

        scroll.addView(content);

        AlertDialog.Builder builder =
                new AlertDialog.Builder(a).setTitle(notice.effectiveTitle()).setView(scroll);

        final boolean hasAction =
                !RemoteNoticePolicy.ACTION_NONE.equals(notice.primaryActionType)
                        && actionUrl.length() > 0;
        final String primaryLabel =
                notice.primaryActionLabel.length() > 0
                        ? notice.primaryActionLabel
                        : (RemoteNoticePolicy.ACTION_UPDATE.equals(notice.primaryActionType)
                                ? "前往下载新版"
                                : "打开链接");

        if (notice.blocking) {
            if (hasAction) {
                builder.setPositiveButton(primaryLabel, null);
            } else if (notice.allowRetryCheck) {
                builder.setPositiveButton("重新检查", null);
            }
            if (hasAction && notice.allowRetryCheck) {
                builder.setNeutralButton("重新检查", null);
            }
            builder.setNegativeButton("退出应用", null);
        } else {
            if (hasAction) {
                builder.setPositiveButton(primaryLabel, null);
                builder.setNegativeButton(
                        notice.dismissLabel,
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                markDismissed(notice.id);
                            }
                        });
            } else {
                builder.setPositiveButton(
                        notice.dismissLabel,
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                markDismissed(notice.id);
                            }
                        });
            }
        }

        final AlertDialog dialog = builder.create();
        dialog.setCancelable(!notice.blocking);
        dialog.setCanceledOnTouchOutside(!notice.blocking);
        if (notice.blocking) {
            dialog.setOnKeyListener(
                    new DialogInterface.OnKeyListener() {
                        public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                            return keyCode == KeyEvent.KEYCODE_BACK
                                    || keyCode == KeyEvent.KEYCODE_ESCAPE
                                    || keyCode == KeyEvent.KEYCODE_MENU;
                        }
                    });
        }
        dialog.setOnDismissListener(
                new DialogInterface.OnDismissListener() {
                    public void onDismiss(DialogInterface d) {
                        if (activeDialog == dialog) {
                            activeDialog = null;
                            activeDialogNotice = null;
                            activeStatusView = null;
                        }
                        if (!notice.blocking) {
                            markDismissed(notice.id);
                        } else if (activeBlockingNotice != null) {
                            mainHandler.post(
                                    new Runnable() {
                                        public void run() {
                                            LiteActivity host = hostRef.get();
                                            if (host != null && !host.isFinishing()) {
                                                enforceBlockingIfNeeded(host);
                                            }
                                        }
                                    });
                        }
                    }
                });

        activeDialog = dialog;
        activeDialogNotice = notice;
        try {
            dialog.show();
        } catch (Throwable ignored) {
            activeDialog = null;
            activeDialogNotice = null;
            activeStatusView = null;
            return;
        }

        Button posBtn = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        Button neuBtn = dialog.getButton(DialogInterface.BUTTON_NEUTRAL);
        Button negBtn = dialog.getButton(DialogInterface.BUTTON_NEGATIVE);

        if (notice.blocking) {
            if (posBtn != null) {
                posBtn.setOnClickListener(
                        new View.OnClickListener() {
                            public void onClick(View v) {
                                if (hasAction) {
                                    openExternalUrl(a, actionUrl);
                                } else if (notice.allowRetryCheck) {
                                    refreshAsync(true);
                                }
                            }
                        });
            }
            if (neuBtn != null && hasAction && notice.allowRetryCheck) {
                neuBtn.setOnClickListener(
                        new View.OnClickListener() {
                            public void onClick(View v) {
                                refreshAsync(true);
                            }
                        });
            }
            if (negBtn != null) {
                negBtn.setOnClickListener(
                        new View.OnClickListener() {
                            public void onClick(View v) {
                                a.finish();
                            }
                        });
            }
        } else if (posBtn != null && hasAction) {
            posBtn.setOnClickListener(
                    new View.OnClickListener() {
                        public void onClick(View v) {
                            markDismissed(notice.id);
                            dialog.dismiss();
                            openExternalUrl(a, actionUrl);
                        }
                    });
        }
    }

    private void openExternalUrl(LiteActivity a, String rawUrl) {
        String safe = RemoteNoticePolicy.sanitizeActionUrl(rawUrl);
        if (safe.length() == 0) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(intent);
        } catch (Throwable ignored) {
            updateInlineStatus("未检测到可用浏览器，请手机扫码或手动访问：" + safe);
        }
    }

    private void updateInlineStatus(final String text) {
        mainHandler.post(
                new Runnable() {
                    public void run() {
                        if (activeStatusView != null) {
                            activeStatusView.setText(text);
                            activeStatusView.setVisibility(View.VISIBLE);
                        }
                    }
                });
    }

    private void markDismissed(String id) {
        Set<String> existing =
                RemoteNoticePolicy.decodeDismissedIds(prefs.getString(KEY_DISMISSED_IDS, ""));
        String updated = RemoteNoticePolicy.encodeDismissedIds(existing, id);
        prefs.edit().putString(KEY_DISMISSED_IDS, updated).commit();
    }

    private void dismissActiveDialogQuietly() {
        AlertDialog dlg = activeDialog;
        activeDialog = null;
        activeDialogNotice = null;
        activeStatusView = null;
        if (dlg != null && dlg.isShowing()) {
            try {
                dlg.dismiss();
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private static String installedVersion(Context c) {
        try {
            PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            if (info != null && info.versionName != null) {
                return info.versionName.trim();
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return "";
    }

    private static int installedBuild(Context c) {
        try {
            PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            if (info != null && info.versionCode > 0) {
                return info.versionCode;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return 0;
    }

    private static String fetchHttpsText(String rawUrl) throws IOException {
        String current = RemoteNoticePolicy.sanitizeActionUrl(rawUrl);
        if (current.length() == 0) {
            throw new IOException("unsafe notice URL");
        }
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            if (conn instanceof HttpsURLConnection) {
                NetworkTls.configure((HttpsURLConnection) conn);
            }
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("User-Agent", "MarcoMovieLite-RemoteNotice");
            try {
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().length() == 0) {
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
