package com.pilipala.marcomovie;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Phone and tablet offline download UI (Day/Night {@link MobileTheme} + {@link MobileIcons} +
 * {@link MobileBottomSheet} + {@link MobileMotion}): - Live offline download list under {@code 我的 →
 * 下载管理} - Batch episode download sheet opened from {@link MobileDetailScreen} with dynamic header
 * reset (hidden when 0 episodes selected) and destructive deletion confirmation.
 */
final class MobileDownloads {
    private static final java.util.WeakHashMap<View, MobileDownloads> ACTIVE_VIEWS =
            new java.util.WeakHashMap<>();
    private static final long ACTIVE_TICK_INTERVAL_MS = 650L;

    private final MainActivity a;
    private final DownloadManager manager;
    private final LinearLayout holder;
    private final Map<String, Row> rows = new HashMap<>();
    private String signature = "";
    private final HashSet<String> expanded = new HashSet<>();
    private final Set<String> selectedIds = new LinkedHashSet<>();
    private boolean batchMode;
    private Map<String, WatchHistory.Entry> bookmarks = new HashMap<>();
    private long historyRevision;
    private TextView toolbarSummaryView;
    private boolean tickScheduled;
    private final java.util.concurrent.atomic.AtomicBoolean uiPushPending =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final Runnable tickTask = this::tick;
    private final Runnable coalescedUiRefreshTask =
            new Runnable() {
                @Override
                public void run() {
                    uiPushPending.set(false);
                    if (isLiveHost()) {
                        update();
                        syncHeartbeatSchedule();
                    }
                }
            };
    private final Runnable managerUiListener =
            new Runnable() {
                @Override
                public void run() {
                    if (a == null || a.isFinishing()) return;
                    if (uiPushPending.compareAndSet(false, true)) {
                        a.ui.post(coalescedUiRefreshTask);
                    }
                }
            };

    /** Pure-JVM summary of current batch selection over the live download snapshot. */
    static final class BatchSelectionStats {
        final int totalCount;
        final int selectedCount;
        final int selectedActive;
        final int selectedResumable;
        final int selectedDone;
        final int selectedFailed;
        final long selectedBytes;
        final long totalBytes;
        final boolean allSelected;

        BatchSelectionStats(
                int totalCount,
                int selectedCount,
                int selectedActive,
                int selectedResumable,
                int selectedDone,
                int selectedFailed,
                long selectedBytes,
                long totalBytes,
                boolean allSelected) {
            this.totalCount = totalCount;
            this.selectedCount = selectedCount;
            this.selectedActive = selectedActive;
            this.selectedResumable = selectedResumable;
            this.selectedDone = selectedDone;
            this.selectedFailed = selectedFailed;
            this.selectedBytes = selectedBytes;
            this.totalBytes = totalBytes;
            this.allSelected = allSelected;
        }
    }

    static long estimatedTaskBytes(DownloadManager.Task t) {
        if (t == null) return 0L;
        if (t.bytes > 0L) return t.bytes;
        if (t.state == DownloadManager.DONE && t.total > 0L) return t.total;
        return 0L;
    }

    static void pruneSelection(Set<String> selectedIds, List<DownloadManager.Task> tasks) {
        if (selectedIds == null || selectedIds.isEmpty()) return;
        if (tasks == null || tasks.isEmpty()) {
            selectedIds.clear();
            return;
        }
        Set<String> live = new HashSet<>();
        for (DownloadManager.Task t : tasks) {
            if (t != null && t.id != null && !t.id.isEmpty()) {
                live.add(t.id);
            }
        }
        selectedIds.retainAll(live);
    }

    static int countSelectedInGroup(Set<String> selectedIds, List<DownloadManager.Task> group) {
        if (selectedIds == null || selectedIds.isEmpty() || group == null || group.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (DownloadManager.Task t : group) {
            if (t != null && selectedIds.contains(t.id)) count++;
        }
        return count;
    }

    static void toggleGroupSelection(Set<String> selectedIds, List<DownloadManager.Task> group) {
        if (selectedIds == null || group == null || group.isEmpty()) return;
        int selected = countSelectedInGroup(selectedIds, group);
        if (selected == group.size()) {
            for (DownloadManager.Task t : group) {
                if (t != null) selectedIds.remove(t.id);
            }
        } else {
            for (DownloadManager.Task t : group) {
                if (t != null && t.id != null && !t.id.isEmpty()) selectedIds.add(t.id);
            }
        }
    }

    static void toggleSelectAllTasks(Set<String> selectedIds, List<DownloadManager.Task> tasks) {
        if (selectedIds == null || tasks == null || tasks.isEmpty()) return;
        pruneSelection(selectedIds, tasks);
        if (selectedIds.size() >= tasks.size()) {
            selectedIds.clear();
            return;
        }
        for (DownloadManager.Task t : tasks) {
            if (t != null && t.id != null && !t.id.isEmpty()) selectedIds.add(t.id);
        }
    }

    static int selectTasksByState(
            Set<String> selectedIds, List<DownloadManager.Task> tasks, int targetState) {
        if (selectedIds == null) return 0;
        selectedIds.clear();
        if (tasks == null || tasks.isEmpty()) return 0;
        int matched = 0;
        for (DownloadManager.Task t : tasks) {
            if (t != null && t.state == targetState && t.id != null && !t.id.isEmpty()) {
                selectedIds.add(t.id);
                matched++;
            }
        }
        return matched;
    }

    static BatchSelectionStats computeBatchStats(
            Set<String> selectedIds, List<DownloadManager.Task> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return new BatchSelectionStats(0, 0, 0, 0, 0, 0, 0L, 0L, false);
        }
        int sel = 0;
        int active = 0;
        int resumable = 0;
        int done = 0;
        int failed = 0;
        long selBytes = 0L;
        long totBytes = 0L;
        for (DownloadManager.Task t : tasks) {
            if (t == null) continue;
            long est = estimatedTaskBytes(t);
            totBytes += est;
            if (selectedIds != null && selectedIds.contains(t.id)) {
                sel++;
                selBytes += est;
                if (t.state == DownloadManager.RUNNING || t.state == DownloadManager.WAITING) {
                    active++;
                }
                if (t.state == DownloadManager.PAUSED || t.state == DownloadManager.FAILED) {
                    resumable++;
                }
                if (t.state == DownloadManager.DONE) done++;
                if (t.state == DownloadManager.FAILED) failed++;
            }
        }
        return new BatchSelectionStats(
                tasks.size(),
                sel,
                active,
                resumable,
                done,
                failed,
                selBytes,
                totBytes,
                sel > 0 && sel == tasks.size());
    }

    private static final class Row {
        TextView status;
        View fill;
        View rest;
    }

    private MobileDownloads(MainActivity activity, LinearLayout parent) {
        a = activity;
        manager = DownloadManager.get(activity);
        holder = activity.vertical();
        holder.setTag("mobile-downloads-live-holder");
        parent.addView(holder, new LinearLayout.LayoutParams(-1, -2));
        synchronized (ACTIVE_VIEWS) {
            ACTIVE_VIEWS.put(holder, this);
        }
        holder.addOnAttachStateChangeListener(
                new View.OnAttachStateChangeListener() {
                    @Override
                    public void onViewAttachedToWindow(View v) {
                        DownloadManager.addUiListener(managerUiListener);
                        onPageVisible();
                    }

                    @Override
                    public void onViewDetachedFromWindow(View v) {
                        DownloadManager.removeUiListener(managerUiListener);
                        stopHeartbeat();
                    }
                });
        if (UiCompat.isAttached(holder)) {
            DownloadManager.addUiListener(managerUiListener);
        }
    }

    /**
     * Immediately refreshes any mounted {@link MobileDownloads} view inside a warm Library tab
     * container and restarts its live transfer heartbeat when active transfers exist.
     */
    static boolean refreshIfAttached(View root) {
        if (root == null) return false;
        View hit = root.findViewWithTag("mobile-downloads-live-holder");
        if (hit == null) return false;
        MobileDownloads view;
        synchronized (ACTIVE_VIEWS) {
            view = ACTIVE_VIEWS.get(hit);
        }
        if (view == null) return false;
        view.onPageVisible();
        return true;
    }

    static boolean hasActiveTransfers(List<DownloadManager.Task> tasks) {
        if (tasks == null || tasks.isEmpty()) return false;
        for (DownloadManager.Task t : tasks) {
            if (t != null
                    && (t.state == DownloadManager.RUNNING || t.state == DownloadManager.WAITING)) {
                return true;
            }
        }
        return false;
    }

    private boolean isLiveHost() {
        return a != null
                && !a.isFinishing()
                && (android.os.Build.VERSION.SDK_INT < 17 || !a.isDestroyed())
                && UiCompat.isAttached(holder);
    }

    void onPageVisible() {
        if (a == null || a.isFinishing()) return;
        DownloadManager.addUiListener(managerUiListener);
        update();
        syncHeartbeatSchedule();
    }

    private void stopHeartbeat() {
        tickScheduled = false;
        uiPushPending.set(false);
        if (a != null && a.ui != null) {
            a.ui.removeCallbacks(tickTask);
            a.ui.removeCallbacks(coalescedUiRefreshTask);
        }
    }

    private void syncHeartbeatSchedule() {
        if (!isLiveHost()) {
            stopHeartbeat();
            return;
        }
        if (!hasActiveTransfers(manager.snapshot())) {
            // Zero idle wakeups / battery drain once all downloads are completed, paused, or
            // failed!
            tickScheduled = false;
            a.ui.removeCallbacks(tickTask);
            return;
        }
        if (!tickScheduled) {
            tickScheduled = true;
            a.ui.postDelayed(tickTask, ACTIVE_TICK_INTERVAL_MS);
        }
    }

    private static java.lang.ref.WeakReference<MobileBottomSheet.SheetHandle>
            activeDownloadSheetHandle;

    static void dismissActiveSheet(MainActivity a) {
        java.lang.ref.WeakReference<MobileBottomSheet.SheetHandle> ref = activeDownloadSheetHandle;
        activeDownloadSheetHandle = null;
        MobileBottomSheet.SheetHandle handle = ref != null ? ref.get() : null;
        if (handle != null && handle.dialog != null) {
            try {
                if (handle.dialog.isShowing()) handle.dialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        if (a != null) {
            MobileBottomSheet.dismissAllActive(a);
        }
    }

    /**
     * Opens the download manager inside an expandable bottom sheet that pulls up into a full-screen
     * page.
     */
    static void showSheet(final MainActivity a) {
        if (a == null || a.isFinishing()) return;
        dismissActiveSheet(null);
        LinearLayout content = a.vertical();
        content.setTag("my-downloads");
        content.setPadding(0, a.dp(4), 0, a.dp(12));
        render(a, content);
        activeDownloadSheetHandle =
                new java.lang.ref.WeakReference<>(
                        MobileBottomSheet.showExpandableHandle(
                                a, "下载管理", "管理已缓存与下载中的离线影片", null, null, content, true));
    }

    /** Renders the download list into the Library tab and keeps it refreshed while visible. */
    static void render(MainActivity a, LinearLayout parent) {
        MobileTheme.Palette p = MobileTheme.of(a);
        if (a.privateMode) {
            LinearLayout box = a.vertical();
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(a.dp(24), a.dp(52), a.dp(24), a.dp(48));
            FrameLayout badge =
                    MobileIcons.badge(a, MobileIcons.IC_PRIVACY, p.textSecondary, 50, 24);
            box.addView(badge, new LinearLayout.LayoutParams(a.dp(50), a.dp(50)));
            a.gap(box, 14);
            TextView head = a.text("隐私空间不保存离线缓存", 15.5f, p.textPrimary);
            head.setTypeface(null, Typeface.BOLD);
            head.setGravity(Gravity.CENTER);
            box.addView(head);
            a.gap(box, 6);
            TextView hint = a.text("切换回公开空间后即可查看或管理离线影片", 13f, p.textSecondary);
            hint.setGravity(Gravity.CENTER);
            box.addView(hint);
            parent.addView(box, new LinearLayout.LayoutParams(-1, -2));
            return;
        }
        MobileDownloads view = new MobileDownloads(a, parent);
        view.rebuild();
        view.syncHeartbeatSchedule();
    }

    private void tick() {
        tickScheduled = false;
        if (!isLiveHost()) {
            stopHeartbeat();
            return;
        }
        if (a.foreground || holder.hasWindowFocus()) {
            update();
        }
        syncHeartbeatSchedule();
    }

    private static String formatToolbarSummaryLabel(
            List<DownloadManager.Task> tasks, BatchSelectionStats stats, boolean batchMode) {
        int active = 0;
        int done = 0;
        for (DownloadManager.Task t : tasks) {
            if (t.state == DownloadManager.RUNNING || t.state == DownloadManager.WAITING) active++;
            if (t.state == DownloadManager.DONE) done++;
        }
        String label;
        if (batchMode) {
            label = "已选 " + stats.selectedCount + " / " + stats.totalCount + " 项";
            if (stats.selectedBytes > 0L) {
                label = label + " · 约 " + DownloadManager.size(stats.selectedBytes);
            }
        } else {
            label = "共 " + tasks.size() + " 项 · 进行中 " + active + " · 已完成 " + done;
            if (stats.totalBytes > 0L) {
                label = label + " · " + DownloadManager.size(stats.totalBytes);
            }
        }
        return label;
    }

    private void update() {
        List<DownloadManager.Task> tasks = manager.snapshot();
        if (historyRevision != WatchHistory.revision() || !signature(tasks).equals(signature)) {
            rebuild();
            return;
        }
        if (toolbarSummaryView != null) {
            BatchSelectionStats stats = computeBatchStats(selectedIds, tasks);
            String nextSummary = formatToolbarSummaryLabel(tasks, stats, batchMode);
            if (!nextSummary.contentEquals(toolbarSummaryView.getText())) {
                toolbarSummaryView.setText(nextSummary);
            }
        }
        for (DownloadManager.Task t : tasks) {
            Row row = rows.get(t.id);
            if (row != null
                    && (t.state == DownloadManager.RUNNING || t.state == DownloadManager.WAITING)) {
                bind(row, t);
            }
        }
    }

    private static String signature(List<DownloadManager.Task> tasks) {
        StringBuilder out = new StringBuilder();
        for (DownloadManager.Task t : tasks) {
            out.append(t.id)
                    .append(':')
                    .append(t.state)
                    .append(':')
                    .append(t.retrying ? 'R' : 'N')
                    .append(t.retryCount)
                    .append(';');
        }
        return out.toString();
    }

    private void rebuild() {
        MobileTheme.Palette p = MobileTheme.of(a);
        holder.removeAllViews();
        rows.clear();
        toolbarSummaryView = null;
        List<DownloadManager.Task> tasks = manager.snapshot();
        signature = signature(tasks);
        historyRevision = WatchHistory.revision();
        pruneSelection(selectedIds, tasks);
        if (tasks.isEmpty()) {
            batchMode = false;
            selectedIds.clear();
        }
        bookmarks =
                a.privateMode || tasks.isEmpty()
                        ? new HashMap<>()
                        : OfflineSeries.bookmarks(tasks, a.watchHistory());
        if (tasks.isEmpty()) {
            LinearLayout box = a.vertical();
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(a.dp(24), a.dp(52), a.dp(24), a.dp(36));

            FrameLayout badge = MobileIcons.badge(a, MobileIcons.IC_DOWNLOAD, p.accent, 50, 24);
            box.addView(badge, new LinearLayout.LayoutParams(a.dp(50), a.dp(50)));
            a.gap(box, 14);

            TextView head = a.text("暂无离线缓存影片", 15.5f, p.textPrimary);
            head.setTypeface(null, Typeface.BOLD);
            head.setGravity(Gravity.CENTER);
            box.addView(head);
            a.gap(box, 6);

            TextView hint = a.text("在影片详情页点击右上角下载按钮即可离线保存", 13f, p.textSecondary);
            hint.setGravity(Gravity.CENTER);
            box.addView(hint);
            a.gap(box, 18);

            TextView cta = a.text("去挑部影片离线缓存", 13.5f, p.accentOnFill);
            cta.setTypeface(null, Typeface.BOLD);
            cta.setGravity(Gravity.CENTER);
            cta.setPadding(a.dp(22), a.dp(10), a.dp(22), a.dp(10));
            cta.setBackground(MobileTheme.accentPillBg(a, 999));
            MobileMotion.bindPress(cta, 0.94f);
            cta.setOnClickListener(v -> MobileRootShell.openTab(a, MobileRootShell.TAB_HOME));
            box.addView(cta, new LinearLayout.LayoutParams(-2, -2));

            holder.addView(box, new LinearLayout.LayoutParams(-1, -2));
        } else {
            holder.addView(toolbar(tasks, p), new LinearLayout.LayoutParams(-1, -2));
            a.gap(holder, 10);
            for (List<DownloadManager.Task> group : OfflineSeries.unifiedSeriesGroups(tasks)) {
                if (group.size() == 1) {
                    addRow(item(group.get(0), p));
                    continue;
                }
                String key = OfflineSeries.mergedSeriesKey(group.get(0));
                addRow(seriesHeader(group, key, p));
                if (expanded.contains(key)) {
                    for (DownloadManager.Task task : group) addRow(item(task, p));
                }
            }
            TextView where = a.text("保存位置：" + manager.folderPath(), 11.5f, p.textTertiary);
            where.setPadding(a.dp(4), a.dp(8), a.dp(4), a.dp(12));
            holder.addView(where, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private void addRow(View view) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = a.dp(9);
        holder.addView(view, lp);
    }

    private FrameLayout buildSelectionCheckbox(
            boolean fullySelected, boolean partiallySelected, MobileTheme.Palette p) {
        FrameLayout box = new FrameLayout(a);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        if (fullySelected) {
            bg.setColor(p.accent);
        } else if (partiallySelected) {
            bg.setColor(MobileTheme.withAlpha(p.accent, p.isDark ? 0x38 : 0x22));
            bg.setStroke(a.dp(1.6f), p.accent);
        } else {
            bg.setColor(p.isDark ? 0x16FFFFFF : 0x0A000000);
            bg.setStroke(a.dp(1.5f), p.textTertiary);
        }
        box.setBackground(bg);
        if (fullySelected) {
            MobileIcons.IconView ic =
                    MobileIcons.create(a, MobileIcons.IC_CHECK, 12.5f, p.accentOnFill);
            ic.setStrokeWidthUnits(2.4f);
            box.addView(ic, new FrameLayout.LayoutParams(a.dp(12.5f), a.dp(12.5f), Gravity.CENTER));
        } else if (partiallySelected) {
            View dash = new View(a);
            dash.setBackground(a.bg(p.accent, 999));
            box.addView(dash, new FrameLayout.LayoutParams(a.dp(9), a.dp(2.2f), Gravity.CENTER));
        }
        return box;
    }

    private android.graphics.drawable.Drawable cardBackgroundForSelection(
            boolean selected, MobileTheme.Palette p) {
        if (!selected) return MobileTheme.cardBg(a, 16);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(
                p.isDark
                        ? MobileTheme.withAlpha(p.accent, 0x24)
                        : MobileTheme.withAlpha(p.accent, 0x12));
        bg.setCornerRadius(a.dp(16));
        bg.setStroke(a.dp(1.2f), MobileTheme.withAlpha(p.accent, p.isDark ? 0x99 : 0x77));
        return bg;
    }

    private View seriesHeader(List<DownloadManager.Task> group, String key, MobileTheme.Palette p) {
        DownloadManager.Task first = group.get(0);
        int selectedInGroup = batchMode ? countSelectedInGroup(selectedIds, group) : 0;
        boolean groupAllSelected = batchMode && selectedInGroup == group.size();
        boolean groupPartial = batchMode && selectedInGroup > 0 && selectedInGroup < group.size();
        int doneInGroup = 0;
        int activeInGroup = 0;
        int pausedOrFailedInGroup = 0;
        for (DownloadManager.Task gt : group) {
            if (gt.state == DownloadManager.DONE) doneInGroup++;
            else if (gt.state == DownloadManager.RUNNING || gt.state == DownloadManager.WAITING)
                activeInGroup++;
            else pausedOrFailedInGroup++;
        }

        LinearLayout row = a.row();
        row.setTag("download-series:" + key);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(a.dp(11), a.dp(12), a.dp(12), a.dp(12));
        row.setBackground(cardBackgroundForSelection(groupAllSelected, p));

        if (batchMode) {
            FrameLayout checkBox = buildSelectionCheckbox(groupAllSelected, groupPartial, p);
            checkBox.setTag("download-series-check:" + key);
            LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(a.dp(22), a.dp(22));
            cbLp.rightMargin = a.dp(10);
            row.addView(checkBox, cbLp);
        }

        LinearLayout info = a.vertical();
        TextView title = a.text(first.title, 14.5f, p.textPrimary);
        title.setTypeface(null, Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(title);
        String statusSummary;
        if (doneInGroup == group.size()) {
            statusSummary = "已缓存 " + group.size() + " 集 · 自动按序连播";
        } else {
            StringBuilder sb = new StringBuilder();
            sb.append("已缓存 ").append(doneInGroup).append('/').append(group.size()).append(" 集");
            if (activeInGroup > 0) sb.append(" · 下载中 ").append(activeInGroup).append(" 集");
            if (pausedOrFailedInGroup > 0)
                sb.append(" · 待续 ").append(pausedOrFailedInGroup).append(" 集");
            statusSummary = sb.toString();
        }
        String detailText =
                batchMode && selectedInGroup > 0
                        ? ("已选 "
                                + selectedInGroup
                                + " / "
                                + group.size()
                                + " 集"
                                + (first.line.isEmpty() ? "" : " · " + first.line))
                        : (statusSummary + (first.line.isEmpty() ? "" : " · " + first.line));
        TextView detail =
                a.text(
                        detailText,
                        12f,
                        (batchMode && selectedInGroup > 0) || activeInGroup > 0
                                ? p.accent
                                : p.textSecondary);
        detail.setSingleLine(true);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(detail);
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        TextView toggle = a.text(expanded.contains(key) ? "收起" : "选集", 13, p.accent);
        toggle.setPadding(a.dp(10), a.dp(6), a.dp(10), a.dp(6));
        if (batchMode) {
            toggle.setBackground(MobileTheme.pillBg(a, false, 999));
            toggle.setOnClickListener(
                    v -> {
                        if (!expanded.add(key)) expanded.remove(key);
                        rebuild();
                    });
        }
        row.addView(toggle);

        if (batchMode) {
            row.setOnClickListener(
                    v -> {
                        toggleGroupSelection(selectedIds, group);
                        rebuild();
                    });
        } else {
            row.setOnClickListener(
                    v -> {
                        if (!expanded.add(key)) expanded.remove(key);
                        rebuild();
                    });
            row.setOnLongClickListener(
                    v -> {
                        batchMode = true;
                        selectedIds.clear();
                        toggleGroupSelection(selectedIds, group);
                        rebuild();
                        return true;
                    });
            if (doneInGroup > 0) {
                LinearLayout start =
                        pillButton(
                                MobileIcons.IC_PLAY,
                                "正序播放",
                                p.accentOnFill,
                                MobileTheme.accentPillBg(a, 999));
                start.setOnClickListener(
                        v -> {
                            for (DownloadManager.Task task : group) {
                                if (task.state == DownloadManager.DONE
                                        && !task.path.isEmpty()
                                        && new File(task.path).isFile()) {
                                    play(a, task);
                                    return;
                                }
                            }
                            a.toast("下载文件不存在，可能已被删除");
                        });
                row.addView(start, new LinearLayout.LayoutParams(-2, -2));
            } else if (pausedOrFailedInGroup > 0) {
                LinearLayout resumeGroup =
                        pillButton(
                                MobileIcons.IC_PLAY,
                                "继续缓存",
                                p.accent,
                                MobileTheme.pillBg(a, true, 999));
                resumeGroup.setOnClickListener(
                        v -> {
                            List<String> ids = new ArrayList<>(group.size());
                            for (DownloadManager.Task gt : group) ids.add(gt.id);
                            manager.resumeBatch(ids);
                            rebuild();
                        });
                row.addView(resumeGroup, new LinearLayout.LayoutParams(-2, -2));
            }
        }
        return row;
    }

    private View toolbar(List<DownloadManager.Task> tasks, MobileTheme.Palette p) {
        int active = 0;
        int done = 0;
        int failed = 0;
        int resumable = 0;
        for (DownloadManager.Task t : tasks) {
            if (t.state == DownloadManager.RUNNING || t.state == DownloadManager.WAITING) active++;
            if (t.state == DownloadManager.DONE) done++;
            if (t.state == DownloadManager.FAILED) failed++;
            if (t.state == DownloadManager.PAUSED || t.state == DownloadManager.FAILED) resumable++;
        }
        BatchSelectionStats stats = computeBatchStats(selectedIds, tasks);

        LinearLayout wrap = a.vertical();

        LinearLayout bar = a.row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(a.dp(4), 0, a.dp(4), 0);

        String label = formatToolbarSummaryLabel(tasks, stats, batchMode);
        TextView summary = a.text(label, 12.5f, batchMode ? p.textPrimary : p.textSecondary);
        toolbarSummaryView = summary;
        if (batchMode) summary.setTypeface(null, Typeface.BOLD);
        summary.setSingleLine(true);
        summary.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(summary, new LinearLayout.LayoutParams(0, -2, 1));

        if (batchMode) {
            LinearLayout doneBtn =
                    pillButton(
                            MobileIcons.IC_CHECK,
                            "完成",
                            p.accentOnFill,
                            MobileTheme.accentPillBg(a, 999));
            doneBtn.setTag("downloads-batch-done");
            doneBtn.setOnClickListener(
                    v -> {
                        batchMode = false;
                        selectedIds.clear();
                        rebuild();
                    });
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-2, -2);
            dlp.leftMargin = a.dp(8);
            bar.addView(doneBtn, dlp);
            wrap.addView(bar, new LinearLayout.LayoutParams(-1, -2));

            // Dedicated batch management panel: quick-select row + bulk action row
            LinearLayout batchCard = a.vertical();
            batchCard.setTag("downloads-batch-bar");
            batchCard.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
            batchCard.setBackground(MobileTheme.cardBg(a, 16));
            if (!p.isDark) UiCompat.setElevation(batchCard, a.dp(1.5f));

            HorizontalScrollView selectScroll = new HorizontalScrollView(a);
            selectScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout selectRow = a.row();
            selectRow.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout selectAllBtn =
                    pillButton(
                            MobileIcons.IC_CHECK,
                            stats.allSelected ? "取消全选" : "全选",
                            stats.allSelected ? p.accentOnFill : p.accent,
                            stats.allSelected
                                    ? MobileTheme.accentPillBg(a, 999)
                                    : MobileTheme.pillBg(a, true, 999));
            selectAllBtn.setTag("downloads-batch-select-all");
            selectAllBtn.setOnClickListener(
                    v -> {
                        toggleSelectAllTasks(selectedIds, tasks);
                        rebuild();
                    });
            selectRow.addView(selectAllBtn);

            if (done > 0) {
                LinearLayout selDoneBtn =
                        pillButton(
                                0,
                                "选已完成 (" + done + ")",
                                p.textPrimary,
                                MobileTheme.pillBg(a, false, 999));
                selDoneBtn.setTag("downloads-batch-select-done");
                selDoneBtn.setOnClickListener(
                        v -> {
                            selectTasksByState(selectedIds, tasks, DownloadManager.DONE);
                            rebuild();
                        });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.leftMargin = a.dp(7);
                selectRow.addView(selDoneBtn, lp);
            }
            if (failed > 0) {
                LinearLayout selFailedBtn =
                        pillButton(
                                0,
                                "选失败 (" + failed + ")",
                                p.danger,
                                MobileTheme.pillBg(a, false, 999));
                selFailedBtn.setTag("downloads-batch-select-failed");
                selFailedBtn.setOnClickListener(
                        v -> {
                            selectTasksByState(selectedIds, tasks, DownloadManager.FAILED);
                            rebuild();
                        });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.leftMargin = a.dp(7);
                selectRow.addView(selFailedBtn, lp);
            }
            selectScroll.addView(selectRow, new FrameLayout.LayoutParams(-2, -2));
            batchCard.addView(selectScroll, new LinearLayout.LayoutParams(-1, -2));

            a.gap(batchCard, 8);
            LinearLayout actionRow = a.row();
            actionRow.setGravity(Gravity.CENTER_VERTICAL);

            boolean hasSelection = stats.selectedCount > 0;
            if (stats.selectedResumable > 0) {
                LinearLayout resumeSelBtn =
                        pillButton(
                                MobileIcons.IC_PLAY,
                                "继续/重试 (" + stats.selectedResumable + ")",
                                p.accent,
                                MobileTheme.pillBg(a, true, 999));
                resumeSelBtn.setTag("downloads-batch-resume");
                resumeSelBtn.setOnClickListener(
                        v -> {
                            int count = manager.resumeBatch(new ArrayList<>(selectedIds));
                            if (count > 0) {
                                a.toast("已继续/重试 " + count + " 项缓存任务");
                            }
                            rebuild();
                        });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.rightMargin = a.dp(7);
                actionRow.addView(resumeSelBtn, lp);
            }
            if (stats.selectedActive > 0) {
                LinearLayout pauseSelBtn =
                        pillButton(
                                MobileIcons.IC_PAUSE,
                                "暂停 (" + stats.selectedActive + ")",
                                p.textPrimary,
                                MobileTheme.pillBg(a, false, 999));
                pauseSelBtn.setTag("downloads-batch-pause");
                pauseSelBtn.setOnClickListener(
                        v -> {
                            int count = manager.pauseBatch(new ArrayList<>(selectedIds));
                            if (count > 0) {
                                a.toast("已暂停 " + count + " 项缓存任务");
                            }
                            rebuild();
                        });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.rightMargin = a.dp(7);
                actionRow.addView(pauseSelBtn, lp);
            }

            View spacer = new View(a);
            actionRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

            LinearLayout deleteSelBtn =
                    pillButton(
                            MobileIcons.IC_TRASH,
                            hasSelection ? ("删除 (" + stats.selectedCount + ")") : "删除所选",
                            hasSelection ? p.danger : p.textTertiary,
                            hasSelection
                                    ? a.bg(
                                            MobileTheme.withAlpha(p.danger, p.isDark ? 0x33 : 0x1A),
                                            999)
                                    : MobileTheme.pillBg(a, false, 999));
            deleteSelBtn.setTag("downloads-batch-delete");
            deleteSelBtn.setOnClickListener(
                    v -> {
                        if (stats.selectedCount <= 0) {
                            MobileMotion.shakeInvalid(deleteSelBtn);
                            a.toast("请先勾选要删除的缓存视频");
                            return;
                        }
                        confirmBatchDelete(stats);
                    });
            actionRow.addView(deleteSelBtn);
            batchCard.addView(actionRow, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
            cardLp.topMargin = a.dp(8);
            wrap.addView(batchCard, cardLp);
            return wrap;
        }

        // Normal mode: compact "批量管理" trigger pinned on the right of summary row
        LinearLayout batchBtn =
                pillButton(
                        MobileIcons.IC_EDIT,
                        "批量管理",
                        p.textPrimary,
                        MobileTheme.pillBg(a, false, 999));
        batchBtn.setTag("downloads-batch-manage");
        batchBtn.setOnClickListener(
                v -> {
                    batchMode = true;
                    selectedIds.clear();
                    rebuild();
                });
        LinearLayout.LayoutParams batchLp = new LinearLayout.LayoutParams(-2, -2);
        batchLp.leftMargin = a.dp(8);
        bar.addView(batchBtn, batchLp);
        wrap.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        if (resumable > 0 || active > 0) {
            LinearLayout quickRow = a.row();
            quickRow.setGravity(Gravity.CENTER_VERTICAL);
            quickRow.setPadding(a.dp(4), a.dp(8), a.dp(4), 0);
            if (resumable > 0) {
                LinearLayout startAll =
                        pillButton(
                                MobileIcons.IC_PLAY,
                                "全部开始",
                                p.accent,
                                MobileTheme.pillBg(a, true, 999));
                startAll.setTag("downloads-start-all");
                startAll.setOnClickListener(
                        v -> {
                            manager.resumeAll();
                            update();
                        });
                quickRow.addView(startAll);
            }
            if (active > 0) {
                LinearLayout pauseAll =
                        pillButton(
                                MobileIcons.IC_PAUSE,
                                "全部暂停",
                                p.textPrimary,
                                MobileTheme.pillBg(a, false, 999));
                pauseAll.setTag("downloads-pause-all");
                pauseAll.setOnClickListener(
                        v -> {
                            manager.pauseAll();
                            update();
                        });
                LinearLayout.LayoutParams pauseLp = new LinearLayout.LayoutParams(-2, -2);
                if (resumable > 0) pauseLp.leftMargin = a.dp(8);
                quickRow.addView(pauseAll, pauseLp);
            }
            wrap.addView(quickRow, new LinearLayout.LayoutParams(-1, -2));
        }
        return wrap;
    }

    private LinearLayout pillButton(
            int iconId, String label, int textColor, android.graphics.drawable.Drawable bg) {
        LinearLayout chip = a.row();
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(a.dp(11), a.dp(6), a.dp(12), a.dp(6));
        chip.setBackground(bg);
        if (iconId != 0) {
            MobileIcons.IconView iv = MobileIcons.create(a, iconId, 12f, textColor);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(a.dp(12), a.dp(12));
            ilp.rightMargin = a.dp(4);
            chip.addView(iv, ilp);
        }
        TextView tv = a.text(label, 12f, textColor);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setSingleLine(true);
        chip.addView(tv);
        MobileMotion.bindPress(chip, 0.94f);
        return chip;
    }

    private View item(DownloadManager.Task t, MobileTheme.Palette p) {
        boolean isSelected = batchMode && selectedIds.contains(t.id);
        LinearLayout row = a.row();
        row.setTag("download:" + t.id);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(a.dp(11), a.dp(11), a.dp(12), a.dp(11));
        row.setBackground(cardBackgroundForSelection(isSelected, p));
        if (!p.isDark && !isSelected) UiCompat.setElevation(row, a.dp(1.5f));
        MobileMotion.bindPress(row, 0.98f);
        if (batchMode) {
            row.setOnClickListener(
                    v -> {
                        if (!selectedIds.add(t.id)) selectedIds.remove(t.id);
                        rebuild();
                    });
        } else {
            row.setOnClickListener(v -> primary(t));
            row.setOnLongClickListener(
                    v -> {
                        batchMode = true;
                        selectedIds.clear();
                        selectedIds.add(t.id);
                        rebuild();
                        return true;
                    });
        }

        if (batchMode) {
            FrameLayout checkBox = buildSelectionCheckbox(isSelected, false, p);
            checkBox.setTag("download-check:" + t.id);
            LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(a.dp(22), a.dp(22));
            cbLp.rightMargin = a.dp(10);
            row.addView(checkBox, cbLp);
        }

        ImageView thumb = new ImageView(a);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackground(MobileTheme.subtleBg(a, 10));
        thumb.setClipToOutline(true);
        LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(a.dp(52), a.dp(74));
        thumbLp.rightMargin = a.dp(12);
        row.addView(thumb, thumbLp);
        if (!t.poster.isEmpty()) a.poster(t.poster, thumb);

        LinearLayout info = a.vertical();
        TextView title = a.text(t.title, 14.5f, p.textPrimary);
        title.setTypeface(null, Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(title);

        String detail = t.line.isEmpty() ? t.episode : t.episode + " · " + t.line;
        TextView sub = a.text(detail, 12f, p.textSecondary);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        sub.setPadding(0, a.dp(3), 0, 0);
        info.addView(sub);

        Row holderRow = new Row();
        LinearLayout track = a.row();
        track.setBackground(MobileTheme.subtleBg(a, 999));
        LinearLayout.LayoutParams trackLp = new LinearLayout.LayoutParams(-1, a.dp(4));
        trackLp.topMargin = a.dp(8);
        info.addView(track, trackLp);
        holderRow.fill = new View(a);
        holderRow.rest = new View(a);
        track.addView(holderRow.fill, new LinearLayout.LayoutParams(0, -1, 0f));
        track.addView(holderRow.rest, new LinearLayout.LayoutParams(0, -1, 100f));

        holderRow.status = a.text("", 11.5f, p.textSecondary);
        holderRow.status.setMaxLines(2);
        holderRow.status.setEllipsize(TextUtils.TruncateAt.END);
        holderRow.status.setPadding(0, a.dp(6), 0, 0);
        info.addView(holderRow.status);
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        if (!batchMode) {
            LinearLayout actions = a.vertical();
            actions.setGravity(Gravity.END);

            LinearLayout main = buildPrimaryActionButton(t.state, p);
            main.setTag("download-action:" + t.id);
            main.setOnClickListener(v -> primary(t));
            actions.addView(main, new LinearLayout.LayoutParams(-2, -2));

            FrameLayout removeBtn = new FrameLayout(a);
            removeBtn.setTag("download-delete:" + t.id);
            removeBtn.setBackground(MobileTheme.pillBg(a, false, 999));
            MobileIcons.IconView trashIc =
                    MobileIcons.create(a, MobileIcons.IC_TRASH, 14f, p.danger);
            removeBtn.addView(
                    trashIc, new FrameLayout.LayoutParams(a.dp(14), a.dp(14), Gravity.CENTER));
            MobileMotion.bindPress(removeBtn, 0.90f);
            removeBtn.setOnClickListener(v -> confirmDelete(t));
            LinearLayout.LayoutParams removeLp = new LinearLayout.LayoutParams(a.dp(32), a.dp(32));
            removeLp.topMargin = a.dp(7);
            actions.addView(removeBtn, removeLp);

            LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(-2, -2);
            actionsLp.leftMargin = a.dp(10);
            row.addView(actions, actionsLp);
        }

        rows.put(t.id, holderRow);
        bind(holderRow, t);
        return row;
    }

    private LinearLayout buildPrimaryActionButton(int state, MobileTheme.Palette p) {
        if (state == DownloadManager.DONE) {
            return pillButton(
                    MobileIcons.IC_PLAY, "播放", p.accentOnFill, MobileTheme.accentPillBg(a, 999));
        }
        if (state == DownloadManager.FAILED) {
            return pillButton(
                    MobileIcons.IC_REFRESH, "重试", p.accent, MobileTheme.pillBg(a, true, 999));
        }
        if (state == DownloadManager.PAUSED) {
            return pillButton(
                    MobileIcons.IC_PLAY, "继续", p.accent, MobileTheme.pillBg(a, true, 999));
        }
        return pillButton(
                MobileIcons.IC_PAUSE, "暂停", p.textPrimary, MobileTheme.pillBg(a, false, 999));
    }

    private void bind(Row row, DownloadManager.Task t) {
        MobileTheme.Palette p = MobileTheme.of(a);
        int state = t.state;
        String statusText = t.status();
        if (state == DownloadManager.DONE && !a.privateMode) {
            WatchHistory.Entry saved = bookmarks.get(t.id);
            if (saved != null) {
                String epName = t.episode == null ? "" : t.episode.trim();
                String savedEp = saved.episode == null ? "" : saved.episode.trim();
                boolean sameEp = epName.isEmpty() || epName.equalsIgnoreCase(savedEp);
                if (sameEp) {
                    if (saved.complete()) {
                        statusText = statusText + " · 已看完";
                    } else if (saved.position > 0) {
                        statusText =
                                statusText
                                        + " · 已看 "
                                        + PlaybackController.formatTime(saved.position);
                    }
                }
            }
        }
        row.status.setText(statusText);
        row.status.setTextColor(
                state == DownloadManager.RUNNING && t.retrying ? p.warning : statusColor(state, p));
        float done = Math.max(0, t.percent());
        weight(row.fill, done);
        weight(row.rest, 100f - done);
        row.fill.setBackground(
                a.bg(
                        state == DownloadManager.RUNNING && t.retrying
                                ? p.warning
                                : barColor(state, p),
                        999));
    }

    private static int statusColor(int state, MobileTheme.Palette p) {
        if (state == DownloadManager.FAILED) return p.danger;
        if (state == DownloadManager.DONE) return p.success;
        if (state == DownloadManager.RUNNING) return p.accent;
        return p.textSecondary;
    }

    private static int barColor(int state, MobileTheme.Palette p) {
        if (state == DownloadManager.FAILED) return p.danger;
        if (state == DownloadManager.DONE) return p.success;
        if (state == DownloadManager.PAUSED) return p.textTertiary;
        return p.accent;
    }

    private static void weight(View view, float value) {
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) view.getLayoutParams();
        if (lp.weight == value) return;
        lp.weight = value;
        view.setLayoutParams(lp);
    }

    private void primary(DownloadManager.Task t) {
        int state = t.state;
        if (state == DownloadManager.DONE) {
            play(a, t);
            return;
        }
        if (state == DownloadManager.RUNNING || state == DownloadManager.WAITING) {
            manager.pause(t.id);
        } else {
            manager.resume(t.id);
        }
        update();
    }

    private void confirmDelete(DownloadManager.Task t) {
        String name = t.title + " " + t.episode;
        MobileBottomSheet.showConfirm(
                a,
                "删除离线缓存？",
                "将删除「" + name + "」以及本地已下载文件，删除后需要重新缓存。",
                "删除",
                true,
                () -> {
                    manager.delete(t.id);
                    selectedIds.remove(t.id);
                    update();
                });
    }

    private void confirmBatchDelete(BatchSelectionStats stats) {
        final List<String> doomed = new ArrayList<>(selectedIds);
        if (doomed.isEmpty()) return;
        String sizeNote =
                stats.selectedBytes > 0L
                        ? "（约释放 " + DownloadManager.size(stats.selectedBytes) + "）"
                        : "";
        MobileBottomSheet.showConfirm(
                a,
                "批量删除离线缓存？",
                "将删除所选 " + doomed.size() + " 项缓存视频" + sizeNote + "及本地已下载文件，删除后需要重新缓存。",
                "删除 " + doomed.size() + " 项",
                true,
                () -> {
                    int removed = manager.deleteBatch(doomed);
                    selectedIds.removeAll(doomed);
                    batchMode = false;
                    selectedIds.clear();
                    if (removed > 0) {
                        a.toast("已删除 " + removed + " 项离线缓存");
                    }
                    rebuild();
                });
    }

    static final String DOWNLOAD_SITE_KEY = "download";

    /** Stable bookmark video id for offline downloaded items so WatchHistory &amp; resume work. */
    static String downloadBookmarkId(DownloadManager.Task t) {
        return OfflineSeries.id(t);
    }

    static DownloadManager.Task findTaskForHistoryEntry(
            List<DownloadManager.Task> tasks, WatchHistory.Entry e) {
        return OfflineSeries.resolve(tasks, e);
    }

    private static Cms.Episode buildDownloadEpisode(DownloadManager.Task t, File file) {
        Cms.Episode episode = new Cms.Episode();
        episode.name = (t.episode == null || t.episode.trim().isEmpty()) ? "正片" : t.episode.trim();
        episode.url = Uri.fromFile(file).toString();
        try {
            episode.media.put("_downloadTaskId", t.id == null ? "" : t.id);
            if (file.getName().toLowerCase(Locale.ROOT).endsWith(".m3u8")) {
                episode.media.put("mimeType", DownloadManager.HLS_MIME);
            }
        } catch (Exception ignored) {
        }
        return episode;
    }

    /**
     * Plays a finished download offline through the regular player page with WatchHistory resume.
     */
    static void play(MainActivity a, DownloadManager.Task t) {
        play(a, t, -1);
    }

    static void play(MainActivity a, DownloadManager.Task t, int explicitResumeMs) {
        File file = (t == null || t.path == null || t.path.isEmpty()) ? null : new File(t.path);
        if (file == null || !file.isFile()) {
            a.toast("下载文件不存在，可能已被删除");
            return;
        }
        dismissActiveSheet(a);
        MobileFloatingMiniPlayer.closeIfActive(a, true);
        Cms.Site site = new Cms.Site();
        site.key = DOWNLOAD_SITE_KEY;
        site.name = "本地下载";
        site.api = "";
        site.playUrl = "";

        String bookmarkId = downloadBookmarkId(t);
        String cleanTitle = (t.title == null || t.title.trim().isEmpty()) ? "离线视频" : t.title.trim();

        Cms.Line localLine = new Cms.Line();
        localLine.name = "本地下载";
        localLine.rawName = "本地下载";
        Cms.Episode targetEpisode = null;

        List<DownloadManager.Task> snapshot = DownloadManager.get(a).snapshot();
        List<DownloadManager.Task> siblings = OfflineSeries.playableSeriesQueue(snapshot, t);
        boolean allShareLegacyId = true;
        for (DownloadManager.Task sib : siblings) {
            File sf = new File(sib.path);
            if (!sf.isFile()) continue;
            if (!bookmarkId.equals(downloadBookmarkId(sib))) {
                allShareLegacyId = false;
            }
            Cms.Episode ep = buildDownloadEpisode(sib, sf);
            localLine.episodes.add(ep);
            if (sib.id != null && sib.id.equals(t.id)) {
                targetEpisode = ep;
            }
        }
        if (!allShareLegacyId && localLine.episodes.size() > 1) {
            String mergedKey = OfflineSeries.mergedSeriesKey(t);
            if (!mergedKey.isEmpty()) bookmarkId = mergedKey;
        }
        if (targetEpisode == null) {
            targetEpisode = buildDownloadEpisode(t, file);
            localLine.episodes.add(targetEpisode);
        }

        Cms.Video video = new Cms.Video();
        video.id = bookmarkId;
        video.title = cleanTitle;
        video.poster = t.poster == null ? "" : t.poster;
        video.lines.add(localLine);

        int resumePos = Math.max(0, explicitResumeMs);
        if (explicitResumeMs < 0 && !a.privateMode) {
            WatchHistory.Entry saved =
                    OfflineSeries.bookmarks(snapshot, a.watchHistory()).get(t.id);
            if (saved != null) resumePos = saved.resume();
        }

        a.activeLine = localLine;
        a.activeEpisode = targetEpisode;
        a.resumeAt = resumePos;
        final Cms.Episode finalEp = targetEpisode;
        Runnable render = () -> a.playerPage(site, video, finalEp);
        MainActivity.Screen screen = new MainActivity.Screen(render);
        screen.player = true;
        a.open(screen, true);
    }

    // =========================================================================
    // Episode picker (mobile detail page — rendered inside MobileBottomSheet)
    // =========================================================================

    /**
     * Pure-JVM initial-selection index policy for {@link #pick}: returns {@code -1} (0 episodes
     * selected) when {@code preselectDefault} is {@code false}; otherwise resolves by exact episode
     * object identity (or unique media URL), then reliable explicit index, then first name match,
     * else {@code 0}.
     */
    static int resolveInitialPickIndex(
            List<Cms.Episode> episodes, String current, boolean preselectDefault) {
        return resolveInitialPickIndex(episodes, null, -1, current, preselectDefault);
    }

    static int resolveInitialPickIndex(
            List<Cms.Episode> episodes,
            Cms.Episode preferredEpisode,
            int preferredIndex,
            String current,
            boolean preselectDefault) {
        if (episodes == null || episodes.isEmpty() || !preselectDefault) return -1;
        if (preferredEpisode != null) {
            for (int i = 0; i < episodes.size(); i++) {
                if (episodes.get(i) == preferredEpisode) {
                    return i;
                }
            }
            String prefUrl = preferredEpisode.url == null ? "" : preferredEpisode.url.trim();
            if (!prefUrl.isEmpty()) {
                int urlMatch = -1;
                for (int i = 0; i < episodes.size(); i++) {
                    Cms.Episode cand = episodes.get(i);
                    String candUrl = cand == null || cand.url == null ? "" : cand.url.trim();
                    if (prefUrl.equals(candUrl)) {
                        if (urlMatch >= 0) {
                            urlMatch = -2;
                            break;
                        }
                        urlMatch = i;
                    }
                }
                if (urlMatch >= 0) return urlMatch;
            }
        }
        if (preferredIndex >= 0 && preferredIndex < episodes.size()) {
            return preferredIndex;
        }
        if (current != null && !current.isEmpty()) {
            for (int i = 0; i < episodes.size(); i++) {
                Cms.Episode ep = episodes.get(i);
                if (ep != null && current.equals(ep.name)) {
                    return i;
                }
            }
        }
        return 0;
    }

    /** Lets the user pick episodes of one line; {@code current} (or episode 0) is preselected. */
    static void pick(MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, String current) {
        pick(a, s, v, line, null, -1, current, true);
    }

    /**
     * Lets the user pick episodes of one line. When {@code preselectDefault} is {@code false} (e.g.
     * detail screen is awaiting explicit re-selection), starts with 0 episodes selected.
     */
    static void pick(
            MainActivity a,
            Cms.Site s,
            Cms.Video v,
            Cms.Line line,
            String current,
            boolean preselectDefault) {
        pick(a, s, v, line, null, -1, current, preselectDefault);
    }

    /**
     * Lets the user pick episodes of one line using an exact target episode object / reliable index
     * so duplicate-named files (e.g. two {@code 正片} files on the same line) pre-select the exact
     * intended item.
     */
    static void pick(
            MainActivity a,
            Cms.Site s,
            Cms.Video v,
            Cms.Line line,
            Cms.Episode preferredEpisode,
            int preferredIndex,
            String current,
            boolean preselectDefault) {
        final int total = line.episodes.size();
        if (total == 0) return;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final boolean[] chosen = new boolean[total];
        int initial =
                resolveInitialPickIndex(
                        line.episodes, preferredEpisode, preferredIndex, current, preselectDefault);
        if (initial >= 0 && initial < total) {
            chosen[initial] = true;
        }
        final TextView[] cells = new TextView[total];
        final MobileBottomSheet.SheetHandle[] handleRef = {null};

        LinearLayout panel = a.vertical();
        panel.setPadding(0, a.dp(2), 0, a.dp(6));

        // Quick select-all chip row (only shown for multi-episode titles)
        final TextView selectAllChip = a.text("全选全部剧集", 12.5f, p.accent);
        if (total > 1) {
            LinearLayout tools = a.row();
            tools.setGravity(Gravity.CENTER_VERTICAL);
            TextView tip = a.text("点选需要离线缓存的剧集", 12.5f, p.textSecondary);
            tools.addView(tip, new LinearLayout.LayoutParams(0, -2, 1f));

            selectAllChip.setTypeface(null, Typeface.BOLD);
            selectAllChip.setPadding(a.dp(12), a.dp(5.5f), a.dp(12), a.dp(5.5f));
            selectAllChip.setBackground(MobileTheme.pillBg(a, true, 999));
            MobileMotion.bindPress(selectAllChip, 0.94f);
            tools.addView(selectAllChip);
            panel.addView(tools, new LinearLayout.LayoutParams(-1, -2));
            a.gap(panel, 10);
        }

        float widthDp = a.windowWidth() / a.getResources().getDisplayMetrics().density;
        int cols = widthDp >= 640 ? 6 : widthDp >= 480 ? 4 : 3;
        LinearLayout grid = a.vertical();
        panel.addView(grid, new LinearLayout.LayoutParams(-1, -2));

        // Primary confirm CTA at sheet bottom
        final LinearLayout startBtn = a.row();
        startBtn.setTag("download-pick-confirm");
        startBtn.setGravity(Gravity.CENTER);
        startBtn.setPadding(a.dp(18), a.dp(13), a.dp(18), a.dp(13));
        startBtn.setBackground(MobileTheme.accentPillBg(a, 999));
        final MobileIcons.IconView dlIcon =
                MobileIcons.create(a, MobileIcons.IC_DOWNLOAD, 16f, p.accentOnFill);
        LinearLayout.LayoutParams dliLp = new LinearLayout.LayoutParams(a.dp(16), a.dp(16));
        dliLp.rightMargin = a.dp(7);
        startBtn.addView(dlIcon, dliLp);
        final TextView startLbl = a.text("开始缓存 (1 集)", 14.5f, p.accentOnFill);
        startLbl.setTypeface(null, Typeface.BOLD);
        startBtn.addView(startLbl);
        MobileMotion.bindPress(startBtn, 0.96f);

        final Runnable syncSelectionUi =
                () -> {
                    int count = countChosen(chosen);
                    if (handleRef[0] != null) {
                        handleRef[0].setSubtitle(summaryText(chosen));
                        // Hide "清空" header action whenever 0 episodes are selected
                        handleRef[0].setAction("清空", count > 0);
                    }
                    if (total > 1) {
                        selectAllChip.setVisibility(count < total ? View.VISIBLE : View.GONE);
                    }
                    if (count > 0) {
                        startBtn.setBackground(MobileTheme.accentPillBg(a, 999));
                        dlIcon.setTint(p.accentOnFill);
                        startLbl.setTextColor(p.accentOnFill);
                        startLbl.setText("开始缓存 (" + count + " 集)");
                    } else {
                        startBtn.setBackground(MobileTheme.pillBg(a, false, 999));
                        dlIcon.setTint(p.textTertiary);
                        startLbl.setTextColor(p.textTertiary);
                        startLbl.setText("请选择要缓存的剧集");
                    }
                };

        LinearLayout rowView = null;
        for (int i = 0; i < total; i++) {
            if (i % cols == 0) {
                rowView = a.row();
                grid.addView(rowView, new LinearLayout.LayoutParams(-1, -2));
            }
            final int index = i;
            final TextView cell = a.text(line.episodes.get(i).name, 13, p.textPrimary);
            cell.setTag("download-pick:" + i);
            cell.setGravity(Gravity.CENTER);
            cell.setSingleLine(true);
            cell.setEllipsize(TextUtils.TruncateAt.END);
            cell.setPadding(a.dp(8), a.dp(10), a.dp(8), a.dp(10));
            MobileMotion.bindPress(cell, 0.94f);
            cell.setOnClickListener(
                    view -> {
                        chosen[index] = !chosen[index];
                        styleCell(a, p, cells[index], chosen[index]);
                        if (chosen[index]) {
                            MobileMotion.popBounce(cells[index]);
                        }
                        syncSelectionUi.run();
                    });
            styleCell(a, p, cell, chosen[i]);
            cells[i] = cell;
            LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, -2, 1);
            cellLp.setMargins(a.dp(4), a.dp(4), a.dp(4), a.dp(4));
            rowView.addView(cell, cellLp);
        }
        int rem = total % cols;
        if (rem > 0 && rowView != null) {
            for (int i = rem; i < cols; i++) {
                LinearLayout.LayoutParams blankLp = new LinearLayout.LayoutParams(0, 1, 1);
                blankLp.setMargins(a.dp(4), a.dp(4), a.dp(4), a.dp(4));
                rowView.addView(new View(a), blankLp);
            }
        }

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(-1, -2);
        btnLp.topMargin = a.dp(14);
        panel.addView(startBtn, btnLp);

        selectAllChip.setOnClickListener(
                view -> {
                    for (int i = 0; i < total; i++) {
                        chosen[i] = true;
                        styleCell(a, p, cells[i], true);
                    }
                    syncSelectionUi.run();
                });

        startBtn.setOnClickListener(
                view -> {
                    List<Cms.Episode> picked = new ArrayList<>();
                    for (int i = 0; i < total; i++) {
                        if (chosen[i]) picked.add(line.episodes.get(i));
                    }
                    if (picked.isEmpty()) {
                        MobileMotion.shakeInvalid(startBtn);
                        a.toast("请至少选择一集");
                        return;
                    }
                    if (handleRef[0] != null) handleRef[0].dismiss();
                    enqueue(a, s, v, line, picked);
                });

        Runnable onClear =
                () -> {
                    for (int i = 0; i < total; i++) {
                        chosen[i] = false;
                        styleCell(a, p, cells[i], false);
                    }
                    syncSelectionUi.run();
                };

        handleRef[0] =
                MobileBottomSheet.showHandle(
                        a,
                        "离线缓存 · " + line.name,
                        summaryText(chosen),
                        countChosen(chosen) > 0 ? "清空" : "",
                        onClear,
                        panel,
                        true);
        syncSelectionUi.run();
    }

    private static void styleCell(
            MainActivity a, MobileTheme.Palette p, TextView cell, boolean selected) {
        if (selected) {
            cell.setTextColor(p.accentOnFill);
            cell.setTypeface(null, Typeface.BOLD);
            cell.setBackground(MobileTheme.accentPillBg(a, 10));
        } else {
            cell.setTextColor(p.textPrimary);
            cell.setTypeface(null, Typeface.NORMAL);
            cell.setBackground(MobileTheme.subtleBg(a, 10));
        }
    }

    private static int countChosen(boolean[] chosen) {
        int count = 0;
        for (boolean value : chosen) {
            if (value) count++;
        }
        return count;
    }

    private static String summaryText(boolean[] chosen) {
        return "已选 " + countChosen(chosen) + " / " + chosen.length + " 集";
    }

    /** Queues episodes for download and reports the result with a toast. */
    static void enqueue(
            MainActivity a, Cms.Site s, Cms.Video v, Cms.Line line, List<Cms.Episode> picked) {
        if (picked.isEmpty()) {
            a.toast("请至少选择一集");
            return;
        }
        if (a.privateMode) {
            a.toast("隐私空间不加入公共下载列表");
            return;
        }
        int added = DownloadManager.get(a).enqueue(s, v, line, picked);
        int skipped = picked.size() - added;
        if (added == 0) {
            a.toast("所选剧集已在离线缓存列表中");
            return;
        }
        String extra = skipped > 0 ? "（" + skipped + " 集已存在）" : "";
        a.toast("已加入离线缓存 " + added + " 集" + extra + "，可在「我的 → 下载管理」查看");
    }
}
